//! WebSocket endpoint: PIN auth, broadcast telemetry fan-out, commands,
//! binary screen-frame streaming (only for connections that called
//! `screen.start`), ping.

use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::body::Bytes;
use axum::extract::ws::{CloseFrame, Message, Utf8Bytes, WebSocket, WebSocketUpgrade};
use axum::extract::{ConnectInfo, FromRequestParts, State};
use axum::http::{request::Parts, HeaderMap};
use axum::response::Response;
use serde_json::{json, Value};
use tokio::sync::broadcast::error::RecvError;
use tokio::sync::mpsc;
use tokio::time::{interval, sleep_until, Instant as TokioInstant, MissedTickBehavior};

use crate::control::{handle_command, CmdError};
use crate::screen::{ScreenConfig, ScreenFrame};
use crate::state::AppState;
use crate::{
    now_epoch, APP_NAME, AUTH_TIMEOUT, MAX_AUTH_ATTEMPTS, VERSION, WS_CLOSE_AUTH_TIMEOUT,
    WS_CLOSE_TOO_MANY_ATTEMPTS,
};

/// A connection that sends nothing for this long is considered dead
/// (clients send an app-level ping every 4 s).
const IDLE_TIMEOUT: Duration = Duration::from_secs(75);
const SERVER_PING_INTERVAL: Duration = Duration::from_secs(20);
const AUTH_FAILURE_DELAY: Duration = Duration::from_millis(300);
/// Only the newest frame matters for a viewer; slow viewers drop older frames.
const SCREEN_CHANNEL_CAPACITY: usize = 1;

static CONN_SEQ: AtomicU64 = AtomicU64::new(1);

/// Optional socket peer IP (`None` when the server was mounted without `ConnectInfo`).
pub struct PeerAddr(pub Option<IpAddr>);

impl<S: Send + Sync> FromRequestParts<S> for PeerAddr {
    type Rejection = std::convert::Infallible;

    async fn from_request_parts(parts: &mut Parts, _state: &S) -> Result<Self, Self::Rejection> {
        let peer = parts
            .extensions
            .get::<ConnectInfo<SocketAddr>>()
            .map(|ci| ci.0.ip());
        Ok(PeerAddr(peer))
    }
}

pub async fn ws_handler(
    ws: WebSocketUpgrade,
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    PeerAddr(peer): PeerAddr,
) -> Response {
    let cf_ip = headers.get("cf-connecting-ip").and_then(|v| v.to_str().ok());
    let xff = headers.get("x-forwarded-for").and_then(|v| v.to_str().ok());
    let client_key = client_key(peer, cf_ip, xff);
    ws.on_upgrade(move |socket| handle_socket(socket, state, client_key))
}

/// Resolve the real client key for PIN lockout.
///
/// Forwarding headers are trusted only when the direct peer is a loopback proxy
/// (`cloudflared` connects to `127.0.0.1:<PORT>`): Cloudflare sets
/// `CF-Connecting-IP`, other local reverse proxies set `X-Forwarded-For`.
/// LAN clients connecting directly have a non-loopback peer, so spoofed
/// headers are ignored. Without this, every tunnel client would share the
/// `127.0.0.1` bucket and five typos would lock out everyone.
pub fn client_key(peer: Option<IpAddr>, cf_connecting_ip: Option<&str>, x_forwarded_for: Option<&str>) -> String {
    let peer_is_loopback = peer.is_some_and(|ip| ip.is_loopback());
    if peer_is_loopback {
        if let Some(ip) = cf_connecting_ip.and_then(parse_ip) {
            return ip.to_string();
        }
        if let Some(ip) = x_forwarded_for
            .and_then(|raw| raw.split(',').next())
            .and_then(parse_ip)
        {
            return ip.to_string();
        }
    }
    match peer {
        Some(ip) => ip.to_string(),
        None => "unknown".to_string(),
    }
}

fn parse_ip(raw: &str) -> Option<IpAddr> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 64 {
        return None;
    }
    trimmed.parse::<IpAddr>().ok()
}

struct Conn {
    id: u64,
    viewing: bool,
    #[cfg_attr(not(windows), allow(dead_code))]
    screen_tx: mpsc::Sender<Arc<ScreenFrame>>,
    /// This connection's own screen preferences (base for `screen.start` /
    /// `screen.config`). Never shared with other connections.
    config: ScreenConfig,
}

