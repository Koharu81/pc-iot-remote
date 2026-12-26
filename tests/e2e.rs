//! End-to-end tests: start the real `pc-iot-remote` binary on an ephemeral
//! port and talk to it over real TCP/HTTP/WebSocket.

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpStream, UdpSocket};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio_tungstenite::tungstenite::Message;

const PIN: &str = "246801";
const START_TIMEOUT: Duration = Duration::from_secs(20);
const RECV_TIMEOUT: Duration = Duration::from_secs(8);

type Ws = tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

/// Isolate `config.json` (XDG_CONFIG_HOME on Linux/macOS, APPDATA on Windows) in a temp folder
/// and disable the v6 launch-time GitHub release check so tests stay offline/deterministic.
fn isolate_config(cmd: &mut Command, tag: &str) {
    let dir = std::env::temp_dir().join(format!("pc-remote-e2e-{tag}-{}", std::process::id()));
    let _ = std::fs::create_dir_all(&dir);
    cmd.env("XDG_CONFIG_HOME", &dir)
        .env("APPDATA", &dir)
        .env("PC_REMOTE_NO_UPDATE_CHECK", "1");
}

/// Spawn the real binary and collect stdout lines until `done(line)` is true or 5 s pass.
fn spawn_and_collect(mut cmd: Command, stop_marker: &str) -> String {
    let mut child = cmd
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .expect("spawn pc-iot-remote");
    let stdout = child.stdout.take().expect("stdout piped");
    let (tx, rx) = std::sync::mpsc::channel::<String>();
    std::thread::spawn(move || {
        for line in BufReader::new(stdout).lines().map_while(Result::ok) {
            let _ = tx.send(line);
        }
    });
    let mut banner = String::new();
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        if let Ok(line) = rx.recv_timeout(Duration::from_millis(200)) {
            banner.push_str(&line);
            banner.push('\n');
            if line.contains(stop_marker) {
                break;
            }
        }
    }
    let _ = child.kill();
    let _ = child.wait();
    banner
}

struct Server {
    child: Child,
    #[allow(dead_code)]
    base_url: String,
    port: u16,
}

impl Server {
    async fn start() -> Server {
        let exe = env!("CARGO_BIN_EXE_pc-iot-remote");
        let mut cmd = Command::new(exe);
        cmd.args(["--host", "127.0.0.1", "--port", "0", "--pin", PIN, "--no-qr"]);
        isolate_config(&mut cmd, "srv");
        let mut child = cmd
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .expect("spawn pc-iot-remote");
        let stdout = child.stdout.take().expect("stdout piped");

        let (tx, rx) = tokio::sync::oneshot::channel::<String>();
        std::thread::spawn(move || {
            let mut tx = Some(tx);
            for line in BufReader::new(stdout).lines() {
                let Ok(line) = line else { break };
                if let Some(t) = tx.take() {
                    if let Some(url) = line.strip_prefix("Listening on ") {
                        let _ = t.send(url.trim().trim_end_matches('/').to_string());
                    } else {
                        tx = Some(t);
                    }
                }
            }
        });

        let base_url = tokio::time::timeout(START_TIMEOUT, rx)
            .await
            .expect("server did not start in time")
            .expect("server did not print 'Listening on'");
        let port: u16 = base_url
            .rsplit(':')
            .next()
            .and_then(|p| p.parse().ok())
            .expect("port in Listening url");
        Server { child, base_url, port }
    }

    fn ws_url(&self) -> String {
        format!("ws://127.0.0.1:{}/ws", self.port)
    }

    /// Minimal raw HTTP/1.1 GET over std TcpStream.
    fn http_get(&self, path: &str) -> (u16, String, Vec<u8>) {
        let mut stream = TcpStream::connect(("127.0.0.1", self.port)).expect("tcp connect");
        stream.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
        let request = format!("GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n");
        stream.write_all(request.as_bytes()).unwrap();
        let mut raw = Vec::new();
        stream.read_to_end(&mut raw).expect("read http response");
        let split = raw
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .expect("http header terminator");
        let head = String::from_utf8_lossy(&raw[..split]).to_string();
        let body = raw[split + 4..].to_vec();
        let status = head
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse::<u16>().ok())
            .expect("http status");
        let mut headers: Vec<(String, String)> = Vec::new();
        for line in head.lines().skip(1) {
            if let Some((k, v)) = line.split_once(':') {
                headers.push((k.trim().to_ascii_lowercase(), v.trim().to_string()));
            }
        }
        let header_text = headers
            .iter()
            .map(|(k, v)| format!("{k}: {v}\n"))
            .collect::<String>();
        (status, header_text, body)
    }
}

