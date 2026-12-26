//! Command layer: validates JSON command messages and dispatches them.
//!
//! v1: volume / media / power / clipboard.
//! v2 adds: delayed power (delay_sec), power.status, settings, update.check /
//! update.apply, shell.exec, fs.*, proc.*, app.launch, url.open,
//! screen.capture / screen.monitors, mouse.*, key.*, app.version.
//! (`screen.start` / `screen.stop` / `screen.config` are handled in `ws.rs`
//! because they are tied to the connection's viewer registration.)

use std::sync::Arc;

use serde_json::{json, Value};

use crate::schedule::{self, PowerExec};
use crate::state::AppState;
use crate::{fsops, input, platform, procs, screen, shell, tunnel, update, MAX_CLIPBOARD_CHARS};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CmdError {
    pub code: &'static str,
    pub message: String,
}

impl CmdError {
    pub fn new(code: &'static str, message: impl Into<String>) -> Self {
        Self { code, message: message.into() }
    }
    pub fn unsupported(message: impl Into<String>) -> Self {
        Self::new("unsupported", message)
    }
    pub fn invalid(message: impl Into<String>) -> Self {
        Self::new("invalid_value", message)
    }
}

type CmdResult = Result<Value, CmdError>;

pub async fn blocking<F>(f: F) -> CmdResult
where
    F: FnOnce() -> CmdResult + Send + 'static,
{
    match tokio::task::spawn_blocking(f).await {
        Ok(result) => result,
        Err(err) => Err(CmdError::new("error", format!("작업 실행 실패: {err}"))),
    }
}

fn parse_number(value: Option<&Value>) -> Option<f64> {
    match value? {
        Value::Number(n) => n.as_f64().filter(|v| v.is_finite()),
        _ => None,
    }
}

fn parse_volume(value: Option<&Value>) -> Result<f32, CmdError> {
    let n = parse_number(value).ok_or_else(|| CmdError::invalid("value 는 0~100 사이의 숫자여야 합니다."))?;
    if !(0.0..=100.0).contains(&n) {
        return Err(CmdError::invalid("value 는 0~100 사이의 숫자여야 합니다."));
    }
    Ok(n as f32)
}

fn parse_delta(value: Option<&Value>) -> Result<i32, CmdError> {
    let n = parse_number(value).ok_or_else(|| CmdError::invalid("delta 는 -100~100 사이의 숫자여야 합니다."))?;
    if !(-100.0..=100.0).contains(&n) {
        return Err(CmdError::invalid("delta 는 -100~100 사이의 숫자여야 합니다."));
    }
    Ok(n.round() as i32)
}

fn parse_scroll_int(msg: &Value, key: &str) -> Result<i32, CmdError> {
    match msg.get(key) {
        None | Some(Value::Null) => Ok(0),
        Some(v) => match v.as_i64() {
            Some(n) if (-30..=30).contains(&n) => Ok(n as i32),
            _ => Err(CmdError::invalid(format!(
                "{key} 는 -30~30 사이의 정수여야 합니다."
            ))),
        },
    }
}

const MAX_UPDATE_JSON: usize = 4 * 1024 * 1024;