async fn send_value(socket: &mut WebSocket, value: &Value) -> Result<(), axum::Error> {
    let text = serde_json::to_string(value).unwrap_or_else(|_| "{}".to_string());
    socket.send(Message::Text(Utf8Bytes::from(text))).await
}

async fn send_text(socket: &mut WebSocket, text: Arc<str>) -> Result<(), axum::Error> {
    // Utf8Bytes needs an owned buffer; the payload is a few hundred bytes.
    socket.send(Message::Text(Utf8Bytes::from(text.to_string()))).await
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

async fn close_with(socket: &mut WebSocket, code: u16, reason: &'static str) {
    let _ = socket
        .send(Message::Close(Some(CloseFrame {
            code,
            reason: Utf8Bytes::from_static(reason),
        })))
        .await;
}

async fn authenticate(socket: &mut WebSocket, state: &AppState, client_key: &str) -> bool {
    let deadline = Instant::now() + AUTH_TIMEOUT;
    let mut attempts = 0usize;

    // Per-IP lockout (internet-facing connections): reject immediately while locked.
    if let Some(remaining) = state.auth_throttle.locked_for(client_key, Instant::now()) {
        let secs = remaining.as_secs().max(1);
        let _ = send_value(
            socket,
            &json!({
                "type": "auth_result", "ok": false, "code": "locked_out",
                "attempts_left": 0, "retry_after_sec": secs,
                "error": format!("PIN을 5회 틀려 이 기기 주소가 잠시 잠겼습니다. {secs}초 후 다시 시도하세요.")
            }),
        )
        .await;
        close_with(socket, WS_CLOSE_TOO_MANY_ATTEMPTS, "too many attempts").await;
        return false;
    }

    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            let _ = send_value(
                socket,
                &json!({
                    "type": "auth_result", "ok": false, "code": "timeout",
                    "error": "인증 시간이 초과되었습니다. 페이지를 새로고침하세요."
                }),
            )
            .await;
            close_with(socket, WS_CLOSE_AUTH_TIMEOUT, "auth timeout").await;
            return false;
        }

        let incoming = match tokio::time::timeout(remaining, socket.recv()).await {
            Err(_) => continue, // deadline reached → handled on the next iteration
            Ok(None) => return false,
            Ok(Some(Err(_))) => return false,
            Ok(Some(Ok(msg))) => msg,
        };

        match incoming {
            Message::Text(text) => {
                let parsed: Option<Value> = serde_json::from_str(text.as_str()).ok();
                let pin = parsed.as_ref().and_then(|v| v.get("pin")).and_then(Value::as_str);
                let Some(pin) = pin else {
                    let _ = send_value(
                        socket,
                        &json!({
                            "type": "auth_result", "ok": false, "code": "auth_required",
                            "error": "먼저 PIN으로 인증해야 합니다."
                        }),
                    )
                    .await;
                    continue;
                };

                if constant_time_eq(pin.trim().as_bytes(), state.pin.as_bytes()) {
                    state.auth_throttle.record_success(client_key);
                    let _ = send_value(
                        socket,
                        &json!({
                            "type": "auth_result", "ok": true,
                            "hostname": state.hostname, "os": state.os_label,
                            "version": VERSION, "features": AppState::features(),
                            "update_repo": state.update_repo(),
                        }),
                    )
                    .await;
                    return true;
                }

                attempts += 1;
                let left = MAX_AUTH_ATTEMPTS.saturating_sub(attempts);
                state.auth_throttle.record_failure(client_key, Instant::now());
                tokio::time::sleep(AUTH_FAILURE_DELAY).await;
                if left > 0 {
                    let _ = send_value(
                        socket,
                        &json!({
                            "type": "auth_result", "ok": false, "code": "bad_pin",
                            "attempts_left": left,
                            "error": format!("PIN이 올바르지 않습니다. 남은 시도 {left}회.")
                        }),
                    )
                    .await;
                } else {
                    let retry_after = state
                        .auth_throttle
                        .locked_for(client_key, Instant::now())
                        .map(|d| d.as_secs().max(1))
                        .unwrap_or(300);
                    let _ = send_value(
                        socket,
                        &json!({
                            "type": "auth_result", "ok": false, "code": "locked_out",
                            "attempts_left": 0, "retry_after_sec": retry_after,
                            "error": format!("PIN을 5회 틀렸습니다. {retry_after}초 후 다시 시도하세요.")
                        }),
                    )
                    .await;
                    close_with(socket, WS_CLOSE_TOO_MANY_ATTEMPTS, "too many attempts").await;
                    return false;
                }
            }
            Message::Close(_) => return false,
            Message::Ping(_) | Message::Pong(_) | Message::Binary(_) => {}
        }
    }
}