impl Drop for Server {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

async fn connect(server: &Server) -> Ws {
    let (ws, _resp) = tokio_tungstenite::connect_async(server.ws_url())
        .await
        .expect("ws connect");
    ws
}

async fn send_json(ws: &mut Ws, value: &Value) {
    ws.send(Message::Text(serde_json::to_string(value).unwrap().into()))
        .await
        .expect("ws send");
}

async fn recv_json(ws: &mut Ws, timeout: Duration) -> Value {
    let deadline = Instant::now() + timeout;
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        assert!(!remaining.is_zero(), "timed out waiting for ws message");
        let msg = tokio::time::timeout(remaining, ws.next())
            .await
            .unwrap_or_else(|_| panic!("timed out waiting for ws message"))
            .expect("stream ended unexpectedly")
            .expect("ws error");
        match msg {
            Message::Text(text) => return serde_json::from_str(text.as_str()).expect("valid json frame"),
            Message::Close(frame) => panic!("socket closed while waiting: {frame:?}"),
            _ => continue, // ping / pong frames
        }
    }
}

async fn recv_type(ws: &mut Ws, wanted: Option<&str>, timeout: Duration) -> Value {
    let deadline = Instant::now() + timeout;
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        let msg = recv_json(ws, remaining).await;
        if wanted.is_none() || msg.get("type").and_then(Value::as_str) == wanted {
            return msg;
        }
    }
}

async fn authenticate(ws: &mut Ws, pin: &str) -> Value {
    send_json(ws, &json!({ "type": "auth", "pin": pin })).await;
    recv_type(ws, Some("auth_result"), RECV_TIMEOUT).await
}

async fn authenticated(server: &Server) -> Ws {
    let mut ws = connect(server).await;
    let hello = recv_type(&mut ws, Some("hello"), RECV_TIMEOUT).await;
    assert_eq!(hello["app"], "PC IoT Remote");
    let result = authenticate(&mut ws, PIN).await;
    assert_eq!(result["ok"], true, "auth should succeed: {result}");
    ws
}

async fn command(ws: &mut Ws, cmd: &str, args: Value) -> Value {
    let id = format!("t-{}", Instant::now().elapsed().as_nanos() as u64 + rand_id());
    let mut payload = json!({ "type": "cmd", "id": id, "cmd": cmd });
    if let (Some(map), Some(extra)) = (payload.as_object_mut(), args.as_object()) {
        for (k, v) in extra {
            map.insert(k.clone(), v.clone());
        }
    }
    send_json(ws, &payload).await;
    let deadline = Instant::now() + RECV_TIMEOUT;
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        let msg = recv_json(ws, remaining).await;
        if msg.get("type") == Some(&json!("result")) && msg.get("id") == Some(&json!(id)) {
            return msg;
        }
    }
}

fn rand_id() -> u64 {
    use std::sync::atomic::{AtomicU64, Ordering};
    static COUNTER: AtomicU64 = AtomicU64::new(1);
    COUNTER.fetch_add(1, Ordering::Relaxed) * 1_000_003
}

// ---------------------------------------------------------------------------
// HTTP / embedded PWA
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn static_shell_is_served() {
    let server = Server::start().await;

    let (status, headers, body) = server.http_get("/");
    assert_eq!(status, 200);
    assert!(headers.contains("no-store"), "index should not be cached: {headers}");
    let html = String::from_utf8(body).unwrap();
    assert!(html.contains("<title>PC Remote</title>"));
    assert!(html.contains("rel=\"manifest\""));
    assert!(html.contains("id=\"confirmSheet\""));
    assert!(html.contains("id=\"volSlider\""));
    assert!(html.contains("overflow-wrap: anywhere"));

    let (status, _h, body) = server.http_get("/manifest.json");
    assert_eq!(status, 200);
    let manifest: Value = serde_json::from_slice(&body).expect("manifest json");
    assert_eq!(manifest["display"], "standalone");
    assert_eq!(manifest["start_url"], "/");
    let icons = manifest["icons"].as_array().expect("icons array");
    let sizes: Vec<&str> = icons.iter().filter_map(|i| i["sizes"].as_str()).collect();
    assert!(sizes.contains(&"192x192"));
    assert!(sizes.contains(&"512x512"));

    for icon in icons {
        let src = icon["src"].as_str().unwrap();
        let (status, headers, body) = server.http_get(src);
        assert_eq!(status, 200, "{src}");
        assert!(headers.contains("image/png"), "{src}: {headers}");
        assert!(body.starts_with(&[0x89, b'P', b'N', b'G']), "{src} is not a PNG");
    }
    // real dimensions from the PNG IHDR
    let (_, _, icon192) = server.http_get("/icon-192.png");
    assert_eq!(&icon192[16..20], &192u32.to_be_bytes());
    let (_, _, icon512) = server.http_get("/icon-512.png");
    assert_eq!(&icon512[16..20], &512u32.to_be_bytes());

    let (status, _h, body) = server.http_get("/sw.js");
    assert_eq!(status, 200);
    assert!(String::from_utf8_lossy(&body).contains("caches.open"));

    let (status, _h, _b) = server.http_get("/does-not-exist.txt");
    assert_eq!(status, 404);
}