/// Handle one command JSON object and return the `result` JSON object.
pub async fn handle_command(msg: &Value, state: &Arc<AppState>) -> Value {
    let cmd = msg.get("cmd").and_then(Value::as_str).unwrap_or("");
    let id = msg.get("id").cloned().unwrap_or(Value::Null);

    if cmd.is_empty() {
        return json!({
            "type": "result", "id": id, "cmd": cmd, "ok": false,
            "code": "invalid_command", "error": "cmd 필드가 필요합니다."
        });
    }

    let outcome: CmdResult = match cmd {
        // ------------------------------------------------------------ v1 core
        "volume.get" => blocking(platform::volume_get).await,
        "volume.set" => match parse_volume(msg.get("value")) {
            Ok(level) => blocking(move || platform::volume_set(level)).await,
            Err(err) => Err(err),
        },
        "volume.step" => match parse_delta(msg.get("delta")) {
            Ok(delta) => blocking(move || platform::volume_step(delta)).await,
            Err(err) => Err(err),
        },
        "volume.mute_toggle" => blocking(platform::volume_mute_toggle).await,
        "volume.mute" => match msg.get("value").and_then(Value::as_bool) {
            Some(muted) => blocking(move || platform::volume_mute(muted)).await,
            None => Err(CmdError::invalid("value 는 true/false 여야 합니다.")),
        },
        "media.play_pause" => blocking(|| platform::media_key("play_pause")).await,
        "media.prev" => blocking(|| platform::media_key("prev")).await,
        "media.next" => blocking(|| platform::media_key("next")).await,
        "clipboard.set" => match msg.get("text").and_then(Value::as_str) {
            Some(text) if !text.is_empty() => {
                if text.chars().count() > MAX_CLIPBOARD_CHARS {
                    Err(CmdError::invalid(format!(
                        "text 는 {MAX_CLIPBOARD_CHARS}자를 넘을 수 없습니다."
                    )))
                } else {
                    let owned = text.to_string();
                    blocking(move || platform::clipboard_set(&owned)).await
                }
            }
            _ => Err(CmdError::invalid("text 는 비어 있지 않은 문자열이어야 합니다.")),
        },

        // ------------------------------------------------------------ power v2
        "power.status" => Ok(json!({ "actions": state.scheduled_snapshot() })),
        "power.cancel" => {
            if cfg!(windows) {
                schedule::cancel_power(state).await
            } else {
                blocking(|| platform::power("cancel")).await
            }
        }
        "power.lock" => match schedule::parse_delay_sec(msg, 0) {
            Ok(delay) => {
                schedule::schedule_power(
                    state,
                    "lock",
                    Some(delay),
                    schedule::parse_reason(msg),
                    schedule::production_exec(),
                )
                .await
            }
            Err(err) => Err(err),
        },
        "power.sleep" | "power.restart" | "power.shutdown" => {
            if msg.get("confirm") != Some(&Value::Bool(true)) {
                Err(CmdError::new(
                    "confirmation_required",
                    "이 명령은 confirm: true 확인 플래그가 필요합니다.",
                ))
            } else {
                let action = cmd.strip_prefix("power.").unwrap_or(cmd).to_string();
                let default_delay = if action == "sleep" { 0 } else { schedule::DEFAULT_RESTART_DELAY_SEC };
                match schedule::parse_delay_sec(msg, default_delay) {
                    Ok(delay) => {
                        let reason = schedule::parse_reason(msg);
                        let exec: PowerExec = schedule::production_exec();
                        schedule::schedule_power(state, &action, Some(delay), reason, exec).await
                    }
                    Err(err) => Err(err),
                }
            }
        }

        // ------------------------------------------------------------ app / settings
        "app.version" => Ok(json!({
            "name": crate::APP_NAME,
            "version": crate::VERSION,
            "hostname": state.hostname,
            "os": state.os_label,
            "platform": std::env::consts::OS,
            "update_repo": state.update_repo(),
            "tunnel": state.tunnel_enabled(),
            "tunnel_url": state.tunnel_url(),
            "public_url": state.public_url(),
            "remote_url": state.remote_url(),
        })),
        "settings.get" => Ok(json!({
            "update_repo": state.update_repo(),
            "tunnel": state.tunnel_enabled(),
            "tunnel_url": state.tunnel_url(),
            "public_url": state.public_url(),
            "remote_url": state.remote_url(),
        })),
        "settings.set" => {
            let key = msg.get("key").and_then(Value::as_str).unwrap_or("");
            match key {
                "update_repo" => match msg.get("value").and_then(Value::as_str) {
                    Some(value) => state.set_update_repo(value).map(|_| json!({
                        "update_repo": state.update_repo(),
                        "tunnel": state.tunnel_enabled(),
                        "public_url": state.public_url(),
                    })),
                    None => Err(CmdError::invalid("value (owner/repo 문자열) 가 필요합니다.")),
                },
                "public_url" => {
                    let raw = match msg.get("value") {
                        None | Some(Value::Null) => Some(""),
                        Some(Value::String(s)) => Some(s.as_str()),
                        Some(_) => return result_json(id, cmd, Err(CmdError::invalid("value (외부 주소 문자열, 빈 값=해제) 가 필요합니다."))),
                    };
                    let normalized = match raw.map(str::trim).filter(|s| !s.is_empty()) {
                        Some(url) => match tunnel::normalize_public_url(url) {
                            Ok(u) => Some(u),
                            Err(e) => return result_json(id, cmd, Err(CmdError::invalid(e))),
                        },
                        None => None,
                    };
                    state.set_public_url(normalized.clone());
                    // v6: empty value explicitly turns off the built-in fixed domain (persisted as "public_url": "").
                    state.set_public_url_cleared(normalized.is_none());
                    state.save_tunnel_config().map(|_| json!({
                        "public_url": state.public_url(),
                        "remote_url": state.remote_url(),
                        "public_url_cleared": state.public_url_cleared(),
                    }))
                }
                "tunnel" => match msg.get("value").and_then(Value::as_bool) {
                    Some(enabled) => {
                        state.set_tunnel_enabled(enabled);
                        state.save_tunnel_config().map(|_| json!({
                            "tunnel": state.tunnel_enabled(),
                            "note": "tunnel 설정은 다음 서버 시작부터 적용됩니다.",
                        }))
                    }
                    None => Err(CmdError::invalid("value (true/false) 가 필요합니다.")),
                },
                other => Err(CmdError::invalid(format!("알 수 없는 설정 키: {other}"))),
            }
        }

        // ------------------------------------------------------------ update
        "update.check" => {
            let repo = msg
                .get("repo")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
                .unwrap_or_else(|| state.update_repo());
            blocking(move || {
                update::check_update_with(&repo, &|url| update::http_get(url, MAX_UPDATE_JSON))
                    .map(|check| check.to_json())
            })
            .await
        }
        "update.apply" => {
            let repo = msg
                .get("repo")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
                .unwrap_or_else(|| state.update_repo());
            let result = blocking(move || update::apply_update(&repo)).await;
            if let Ok(data) = &result {
                if data.get("updated").and_then(Value::as_bool) == Some(true) {
                    // Give the WS result time to flush, then shut the server down.
                    let state = state.clone();
                    tokio::spawn(async move {
                        tokio::time::sleep(std::time::Duration::from_millis(700)).await;
                        state.shutdown.notify_waiters();
                    });
                }
            }
            result
        }

        // ------------------------------------------------------------ shell
        "shell.exec" => match msg.get("command").and_then(Value::as_str) {
            Some(command) if !command.trim().is_empty() => {
                let shell_kind = match shell::validate_shell(msg.get("shell").and_then(Value::as_str)) {
                    Ok(s) => s,
                    Err(e) => return result_json(id, cmd, Err(e)),
                };
                let cwd = msg.get("cwd").and_then(Value::as_str).map(str::to_string);
                let timeout_sec = msg.get("timeout_sec").and_then(Value::as_u64);
                let command = command.to_string();
                blocking(move || shell::exec(&command, &shell_kind, cwd.as_deref(), timeout_sec)).await
            }
            _ => Err(CmdError::invalid("command (비어 있지 않은 문자열) 가 필요합니다.")),
        },

        // ------------------------------------------------------------ filesystem
        "fs.list" | "fs.read" | "fs.write" | "fs.edit" | "fs.mkdir" | "fs.move" | "fs.delete" => {
            let args = msg.clone();
            let name = cmd.to_string();
            blocking(move || match name.as_str() {
                "fs.list" => fsops::fs_list(&args),
                "fs.read" => fsops::fs_read(&args),
                "fs.write" => fsops::fs_write(&args),
                "fs.edit" => fsops::fs_edit(&args),
                "fs.mkdir" => fsops::fs_mkdir(&args),
                "fs.move" => fsops::fs_move(&args),
                "fs.delete" => fsops::fs_delete(&args),
                _ => unreachable!(),
            })
            .await
        }

        // ------------------------------------------------------------ processes
        "proc.list" => {
            let args = msg.clone();
            blocking(move || procs::list(&args)).await
        }
        "proc.kill" => {
            let args = msg.clone();
            blocking(move || procs::kill(&args)).await
        }

        // ------------------------------------------------------------ apps / urls
        "app.launch" => {
            let args = msg.clone();
            blocking(move || fsops::app_launch(&args)).await
        }
        "url.open" => {
            let args = msg.clone();
            blocking(move || fsops::url_open(&args)).await
        }

        // ------------------------------------------------------------ screen
        "screen.capture" => match screen::ScreenConfig::from_args(msg) {
            Ok(cfg) => blocking(move || screen::capture_single(&cfg)).await,
            Err(e) => Err(e),
        },
        "screen.monitors" => {
            blocking(|| screen::desktop_info_json().map_err(CmdError::unsupported)).await
        }

        // ------------------------------------------------------------ mouse
        "mouse.move" => {
            let abs = match (parse_number(msg.get("x")), parse_number(msg.get("y"))) {
                (Some(x), Some(y)) => {
                    if !(0.0..=1.0).contains(&x) || !(0.0..=1.0).contains(&y) {
                        return result_json(
                            id,
                            cmd,
                            Err(CmdError::invalid("x, y 는 0.0~1.0 사이의 정규화 좌표여야 합니다.")),
                        );
                    }
                    Some((x, y))
                }
                _ => None,
            };
            let rel = match (msg.get("dx"), msg.get("dy")) {
                (None, None) => None,
                (dx, dy) => {
                    let dx = dx.and_then(Value::as_i64).unwrap_or(0);
                    let dy = dy.and_then(Value::as_i64).unwrap_or(0);
                    if dx.abs() > 4000 || dy.abs() > 4000 {
                        return result_json(
                            id,
                            cmd,
                            Err(CmdError::invalid("dx, dy 는 -4000~4000 사이의 정수여야 합니다.")),
                        );
                    }
                    Some((dx as i32, dy as i32))
                }
            };
            match (abs, rel) {
                (Some((x, y)), _) => {
                    // Optional `monitor` (index) means x/y are normalized inside that
                    // monitor instead of across the whole virtual desktop.
                    if let Some(mv) = msg.get("monitor") {
                        match mv.as_u64() {
                            Some(m) if m <= 15 => {
                                let monitor = m as usize;
                                blocking(move || input::mouse_move_monitor(monitor, x, y)).await
                            }
                            _ => Err(CmdError::invalid("monitor 는 0~15 사이의 정수여야 합니다.")),
                        }
                    } else {
                        blocking(move || input::mouse_move_abs(x, y)).await
                    }
                }
                (None, Some((dx, dy))) => blocking(move || input::mouse_move_rel(dx, dy)).await,
                (None, None) => Err(CmdError::invalid(
                    "x·y(절대 0~1) 또는 dx·dy(상대 픽셀) 중 하나가 필요합니다.",
                )),
            }
        }
        "mouse.click" => {
            let button = msg.get("button").and_then(Value::as_str).unwrap_or("left").to_string();
            let double = msg.get("double").and_then(Value::as_bool).unwrap_or(false);
            blocking(move || input::mouse_click(&button, double)).await
        }
        "mouse.down" | "mouse.up" => {
            let button = msg.get("button").and_then(Value::as_str).unwrap_or("left").to_string();
            let down = cmd == "mouse.down";
            blocking(move || {
                if down {
                    input::mouse_down(&button)
                } else {
                    input::mouse_up(&button)
                }
            })
            .await
        }
        "mouse.scroll" => {
            let dy = match parse_scroll_int(msg, "dy") {
                Ok(v) => v,
                Err(e) => return result_json(id, cmd, Err(e)),
            };
            let dx = match parse_scroll_int(msg, "dx") {
                Ok(v) => v,
                Err(e) => return result_json(id, cmd, Err(e)),
            };
            blocking(move || input::mouse_scroll(dy, dx)).await
        }

        // ------------------------------------------------------------ keyboard
        "key.type" => match msg.get("text").and_then(Value::as_str) {
            Some(text) => {
                let text = text.to_string();
                blocking(move || input::key_type(&text)).await
            }
            None => Err(CmdError::invalid("text (문자열) 가 필요합니다.")),
        },
        "key.press" => match msg.get("combo").and_then(Value::as_str) {
            Some(combo) => {
                let combo = combo.to_string();
                blocking(move || input::key_press(&combo)).await
            }
            None => Err(CmdError::invalid("combo (예: Ctrl+C, Alt+Tab, Enter) 가 필요합니다.")),
        },

        _ => Err(CmdError::new("unknown_command", format!("알 수 없는 명령: {cmd}"))),
    };

    result_json(id, cmd, outcome)
}