/// Handle `screen.start` / `screen.stop` / `screen.config` (connection-scoped).
async fn handle_screen_command(
    socket: &mut WebSocket,
    value: &Value,
    cmd: &str,
    state: &Arc<AppState>,
    conn: &mut Conn,
) {
    let id = value.get("id").cloned().unwrap_or(Value::Null);
    let outcome: Result<Value, CmdError> = match cmd {
        "screen.start" => match ScreenConfig::from_args_with_base(value, conn.config.clone()) {
            Ok(cfg) => {
                #[cfg(windows)]
                {
                    match crate::screen::desktop_info_json() {
                        Ok(info) => {
                            let monitors = info
                                .get("monitors")
                                .and_then(Value::as_array)
                                .cloned()
                                .unwrap_or_default();
                            if cfg.monitor >= monitors.len() {
                                Err(CmdError::invalid(format!(
                                    "monitor {} 를 찾지 못했습니다 (연결된 모니터 {}대).",
                                    cfg.monitor,
                                    monitors.len()
                                )))
                            } else {
                                conn.config = cfg.clone();
                                if !conn.viewing {
                                    conn.viewing = true;
                                    state.screen.add_viewer(conn.id, conn.screen_tx.clone(), cfg.clone());
                                } else {
                                    state.screen.update_viewer_config(conn.id, cfg.clone());
                                }
                                Ok(json!({
                                    "viewing": true,
                                    "config": cfg.to_json(),
                                    "monitors": monitors,
                                    "count": monitors.len(),
                                    "virtual_desktop": info.get("virtual_desktop").cloned().unwrap_or(Value::Null),
                                    "binary_header": {
                                        "length": crate::screen::HEADER_LEN,
                                        "magic": crate::screen::FRAME_MAGIC,
                                        "format_jpeg": crate::screen::FRAME_FORMAT_JPEG,
                                        "fields": [
                                            "magic u8", "format u8", "seq u64le", "width u32le", "height u32le",
                                            "ts_ms u64le", "jpeg_len u32le", "origin_x i32le", "origin_y i32le",
                                            "monitor_width u32le", "monitor_height u32le"
                                        ],
                                    },
                                }))
                            }
                        }
                        Err(msg) => Err(CmdError::unsupported(msg)),
                    }
                }
                #[cfg(not(windows))]
                {
                    let _ = cfg;
                    Err(CmdError::unsupported("화면 캡처는 Windows에서만 지원됩니다."))
                }
            }
            Err(err) => Err(err),
        },
        "screen.stop" => {
            if conn.viewing {
                conn.viewing = false;
                state.screen.remove_viewer(conn.id);
            }
            Ok(json!({ "viewing": false, "viewers": state.screen.viewer_count() }))
        }
        "screen.config" => match ScreenConfig::from_args_with_base(value, conn.config.clone()) {
            Ok(cfg) => {
                #[cfg(windows)]
                {
                    if let Ok(monitors) = crate::screen::list_monitors_json() {
                        if cfg.monitor >= monitors.len() {
                            let reply = json!({
                                "type": "result", "id": id, "cmd": cmd, "ok": false,
                                "code": "invalid_value",
                                "error": format!("monitor {} 를 찾지 못했습니다 ({}대).", cfg.monitor, monitors.len()),
                            });
                            let _ = send_value(socket, &reply).await;
                            return;
                        }
                    }
                }
                conn.config = cfg.clone();
                if conn.viewing {
                    state.screen.update_viewer_config(conn.id, cfg.clone());
                }
                Ok(json!({ "viewing": conn.viewing, "config": cfg.to_json() }))
            }
            Err(err) => Err(err),
        },
        _ => unreachable!(),
    };
    let reply = match outcome {
        Ok(data) => json!({ "type": "result", "id": id, "cmd": cmd, "ok": true, "data": data }),
        Err(err) => json!({
            "type": "result", "id": id, "cmd": cmd, "ok": false,
            "code": err.code, "error": err.message
        }),
    };
    let _ = send_value(socket, &reply).await;
}