// ---------------------------------------------------------------------------
// Auth
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn hello_and_wrong_pin_then_success() {
    let server = Server::start().await;
    let mut ws = connect(&server).await;

    let hello = recv_type(&mut ws, Some("hello"), RECV_TIMEOUT).await;
    assert_eq!(hello["app"], "PC IoT Remote");
    assert!(!hello["hostname"].as_str().unwrap_or("").is_empty());

    let wrong = if PIN == "000000" { "111111" } else { "000000" };
    let result = authenticate(&mut ws, wrong).await;
    assert_eq!(result["ok"], false);
    assert_eq!(result["code"], "bad_pin");
    assert_eq!(result["attempts_left"], 4);

    // A command before a successful auth must not run.
    send_json(&mut ws, &json!({ "type": "cmd", "id": "pre-auth", "cmd": "volume.get" })).await;
    let guarded = recv_type(&mut ws, Some("auth_result"), RECV_TIMEOUT).await;
    assert_eq!(guarded["code"], "auth_required");

    // The correct PIN on the same connection still succeeds and telemetry flows.
    let ok = authenticate(&mut ws, PIN).await;
    assert_eq!(ok["ok"], true, "{ok}");
    let telemetry = recv_type(&mut ws, Some("telemetry"), RECV_TIMEOUT).await;
    assert_eq!(telemetry["type"], "telemetry");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn lockout_after_five_wrong_attempts() {
    let server = Server::start().await;
    let mut ws = connect(&server).await;
    recv_type(&mut ws, Some("hello"), RECV_TIMEOUT).await;

    let wrong = if PIN == "000000" { "111111" } else { "000000" };
    let mut last = Value::Null;
    for _ in 0..5 {
        last = authenticate(&mut ws, wrong).await;
        assert_eq!(last["ok"], false);
    }
    assert_eq!(last["code"], "locked_out");
    assert_eq!(last["attempts_left"], 0);

    // Server closes with the dedicated code 4003.
    let mut close_code = None;
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        match tokio::time::timeout_at(deadline.into(), ws.next()).await {
            Ok(Some(Ok(Message::Close(Some(frame))))) => {
                close_code = Some(u16::from(frame.code));
                break;
            }
            Ok(Some(Ok(_))) => continue,
            _ => break,
        }
    }
    assert_eq!(close_code, Some(4003));
}