fn result_json(id: Value, cmd: &str, outcome: CmdResult) -> Value {
    match outcome {
        Ok(data) => json!({ "type": "result", "id": id, "cmd": cmd, "ok": true, "data": data }),
        Err(err) => json!({
            "type": "result", "id": id, "cmd": cmd, "ok": false,
            "code": err.code, "error": err.message
        }),
    }
}

#[cfg(test)]
pub(crate) mod test_support {
    use super::*;

    pub fn test_state() -> Arc<AppState> {
        let mut state = AppState::new("123456".to_string());
        // Isolate config.json so settings.set tests never touch the real user config.
        state.config_path = std::env::temp_dir().join(format!("pc-remote-ctl-cfg-{}.json", std::process::id()));
        let _ = std::fs::remove_file(&state.config_path);
        Arc::new(state)
    }

    pub fn result_of(state: &Arc<AppState>, cmd: &str, extra: Value) -> Value {
        let mut msg = json!({ "id": "t1", "cmd": cmd });
        if let (Some(map), Some(extra)) = (msg.as_object_mut(), extra.as_object()) {
            for (k, v) in extra {
                map.insert(k.clone(), v.clone());
            }
        }
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(handle_command(&msg, state))
    }
}

#[cfg(test)]
mod tests {
    use super::test_support::*;
    use super::*;