async fn handle_text(socket: &mut WebSocket, text: &str, state: &Arc<AppState>, conn: &mut Conn) {
    let value = match serde_json::from_str::<Value>(text) {
        Ok(v) if v.is_object() => v,
        Ok(_) => {
            let _ = send_value(
                socket,
                &json!({
                    "type": "result", "id": null, "ok": false, "code": "bad_json",
                    "error": "메시지는 JSON 객체여야 합니다."
                }),
            )
            .await;
            return;
        }
        Err(_) => {
            let _ = send_value(
                socket,
                &json!({
                    "type": "result", "id": null, "ok": false, "code": "bad_json",
                    "error": "JSON 형식 오류"
                }),
            )
            .await;
            return;
        }
    };

    let mtype = value.get("type").and_then(Value::as_str).unwrap_or("");
    if mtype == "ping" {
        let t = value.get("t").cloned().unwrap_or(Value::Null);
        let _ = send_value(socket, &json!({ "type": "pong", "t": t, "server_ts": now_epoch() })).await;
    } else if mtype == "cmd" || value.get("cmd").is_some() {
        let cmd = value.get("cmd").and_then(Value::as_str).unwrap_or("");
        if matches!(cmd, "screen.start" | "screen.stop" | "screen.config") {
            handle_screen_command(socket, &value, cmd, state, conn).await;
        } else {
            let result = handle_command(&value, state).await;
            let _ = send_value(socket, &result).await;
        }
    } else {
        let id = value.get("id").cloned().unwrap_or(Value::Null);
        let _ = send_value(
            socket,
            &json!({
                "type": "result", "id": id, "ok": false, "code": "unknown_type",
                "error": format!("알 수 없는 메시지 타입: {mtype}")
            }),
        )
        .await;
    }
}