// ---------------------------------------------------------------------------
// Telemetry / protocol
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn auth_payload_and_telemetry_shape() {
    let server = Server::start().await;
    let mut ws = connect(&server).await;
    recv_type(&mut ws, Some("hello"), RECV_TIMEOUT).await;
    let result = authenticate(&mut ws, PIN).await;
    assert_eq!(result["ok"], true);
    assert_eq!(result["version"], env!("CARGO_PKG_VERSION"));
    for key in ["volume", "media", "power", "clipboard"] {
        assert!(result["features"][key].is_boolean(), "features.{key}");
    }

    let first = recv_type(&mut ws, Some("telemetry"), RECV_TIMEOUT).await;
    let cpu = &first["cpu"];
    let cpu_pct = cpu["percent"].as_f64().unwrap();
    assert!((0.0..=100.0).contains(&cpu_pct), "cpu percent {cpu_pct}");
    assert!(cpu["cores"].as_u64().unwrap() >= 1);

    let ram = &first["ram"];
    assert!(ram["total"].as_u64().unwrap() > 0);
    assert!(ram["used"].as_u64().unwrap() > 0);
    assert!((0.0..=100.0).contains(&ram["percent"].as_f64().unwrap()));

    assert!(first["disk"]["total"].as_u64().unwrap() > 0);
    assert!(first["net"]["up_kbps"].as_f64().unwrap() >= 0.0);
    assert!(first["net"]["down_kbps"].as_f64().unwrap() >= 0.0);
    assert!(first["uptime"].as_u64().unwrap() > 0);
    assert!(!first["hostname"].as_str().unwrap_or("").is_empty());

    // GPU: real reading or null with an explicit reason (never fabricated).
    if first["gpu"].is_null() {
        let reason = first["gpu_error"].as_str().unwrap_or("");
        assert!(!reason.is_empty(), "gpu=null requires gpu_error");
    } else {
        let name = first["gpu"]["name"].as_str().unwrap_or("");
        assert!(!name.is_empty(), "gpu.name required");
    }

    #[cfg(not(windows))]
    {
        assert!(first["volume"].is_null());
        let reason = first["volume_error"].as_str().unwrap();
        assert!(reason.contains("Windows"), "volume_error: {reason}");
    }

    // Second frame ~1s later with a newer timestamp but < 2.5s apart.
    let second = recv_type(&mut ws, Some("telemetry"), Duration::from_secs(4)).await;
    let ts1 = first["ts"].as_f64().unwrap();
    let ts2 = second["ts"].as_f64().unwrap();
    assert!(ts2 > ts1, "timestamps should advance: {ts1} → {ts2}");
    assert!(ts2 - ts1 < 2.5, "telemetry interval drifted: {}", ts2 - ts1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn two_clients_receive_the_same_broadcast_frame() {
    let server = Server::start().await;
    let mut ws_a = authenticated(&server).await;
    let mut ws_b = authenticated(&server).await;

    // Each client gets an immediate replay of the latest snapshot on auth plus
    // the live broadcast. Collect a few frames from each and require a shared
    // timestamp: the snapshot is collected and serialized once, then broadcast.
    let mut ts_a: Vec<f64> = Vec::new();
    let mut ts_b: Vec<f64> = Vec::new();
    for _ in 0..6 {
        let msg = recv_type(&mut ws_a, Some("telemetry"), Duration::from_secs(4)).await;
        ts_a.push(msg["ts"].as_f64().unwrap());
        let msg = recv_type(&mut ws_b, Some("telemetry"), Duration::from_secs(4)).await;
        ts_b.push(msg["ts"].as_f64().unwrap());
        let shared = ts_a
            .iter()
            .any(|a| ts_b.iter().any(|b| (a - b).abs() < 1e-6));
        if shared {
            return;
        }
    }
    panic!("clients never observed a shared broadcast frame:\n  a={ts_a:?}\n  b={ts_b:?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn collector_parks_and_wakes_for_a_new_client() {
    let server = Server::start().await;

    // First client connects, receives telemetry, then disconnects.
    let mut first = authenticated(&server).await;
    let t1 = recv_type(&mut first, Some("telemetry"), RECV_TIMEOUT).await;
    assert_eq!(t1["type"], "telemetry");
    drop(first);

    // Give the collector time to notice zero clients and park.
    tokio::time::sleep(Duration::from_millis(1500)).await;

    // A new client must wake the parked collector and get fresh telemetry.
    let mut second = authenticated(&server).await;
    let t2 = recv_type(&mut second, Some("telemetry"), Duration::from_secs(5)).await;
    assert_eq!(t2["type"], "telemetry");
    assert!(t2["ts"].as_f64().unwrap() > t1["ts"].as_f64().unwrap());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn ping_pong() {
    let server = Server::start().await;
    let mut ws = authenticated(&server).await;
    send_json(&mut ws, &json!({ "type": "ping", "t": 1234.5 })).await;
    let pong = recv_type(&mut ws, Some("pong"), RECV_TIMEOUT).await;
    assert_eq!(pong["t"], 1234.5);
    assert!(pong["server_ts"].as_f64().unwrap() > 0.0);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn bad_messages_get_clean_errors() {
    let server = Server::start().await;
    let mut ws = authenticated(&server).await;

    ws.send(Message::Text("{not json".into())).await.unwrap();
    let bad = recv_type(&mut ws, Some("result"), RECV_TIMEOUT).await;
    assert_eq!(bad["ok"], false);
    assert_eq!(bad["code"], "bad_json");

    let unknown = command(&mut ws, "nope.command", json!({})).await;
    assert_eq!(unknown["ok"], false);
    assert_eq!(unknown["code"], "unknown_command");

    send_json(&mut ws, &json!({ "type": "wat" })).await;
    let mut weird = None;
    for _ in 0..8 {
        let msg = recv_json(&mut ws, RECV_TIMEOUT).await;
        if msg.get("type") == Some(&json!("result")) && msg.get("code") == Some(&json!("unknown_type")) {
            weird = Some(msg);
            break;
        }
    }
    assert!(weird.is_some(), "expected unknown_type result");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn command_validation() {
    let server = Server::start().await;
    let mut ws = authenticated(&server).await;

    let r = command(&mut ws, "volume.set", json!({ "value": 150 })).await;
    assert_eq!(r["code"], "invalid_value");
    let r = command(&mut ws, "volume.set", json!({ "value": "loud" })).await;
    assert_eq!(r["code"], "invalid_value");
    let r = command(&mut ws, "volume.step", json!({ "delta": true })).await;
    assert_eq!(r["code"], "invalid_value");
    let r = command(&mut ws, "clipboard.set", json!({})).await;
    assert_eq!(r["code"], "invalid_value");
    let r = command(&mut ws, "clipboard.set", json!({ "text": "" })).await;
    assert_eq!(r["code"], "invalid_value");

    for cmd in ["power.sleep", "power.restart", "power.shutdown"] {
        let r = command(&mut ws, cmd, json!({})).await;
        assert_eq!(r["ok"], false, "{cmd}");
        assert_eq!(r["code"], "confirmation_required", "{cmd}");
        let r = command(&mut ws, cmd, json!({ "confirm": "yes" })).await;
        assert_eq!(r["code"], "confirmation_required", "{cmd} non-bool confirm");
    }

    // lock / cancel never ask for a confirmation flag first
    for cmd in ["power.lock", "power.cancel"] {
        let r = command(&mut ws, cmd, json!({})).await;
        assert_ne!(r["code"], "confirmation_required", "{cmd}");
    }
}

#[cfg(not(windows))]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn windows_only_commands_are_unsupported_here() {
    let server = Server::start().await;
    let mut ws = authenticated(&server).await;

    let cases = [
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
        ("power.shutdown", json!({ "confirm": true })),
        ("power.cancel", json!({})),
        ("clipboard.set", json!({ "text": "안녕하세요" })),
    ];
    for (cmd, args) in cases {
        let r = command(&mut ws, cmd, args).await;
        assert_eq!(r["ok"], false, "{cmd}: {r}");
        assert_eq!(r["code"], "unsupported", "{cmd}: {r}");
        let error = r["error"].as_str().unwrap_or("");
        assert!(error.contains("Windows"), "{cmd} error should mention Windows: {error}");
    }
}

#[cfg(windows)]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn windows_volume_and_cancel_commands() {
    let server = Server::start().await;
    let mut ws = authenticated(&server).await;

    let before = command(&mut ws, "volume.get", json!({})).await;
    assert_eq!(before["ok"], true, "{before}");
    let level = before["data"]["level"].as_i64().unwrap();
    assert!((0..=100).contains(&level));
    assert!(before["data"]["muted"].is_boolean());

    // Setting the volume to its current value must succeed and return state.
    let set = command(&mut ws, "volume.set", json!({ "value": level })).await;
    assert_eq!(set["ok"], true, "{set}");
    assert!(set["data"]["level"].as_i64().is_some());

    let cancel = command(&mut ws, "power.cancel", json!({})).await;
    if cancel["ok"] == false {
        assert_eq!(cancel["code"], "not_scheduled", "{cancel}");
    }
}

// ---------------------------------------------------------------------------
// CLI helpers: --wol / --help / bad args
// ---------------------------------------------------------------------------
#[test]
fn wol_cli_sends_magic_packet() {
    let receiver = UdpSocket::bind("127.0.0.1:0").expect("udp bind");
    receiver
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();
    let port = receiver.local_addr().unwrap().port();

    let exe = env!("CARGO_BIN_EXE_pc-iot-remote");
    let output = Command::new(exe)
        .args([
            "--wol",
            "aa-bb-cc-dd-ee-ff",
            "--broadcast",
            "127.0.0.1",
            "--wol-port",
            &port.to_string(),
        ])
        .output()
        .expect("run --wol");
    assert!(output.status.success(), "stderr: {}", String::from_utf8_lossy(&output.stderr));
    let stdout = String::from_utf8_lossy(&output.stdout);
    assert!(stdout.contains("AA:BB:CC:DD:EE:FF"), "stdout: {stdout}");

    let mut buf = [0u8; 256];
    let (n, _src) = receiver.recv_from(&mut buf).expect("receive magic packet");
    assert_eq!(n, 102);
    assert_eq!(&buf[..6], &[0xFF; 6]);
    let mac = [0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF];
    for i in 0..16 {
        assert_eq!(&buf[6 + i * 6..6 + (i + 1) * 6], &mac);
    }
}

#[test]
fn cli_help_version_and_bad_args() {
    let exe = env!("CARGO_BIN_EXE_pc-iot-remote");

    let help = Command::new(exe).arg("--help").output().unwrap();
    assert!(help.status.success());
    let text = String::from_utf8_lossy(&help.stdout);
    assert!(text.contains("--wol"));
    assert!(text.contains("--pin"));

    let version = Command::new(exe).arg("--version").output().unwrap();
    assert!(version.status.success());
    assert!(String::from_utf8_lossy(&version.stdout).contains(env!("CARGO_PKG_VERSION")));

    let bad = Command::new(exe).arg("--bogus").output().unwrap();
    assert_eq!(bad.status.code(), Some(2));

    let bad_wol = Command::new(exe).args(["--wol", "not-a-mac"]).output().unwrap();
    assert_eq!(bad_wol.status.code(), Some(1));
}

// ---------------------------------------------------------------------------
// v2: scheduled power, shell/fs/proc, screen/input unsupported on Linux,
// pairing QR banner, idle CPU
// ---------------------------------------------------------------------------

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn v2_auth_features_telemetry_schedule_and_version() {
    let server = Server::start().await;
    let mut ws = connect(&server).await;
    recv_type(&mut ws, Some("hello"), RECV_TIMEOUT).await;
    let auth = authenticate(&mut ws, PIN).await;
    assert_eq!(auth["ok"], true);
    for key in [
        "volume", "media", "power", "clipboard", "screen", "input", "shell", "fs", "proc", "launch",
        "update_check", "update_apply", "schedule",
    ] {
        assert!(auth["features"][key].is_boolean(), "features.{key}");
    }
    assert_eq!(auth["version"], env!("CARGO_PKG_VERSION"));
    assert!(auth["update_repo"].as_str().unwrap().contains('/'));

    // On first auth the server pushes the (empty) scheduled action list.
    let sched = recv_type(&mut ws, Some("scheduled_action"), RECV_TIMEOUT).await;
    assert_eq!(sched["actions"].as_array().unwrap().len(), 0);

    let tele = recv_type(&mut ws, Some("telemetry"), RECV_TIMEOUT).await;
    assert!(tele["scheduled"].is_array(), "telemetry.scheduled: {tele}");
    assert_eq!(tele["scheduled_count"], 0);

    let v = command(&mut ws, "app.version", json!({})).await;
    assert_eq!(v["ok"], true, "{v}");
    assert_eq!(v["data"]["version"], env!("CARGO_PKG_VERSION"));
    assert_eq!(v["data"]["name"], "PC IoT Remote");
    assert!(v["data"]["update_repo"].as_str().unwrap().contains('/'));

    let status = command(&mut ws, "power.status", json!({})).await;
    assert_eq!(status["ok"], true);
    assert_eq!(status["data"]["actions"].as_array().unwrap().len(), 0);

    // delay validation is platform independent (rejected before dispatch)
    let bad = command(&mut ws, "power.restart", json!({ "confirm": true, "delay_sec": 99_999_999 })).await;
    assert_eq!(bad["ok"], false);
    assert_eq!(bad["code"], "invalid_value", "{bad}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn v2_agent_commands_over_websocket() {
    let server = Server::start().await;
    let mut ws = authenticated(&server).await;

    // app.version
    let ver = command(&mut ws, "app.version", json!({})).await;
    assert_eq!(ver["ok"], true);

    // proc.list
    let procs = command(&mut ws, "proc.list", json!({ "limit": 10 })).await;
    assert_eq!(procs["ok"], true, "{procs}");
    assert!(procs["data"]["count"].as_u64().unwrap() >= 1);

    // fs.write → fs.read → fs.edit → fs.list → fs.delete roundtrip over WS
    let dir = std::env::temp_dir().join(format!("pc-remote-e2e-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let file = dir.join("hello.txt");
    let w = command(
        &mut ws,
        "fs.write",
        json!({ "path": file, "content": "안녕\nworld\n", "create_dirs": true }),
    )
    .await;
    assert_eq!(w["ok"], true, "{w}");
    let r = command(&mut ws, "fs.read", json!({ "path": file })).await;
    assert_eq!(r["ok"], true, "{r}");
    assert_eq!(r["data"]["content"], "안녕\nworld");
    assert_eq!(r["data"]["total_lines"], 2);
    let e = command(&mut ws, "fs.edit", json!({ "path": file, "old_text": "world", "new_text": "세계" })).await;
    assert_eq!(e["ok"], true, "{e}");
    assert_eq!(e["data"]["replacements"], 1);
    let l = command(&mut ws, "fs.list", json!({ "path": dir })).await;
    assert_eq!(l["ok"], true, "{l}");
    assert_eq!(l["data"]["count"], 1);
    assert_eq!(l["data"]["entries"][0]["name"], "hello.txt");
    let d = command(&mut ws, "fs.delete", json!({ "path": dir, "recursive": true })).await;
    assert_eq!(d["ok"], true, "{d}");

    // settings.set / settings.get
    let s = command(&mut ws, "settings.set", json!({ "key": "update_repo", "value": "Koharu81/pc-iot-remote" })).await;
    assert_eq!(s["ok"], true, "{s}");
    let g = command(&mut ws, "settings.get", json!({})).await;
    assert_eq!(g["data"]["update_repo"], "Koharu81/pc-iot-remote");

    #[cfg(not(windows))]
    {
        // sh shell.exec works on Linux
        let sh = command(&mut ws, "shell.exec", json!({ "command": "printf hi; echo err >&2; exit 2", "shell": "sh" })).await;
        assert_eq!(sh["ok"], true, "{sh}");
        assert_eq!(sh["data"]["stdout"], "hi");
        assert_eq!(sh["data"]["stderr"], "err\n");
        assert_eq!(sh["data"]["exit_code"], 2);

        // screen.input commands are cleanly unsupported here
        let ss = command(&mut ws, "screen.start", json!({ "fps": 5, "quality": 50, "scale": 0.5 })).await;
        assert_eq!(ss["ok"], false, "{ss}");
        assert_eq!(ss["code"], "unsupported");
        assert!(ss["error"].as_str().unwrap().contains("Windows"));
        let st = command(&mut ws, "screen.stop", json!({})).await;
        assert_eq!(st["ok"], true, "screen.stop is always ok: {st}");
        let cap = command(&mut ws, "screen.capture", json!({})).await;
        assert_eq!(cap["code"], "unsupported");
        for (cmd, args) in [
            ("mouse.move", json!({ "x": 0.5, "y": 0.5 })),
            ("mouse.click", json!({ "button": "left" })),
            ("mouse.scroll", json!({ "dy": 1 })),
            ("key.type", json!({ "text": "한글" })),
            ("key.press", json!({ "combo": "Alt+Tab" })),
        ] {
            let r = command(&mut ws, cmd, args).await;
            assert_eq!(r["code"], "unsupported", "{cmd}: {r}");
        }
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn pairing_qr_uri_printed_in_terminal_qr() {
    let exe = env!("CARGO_BIN_EXE_pc-iot-remote");
    let mut cmd = Command::new(exe);
    cmd.args(["--host", "127.0.0.1", "--port", "0", "--pin", "482913", "--qr"]);
    isolate_config(&mut cmd, "qr");
    let banner = spawn_and_collect(cmd, "Android 앱(live.koharu.pcremote)");

    let esperado = format!("pcremote://pair?host=127.0.0.1&port=");
    assert!(banner.contains(&esperado), "pairing uri missing:\n{banner}");
    assert!(banner.contains("&pin=482913&ver="), "pin/ver missing:\n{banner}");
    assert!(banner.contains(&format!("ver={}", env!("CARGO_PKG_VERSION"))), "version missing:\n{banner}");
    assert!(banner.contains("?pair=pcremote%3A%2F%2Fpair%3Fhost%3D127.0.0.1"), "pwa pair url missing:\n{banner}");
    // ANSI QR blocks are present
    assert!(banner.contains("\x1b[40m"), "ANSI QR dark blocks missing");
    assert!(banner.contains("http://127.0.0.1:"), "plain url missing");
    assert!(banner.contains("페어링 PIN: 482913"), "plain PIN missing");
}

#[cfg(target_os = "linux")]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn idle_cpu_stays_near_zero_without_clients() {
    fn cpu_ticks(pid: u32) -> u64 {
        let stat = std::fs::read_to_string(format!("/proc/{pid}/stat")).expect("proc stat");
        // fields after the closing ')' of comm: state index 0, utime = 11, stime = 12
        let rest = &stat[stat.rfind(')').unwrap() + 2..];
        let fields: Vec<&str> = rest.split_whitespace().collect();
        let utime: u64 = fields[11].parse().unwrap();
        let stime: u64 = fields[12].parse().unwrap();
        utime + stime
    }

    let server = Server::start().await;
    let pid = server.child.id();
    // let startup settle
    tokio::time::sleep(Duration::from_millis(800)).await;
    let t0 = cpu_ticks(pid);
    // idle for 2.5 s with zero clients connected
    tokio::time::sleep(Duration::from_millis(2500)).await;
    let t1 = cpu_ticks(pid);
    let hz = unsafe { libc::sysconf(libc::_SC_CLK_TCK) }.max(1) as f64;
    let cpu_seconds = (t1 - t0) as f64 / hz;
    assert!(
        cpu_seconds < 0.15,
        "idle server used {cpu_seconds:.3}s CPU over 2.5s wall ({t0}→{t1} ticks) — collector/screen loops should be parked"
    );
}

/// Connect with an extra HTTP header (used to simulate a cloudflared tunnel proxy:
/// the socket peer is 127.0.0.1 plus `CF-Connecting-IP`).
async fn connect_with_header(server: &Server, name: &'static str, value: &str) -> Ws {
    let req = tokio_tungstenite::tungstenite::http::Request::builder()
        .uri(server.ws_url())
        .header("Host", format!("127.0.0.1:{}", server.port))
        .header("Connection", "Upgrade")
        .header("Upgrade", "websocket")
        .header("Sec-WebSocket-Version", "13")
        .header("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
        .header(name, value)
        .body(())
        .unwrap();
    tokio_tungstenite::connect_async(req)
        .await
        .expect("ws connect")
        .0
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn tunnel_public_url_prints_external_url_and_qr() {
    let exe = env!("CARGO_BIN_EXE_pc-iot-remote");
    // isolate_config sets XDG_CONFIG_HOME/APPDATA so the test never persists public_url to the real config.
    let mut cmd = Command::new(exe);
    cmd.args([
        "--host", "127.0.0.1", "--port", "0", "--pin", "482913", "--qr",
        "--public-url", "https://remote.koharu.live/",
    ]);
    isolate_config(&mut cmd, "tunnel");
    let banner = spawn_and_collect(cmd, "5회 오답");

    assert!(
        banner.contains("외부 접속 주소 (LTE/5G · 인터넷): https://remote.koharu.live"),
        "external url missing:\n{banner}"
    );
    assert!(
        banner.contains("pcremote://pair?url=https%3A%2F%2Fremote.koharu.live&pin=482913&ver="),
        "external pairing uri missing:\n{banner}"
    );
    assert!(banner.contains("https://remote.koharu.live/?pin=482913"), "pwa external url missing:\n{banner}");
    assert!(banner.contains("\x1b[40m"), "external ANSI QR missing:\n{banner}");
    // Explicit --public-url is not the built-in default.
    assert!(!banner.contains("기본 고정 도메인"), "explicit url must not be marked default:\n{banner}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn v6_default_fixed_domain_banner_without_flags() {
    let exe = env!("CARGO_BIN_EXE_pc-iot-remote");
    let mut cmd = Command::new(exe);
    cmd.args(["--host", "127.0.0.1", "--port", "0", "--pin", "482913", "--qr"]);
    isolate_config(&mut cmd, "default-domain");
    let banner = spawn_and_collect(cmd, "5회 오답");

    assert!(
        banner.contains("외부 접속 주소 (LTE/5G · 인터넷): https://remote.koharu.live"),
        "default fixed domain missing:\n{banner}"
    );
    assert!(banner.contains("기본 고정 도메인"), "default marker missing:\n{banner}");
    let expected_uri = format!(
        "pcremote://pair?url=https%3A%2F%2Fremote.koharu.live&pin=482913&ver={}",
        env!("CARGO_PKG_VERSION")
    );
    assert!(banner.contains(&expected_uri), "v6 external pairing uri missing ({expected_uri}):\n{banner}");
    assert!(banner.contains("https://remote.koharu.live/?pin=482913"), "pwa external url missing:\n{banner}");
    assert!(banner.contains("\x1b[40m"), "external ANSI QR missing:\n{banner}");
    // LAN pairing still works alongside the fixed domain.
    assert!(banner.contains("pcremote://pair?host=127.0.0.1&port="), "LAN pairing uri missing:\n{banner}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn v6_public_url_empty_clears_fixed_domain_and_persists() {
    let exe = env!("CARGO_BIN_EXE_pc-iot-remote");
    let cfg_dir = std::env::temp_dir().join(format!("pc-remote-e2e-cleared-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&cfg_dir);
    std::fs::create_dir_all(&cfg_dir).unwrap();

    let mut cmd = Command::new(exe);
    cmd.args(["--host", "127.0.0.1", "--port", "0", "--pin", "482913", "--qr", "--public-url", ""]);
    cmd.env("XDG_CONFIG_HOME", &cfg_dir)
        .env("APPDATA", &cfg_dir)
        .env("PC_REMOTE_NO_UPDATE_CHECK", "1");
    let banner = spawn_and_collect(cmd, "Android 앱(live.koharu.pcremote)");
    assert!(
        !banner.contains("외부 접속 주소"),
        "--public-url \"\" must turn the fixed domain off:\n{banner}"
    );
    assert!(!banner.contains("pcremote://pair?url="), "external pairing uri must be gone:\n{banner}");
    // Persisted as "public_url": "" so the next plain launch stays LAN-only.
    let saved = std::fs::read_to_string(cfg_dir.join("pc-iot-remote").join("config.json"))
        .expect("config.json should be written");
    assert!(saved.contains("\"public_url\":\"\""), "saved config: {saved}");

    let mut cmd = Command::new(exe);
    cmd.args(["--host", "127.0.0.1", "--port", "0", "--pin", "482913", "--qr"]);
    cmd.env("XDG_CONFIG_HOME", &cfg_dir)
        .env("APPDATA", &cfg_dir)
        .env("PC_REMOTE_NO_UPDATE_CHECK", "1");
    let banner2 = spawn_and_collect(cmd, "Android 앱(live.koharu.pcremote)");
    assert!(
        !banner2.contains("외부 접속 주소"),
        "a plain relaunch must keep the cleared setting:\n{banner2}"
    );
    let _ = std::fs::remove_dir_all(&cfg_dir);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn tunnel_proxy_lockout_is_per_client_ip() {
    let server = Server::start().await;
    let wrong = if PIN == "000000" { "111111" } else { "000000" };

    // Five wrong PINs from 203.0.113.7, each on a fresh tunnel connection (peer = 127.0.0.1).
    for _ in 0..5 {
        let mut ws = connect_with_header(&server, "CF-Connecting-IP", "203.0.113.7").await;
        recv_type(&mut ws, Some("hello"), RECV_TIMEOUT).await;
        let r = authenticate(&mut ws, wrong).await;
        assert_eq!(r["ok"], false, "{r}");
    }

    // The attacker IP is now locked out — even the correct PIN is refused immediately.
    let mut locked = connect_with_header(&server, "CF-Connecting-IP", "203.0.113.7").await;
    recv_type(&mut locked, Some("hello"), RECV_TIMEOUT).await;
    let r = authenticate(&mut locked, PIN).await;
    assert_eq!(r["ok"], false, "{r}");
    assert_eq!(r["code"], "locked_out", "{r}");
    assert!(r["retry_after_sec"].as_u64().unwrap_or(0) > 0, "{r}");

    // Another tunnel client (different CF-Connecting-IP, same loopback peer) can still sign in.
    let mut other = connect_with_header(&server, "CF-Connecting-IP", "198.51.100.9").await;
    recv_type(&mut other, Some("hello"), RECV_TIMEOUT).await;
    let ok = authenticate(&mut other, PIN).await;
    assert_eq!(ok["ok"], true, "{ok}");
}