    #[test]
    fn unknown_and_invalid_commands() {
        let state = test_state();
        let r = result_of(&state, "does.not.exist", json!({}));
        assert_eq!(r["ok"], false);
        assert_eq!(r["code"], "unknown_command");
        assert_eq!(r["id"], "t1");

        let msg = json!({ "id": "b" });
        let r = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(handle_command(&msg, &state));
        assert_eq!(r["code"], "invalid_command");
    }

    #[test]
    fn validates_arguments_before_platform_dispatch() {
        let state = test_state();
        assert_eq!(result_of(&state, "volume.set", json!({ "value": 150 }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "volume.set", json!({ "value": "loud" }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "volume.step", json!({ "delta": true }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "clipboard.set", json!({}))["code"], "invalid_value");
        assert_eq!(result_of(&state, "clipboard.set", json!({ "text": "" }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "shell.exec", json!({}))["code"], "invalid_value");
        assert_eq!(result_of(&state, "shell.exec", json!({ "command": "ls", "shell": "bash" }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "fs.read", json!({}))["code"], "invalid_value");
        assert_eq!(result_of(&state, "fs.edit", json!({ "path": "x", "old_text": "" }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "proc.kill", json!({}))["code"], "invalid_value");
        assert_eq!(result_of(&state, "key.press", json!({}))["code"], "invalid_value");
        assert_eq!(result_of(&state, "mouse.click", json!({ "button": "tuxtax" }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "mouse.move", json!({}))["code"], "invalid_value");
        assert_eq!(result_of(&state, "mouse.move", json!({ "x": 2.0, "y": 0.5 }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "mouse.move", json!({ "x": 0.5, "y": 0.5, "monitor": 99 }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "mouse.move", json!({ "x": 0.5, "y": 0.5, "monitor": -1 }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "mouse.scroll", json!({ "dy": 0, "dx": 0 }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "url.open", json!({ "url": "file:///etc/passwd" }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "settings.set", json!({ "key": "bogus", "value": "x" }))["code"], "invalid_value");
        assert_eq!(result_of(&state, "settings.set", json!({ "key": "update_repo", "value": "no-slash" }))["code"], "invalid_value");
    }

    #[test]
    fn power_actions_need_confirm_flag_and_validate_delay() {
        let state = test_state();
        for cmd in ["power.sleep", "power.restart", "power.shutdown"] {
            let r = result_of(&state, cmd, json!({}));
            assert_eq!(r["code"], "confirmation_required", "{cmd}");
            let r = result_of(&state, cmd, json!({ "confirm": "yes" }));
            assert_eq!(r["code"], "confirmation_required", "{cmd} non-bool confirm");
        }
        // lock and cancel do not need confirmation
        assert_ne!(result_of(&state, "power.lock", json!({}))["code"], "confirmation_required");
        assert_ne!(result_of(&state, "power.cancel", json!({}))["code"], "confirmation_required");
        // delay validation happens before platform dispatch (Windows or not)
        let r = result_of(&state, "power.restart", json!({ "confirm": true, "delay_sec": 99_999_999 }));
        assert_eq!(r["code"], "invalid_value", "{r}");
        let r = result_of(&state, "power.sleep", json!({ "confirm": true, "delay_sec": -1 }));
        assert_eq!(r["code"], "invalid_value", "{r}");
        let r = result_of(&state, "power.restart", json!({ "confirm": true, "delay_sec": 10800 }));
        if cfg!(not(windows)) {
            assert_eq!(r["code"], "unsupported", "{r}");
        }
    }

    #[test]
    fn power_status_lists_empty_schedule() {
        let state = test_state();
        let r = result_of(&state, "power.status", json!({}));
        assert_eq!(r["ok"], true);
        assert_eq!(r["data"]["actions"].as_array().unwrap().len(), 0);
    }

    #[test]
    fn app_version_and_settings_roundtrip() {
        let state = test_state();
        let r = result_of(&state, "app.version", json!({}));
        assert_eq!(r["ok"], true);
        assert_eq!(r["data"]["version"], crate::VERSION);
        assert_eq!(r["data"]["name"], crate::APP_NAME);
        // v3.2.0 tunnel fields are always present (null until configured/started).
        assert!(r["data"].get("tunnel_url").is_some());
        assert!(r["data"].get("remote_url").is_some());
        let r = result_of(&state, "settings.get", json!({}));
        assert!(r["data"]["update_repo"].as_str().unwrap().contains('/'));
        assert!(r["data"].get("public_url").is_some());
        assert_eq!(r["data"]["tunnel_url"], Value::Null);
        let r = result_of(&state, "settings.set", json!({ "key": "public_url", "value": "https://remote.koharu.live/" }));
        assert_eq!(r["data"]["public_url"], "https://remote.koharu.live");
        assert_eq!(r["data"]["remote_url"], "https://remote.koharu.live");
        let r = result_of(&state, "settings.set", json!({ "key": "public_url", "value": "ftp://bad" }));
        assert_eq!(r["code"], "invalid_value");
        let r = result_of(&state, "settings.set", json!({ "key": "public_url", "value": "" }));
        assert_eq!(r["data"]["public_url"], Value::Null);
        assert_eq!(r["data"]["public_url_cleared"], true);
        // v6: clearing the fixed domain is persisted as "public_url": "".
        let saved = update::load_config(&state.config_path);
        assert!(saved.public_url_cleared);
        assert!(saved.public_url.is_none());
        // Setting an address again turns the external default/custom URL back on in config.
        let r = result_of(&state, "settings.set", json!({ "key": "public_url", "value": "https://remote.koharu.live" }));
        assert_eq!(r["data"]["public_url"], "https://remote.koharu.live");
        assert_eq!(r["data"]["public_url_cleared"], false);
        assert!(!update::load_config(&state.config_path).public_url_cleared);
        let _ = std::fs::remove_file(&state.config_path);
        let r = result_of(&state, "settings.set", json!({ "key": "tunnel", "value": true }));
        assert_eq!(r["ok"], true);
        assert_eq!(r["data"]["tunnel"], true);
        // Restore the persisted config so later runs/tests start from the LAN-only default.
        let r = result_of(&state, "settings.set", json!({ "key": "tunnel", "value": false }));
        assert_eq!(r["data"]["tunnel"], false);
        let r = result_of(&state, "settings.set", json!({ "key": "update_repo", "value": "Koharu81/pc-iot-remote" }));
        assert_eq!(r["ok"], true);
        assert_eq!(r["data"]["update_repo"], "Koharu81/pc-iot-remote");
    }

    #[test]
    fn shell_and_fs_work_on_this_platform() {
        let state = test_state();
        if cfg!(not(windows)) {
            let r = result_of(&state, "shell.exec", json!({ "command": "echo hi", "shell": "sh" }));
            assert_eq!(r["ok"], true, "{r}");
            assert_eq!(r["data"]["stdout"], "hi\n");
            assert_eq!(r["data"]["exit_code"], 0);
        }
        let dir = std::env::temp_dir().join(format!("pc-remote-ctl-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let file = dir.join("a.txt");
        let r = result_of(&state, "fs.write", json!({ "path": file, "content": "hello" }));
        assert_eq!(r["ok"], true, "{r}");
        let r = result_of(&state, "fs.read", json!({ "path": file }));
        assert_eq!(r["data"]["content"], "hello");
        let r = result_of(&state, "fs.list", json!({ "path": dir }));
        assert_eq!(r["data"]["count"], 1);
        let r = result_of(&state, "proc.list", json!({ "limit": 5 }));
        assert_eq!(r["ok"], true, "{r}");
        let r = result_of(&state, "fs.delete", json!({ "path": dir, "recursive": true }));
        assert_eq!(r["ok"], true, "{r}");
    }

    #[cfg(not(windows))]
    #[test]
    fn non_windows_commands_report_unsupported() {
        let state = test_state();
        let cases: Vec<(&str, Value)> = vec![
            ("volume.get", json!({})),
            ("volume.set", json!({ "value": 50 })),
            ("volume.step", json!({ "delta": 5 })),
            ("volume.mute_toggle", json!({})),
            ("volume.mute", json!({ "value": true })),
            ("media.play_pause", json!({})),
            ("media.prev", json!({})),
            ("media.next", json!({})),
            ("power.lock", json!({})),
            ("power.sleep", json!({ "confirm": true })),
            ("power.restart", json!({ "confirm": true })),
            ("power.shutdown", json!({ "confirm": true, "delay_sec": 10800 })),
            ("power.cancel", json!({})),
            ("clipboard.set", json!({ "text": "안녕하세요" })),
            ("screen.capture", json!({})),
            ("screen.monitors", json!({})),
            ("mouse.move", json!({ "x": 0.5, "y": 0.5 })),
            ("mouse.move", json!({ "x": 0.5, "y": 0.5, "monitor": 1 })),
            ("mouse.move", json!({ "dx": 10, "dy": 0 })),
            ("mouse.click", json!({ "button": "left" })),
            ("mouse.down", json!({ "button": "left" })),
            ("mouse.up", json!({ "button": "left" })),
            ("mouse.scroll", json!({ "dy": 1 })),
            ("key.type", json!({ "text": "안녕" })),
            ("key.press", json!({ "combo": "Ctrl+C" })),
        ];
        for (cmd, extra) in cases {
            let r = result_of(&state, cmd, extra);
            assert_eq!(r["ok"], false, "{cmd}");
            assert_eq!(r["code"], "unsupported", "{cmd}: {r}");
            let error = r["error"].as_str().unwrap_or("");
            assert!(error.contains("Windows"), "{cmd} error should mention Windows: {error}");
        }
    }
}