async fn handle_socket(mut socket: WebSocket, state: Arc<AppState>, client_key: String) {
    let hello = json!({
        "type": "hello", "app": APP_NAME, "version": VERSION, "hostname": state.hostname
    });
    if send_value(&mut socket, &hello).await.is_err() {
        return;
    }

    if !authenticate(&mut socket, &state, &client_key).await {
        let _ = socket.send(Message::Close(None)).await;
        return;
    }

    // Subscribe BEFORE waking the collector so no frame is missed.
    let mut rx = state.tx.subscribe();
    let previous = state.active_clients.fetch_add(1, Ordering::AcqRel);
    if previous == 0 {
        state.collector_notify.notify_one();
    }

    let (frame_tx, mut frame_rx) = mpsc::channel::<Arc<ScreenFrame>>(SCREEN_CHANNEL_CAPACITY);
    let mut conn = Conn {
        id: CONN_SEQ.fetch_add(1, Ordering::Relaxed),
        viewing: false,
        screen_tx: frame_tx,
        config: ScreenConfig::default(),
    };

    let mut alive = true;
    let latest = state.latest.borrow().clone();
    if let Some(text) = latest {
        if send_text(&mut socket, text).await.is_err() {
            alive = false;
        }
    }
    // Late-joining clients immediately see any active scheduled power countdown.
    if alive {
        let scheduled = json!({
            "type": "scheduled_action",
            "actions": state.scheduled_snapshot(),
        });
        if send_value(&mut socket, &scheduled).await.is_err() {
            alive = false;
        }
    }

    let mut ping_tick = interval(SERVER_PING_INTERVAL);
    ping_tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
    ping_tick.tick().await; // consume the immediate first tick

    let mut last_seen = Instant::now();

    while alive {
        let idle_deadline = TokioInstant::from_std(last_seen + IDLE_TIMEOUT);
        tokio::select! {
            incoming = socket.recv() => {
                match incoming {
                    Some(Ok(Message::Text(text))) => {
                        last_seen = Instant::now();
                        handle_text(&mut socket, text.as_str(), &state, &mut conn).await;
                    }
                    Some(Ok(Message::Close(_))) | None => alive = false,
                    Some(Ok(_)) => { last_seen = Instant::now(); }
                    Some(Err(_)) => alive = false,
                }
            }
            broadcast = rx.recv() => {
                match broadcast {
                    Ok(text) => {
                        // Screen capture errors only concern connections that are viewing.
                        let skip = !conn.viewing && text.contains("\"type\":\"screen_error\"");
                        if !skip && send_text(&mut socket, text).await.is_err() {
                            alive = false;
                        }
                    }
                    Err(RecvError::Lagged(_)) => { /* slow client: skip missed frames */ }
                    Err(RecvError::Closed) => alive = false,
                }
            }
            Some(frame) = frame_rx.recv() => {
                // 0x01 + header + JPEG — binary frame, no base64.
                let bytes = frame.encode_binary();
                if socket.send(Message::Binary(Bytes::from(bytes))).await.is_err() {
                    alive = false;
                }
            }
            _ = ping_tick.tick() => {
                if socket.send(Message::Ping(Bytes::new())).await.is_err() {
                    alive = false;
                }
            }
            _ = sleep_until(idle_deadline) => {
                alive = false;
            }
        }
    }

    if conn.viewing {
        state.screen.remove_viewer(conn.id);
    }
    state.active_clients.fetch_sub(1, Ordering::AcqRel);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::state::AuthThrottle;
    use std::str::FromStr;

    #[test]
    fn client_key_prefers_cf_header_only_from_loopback_proxy() {
        let loopback = Some(IpAddr::from_str("127.0.0.1").unwrap());
        assert_eq!(client_key(loopback, Some("203.0.113.7"), None), "203.0.113.7");
        assert_eq!(
            client_key(loopback, Some("203.0.113.7"), Some("198.51.100.9, 10.0.0.1")),
            "203.0.113.7"
        );
        assert_eq!(
            client_key(loopback, None, Some("198.51.100.9, 10.0.0.1")),
            "198.51.100.9"
        );
        // Loopback without proxy headers (local browser/CLI) keeps the peer key.
        assert_eq!(client_key(loopback, None, None), "127.0.0.1");
        // Cloudflare sometimes sends a bracketed/garbage value → fall through to XFF/peer.
        assert_eq!(
            client_key(loopback, Some("not-an-ip"), Some("198.51.100.10")),
            "198.51.100.10"
        );
        // Direct LAN peer: forwarding headers are untrusted and ignored.
        let lan = Some(IpAddr::from_str("192.168.0.42").unwrap());
        assert_eq!(client_key(lan, Some("203.0.113.7"), Some("198.51.100.9")), "192.168.0.42");
        // IPv6 loopback + IPv6 CF header.
        let v6 = Some(IpAddr::from_str("::1").unwrap());
        assert_eq!(client_key(v6, Some("2001:db8::1"), None), "2001:db8::1");
        assert_eq!(client_key(None, None, None), "unknown");
    }

    #[test]
    fn auth_throttle_locks_single_key_and_resets_others() {
        let throttle = AuthThrottle::new();
        let t0 = Instant::now();
        for i in 1..=4 {
            assert_eq!(throttle.record_failure("203.0.113.7", t0), i);
            assert!(throttle.locked_for("203.0.113.7", t0).is_none());
        }
        assert_eq!(throttle.record_failure("203.0.113.7", t0), 5);
        let lock = throttle.locked_for("203.0.113.7", t0).expect("locked");
        assert!(lock <= AuthThrottle::LOCKOUT && lock > Duration::from_secs(290), "{lock:?}");
        // Another client IP is unaffected (tunnel clients no longer share 127.0.0.1).
        assert!(throttle.locked_for("198.51.100.9", t0).is_none());
        assert_eq!(throttle.record_failure("198.51.100.9", t0), 1);

        // Lockout expires after LOCKOUT.
        let after = t0 + AuthThrottle::LOCKOUT + Duration::from_secs(1);
        assert!(throttle.locked_for("203.0.113.7", after).is_none());
        assert_eq!(throttle.record_failure("203.0.113.7", after), 1);

        // Success clears failures for that key.
        throttle.record_failure("198.51.100.9", t0);
        throttle.record_success("198.51.100.9");
        assert_eq!(throttle.record_failure("198.51.100.9", t0), 1);

        // Old failures outside WINDOW are discarded.
        let later = after + AuthThrottle::WINDOW + Duration::from_secs(1);
        assert_eq!(throttle.record_failure("203.0.113.7", later), 1);
        assert_eq!(throttle.record_failure("203.0.113.7", later), 2);
    }
}
