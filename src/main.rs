//! PC IoT Remote v3 — local WebSocket IoT remote control server.
//!
//! One static native binary serves both the embedded PWA (HTTP) and the
//! realtime JSON WebSocket (`/ws`) on a single port:
//!
//! * 1-second telemetry: CPU / RAM / disk / network / uptime, GPU via
//!   `nvidia-smi` (null + reason when unavailable), Windows volume state,
//!   scheduled power countdown
//! * commands: volume, media keys, power (lock / sleep / restart / shutdown /
//!   cancel, with `delay_sec` scheduling), clipboard, remote screen
//!   (GDI capture → binary JPEG frames), mouse / keyboard injection,
//!   shell / filesystem / process / app-launch, GitHub-release auto-update
//! * a pairing PIN (or `pcremote://pair?...` QR code) is required before any
//!   telemetry or command is sent
//! * telemetry is collected once and fanned out through a broadcast channel;
//!   telemetry and screen capture both park at zero clients (idle CPU ≈ 0 %)

mod args;
mod assets;
mod control;
mod fsops;
mod gpu;
mod input;
mod netinfo;
mod platform;
mod procs;
mod qr;
mod schedule;
mod screen;
mod sha256;
mod shell;
mod state;
mod telemetry;
mod tunnel;
mod update;
mod wol;
mod ws;

use std::io::IsTerminal;
use std::net::SocketAddr;
use std::process::ExitCode;
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use tokio::net::TcpListener;

use crate::args::Args;
use crate::state::AppState;

pub const APP_NAME: &str = "PC IoT Remote";
pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const AUTH_TIMEOUT: Duration = Duration::from_secs(15);
pub const MAX_AUTH_ATTEMPTS: usize = 5;
pub const TELEMETRY_INTERVAL: Duration = Duration::from_secs(1);
pub const GPU_REFRESH_INTERVAL: Duration = Duration::from_secs(2);
pub const MAX_CLIPBOARD_CHARS: usize = 100_000;
pub const WS_CLOSE_TOO_MANY_ATTEMPTS: u16 = 4003;
pub const WS_CLOSE_AUTH_TIMEOUT: u16 = 4008;

pub fn now_epoch() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0)
}

fn main() -> ExitCode {
    let args = match Args::parse_from(std::env::args().skip(1)) {
        Ok(a) => a,
        Err(msg) => {
            eprintln!("오류: {msg}");
            return ExitCode::from(2);
        }
    };
    if args.help {
        print!("{}", args::help_text());
        return ExitCode::SUCCESS;
    }
    if args.version {
        println!("{APP_NAME} {VERSION}");
        return ExitCode::SUCCESS;
    }

    if let Some(mac) = args.wol.clone() {
        return run_wol(&mac, &args.broadcast, args.wol_port);
    }

    // Update source: --update-repo > PC_REMOTE_UPDATE_REPO > config file > default.
    let env_repo = std::env::var("PC_REMOTE_UPDATE_REPO").ok().filter(|s| update::valid_repo(s));
    let cli_repo = args.update_repo.clone().filter(|s| update::valid_repo(s));
    if args.update_repo.is_some() && cli_repo.is_none() {
        eprintln!("오류: --update-repo 값이 owner/repo 형식이 아닙니다.");
        return ExitCode::from(2);
    }
    let repo = cli_repo
        .or(env_repo)
        .or_else(|| update::load_update_repo(&update::config_path()))
        .unwrap_or_else(|| update::DEFAULT_UPDATE_REPO.to_string());

    if args.check_update {
        return ExitCode::from(update::run_check_update_cli(&repo).clamp(0, 255) as u8);
    }
    if args.update {
        return ExitCode::from(update::run_update_cli(&repo).clamp(0, 255) as u8);
    }

    // Remove a leftover `<exe>.old` from a previous self-update.
    update::cleanup_old_exe();

    let env_pin = std::env::var("REMOTE_PIN").ok();
    let pin = match args::resolve_pin(args.pin.as_deref(), env_pin.as_deref()) {
        Ok(p) => p,
        Err(msg) => {
            eprintln!("오류: {msg}");
            return ExitCode::from(2);
        }
    };

    let runtime = match tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(err) => {
            eprintln!("런타임 생성 실패: {err}");
            return ExitCode::FAILURE;
        }
    };
    runtime.block_on(run_server(args, pin, repo))
}

fn run_wol(mac: &str, broadcast: &str, port: u16) -> ExitCode {
    match wol::send_magic_packet(mac, broadcast, port) {
        Ok(()) => {
            let normalized = wol::normalize_mac(mac).unwrap_or_else(|_| mac.to_string());
            println!("매직패킷 전송: {normalized} → {broadcast}:{port}");
            ExitCode::SUCCESS
        }
        Err(msg) => {
            eprintln!("실패: {msg}");
            ExitCode::FAILURE
        }
    }
}

async fn run_server(args: Args, pin: String, repo: String) -> ExitCode {
    // External access settings: CLI flag > env > config.json > built-in fixed domain (v6).
    let cfg_path = update::config_path();
    let cfg = update::load_config(&cfg_path);
    let env_tunnel = args::env_truthy(std::env::var("PC_REMOTE_TUNNEL").ok().as_deref());
    let env_public = std::env::var("PC_REMOTE_PUBLIC_URL").ok();
    let ext = match update::resolve_external_settings(
        args.public_url.as_deref(),
        env_public.as_deref(),
        args.tunnel,
        env_tunnel,
        &cfg,
    ) {
        Ok(ext) => ext,
        Err(msg) => {
            eprintln!("오류: {msg}");
            return ExitCode::from(2);
        }
    };
    let tunnel_enabled = ext.tunnel_enabled;
    let public_url = ext.public_url.clone();
    // Remember CLI-provided tunnel/public URL so the next plain launch keeps them.
    if args.tunnel || args.public_url.is_some() {
        let cli_public = args.public_url.as_deref().map(str::trim);
        let saved_public = match cli_public {
            Some("") => None,
            Some(_) => public_url.clone(),
            None => cfg.public_url.clone(),
        };
        let saved_cleared = match cli_public {
            Some("") => true,
            Some(_) => false,
            None => cfg.public_url_cleared,
        };
        let merged = update::ConfigFile {
            update_repo: Some(repo.clone()),
            tunnel: tunnel_enabled,
            public_url: saved_public,
            public_url_cleared: saved_cleared,
        };
        if let Err(err) = update::save_config(&cfg_path, &merged) {
            eprintln!("설정 저장 실패: {}", err.message);
        }
    }

    let listener = match bind_with_retry(args.host.as_str(), args.port).await {
        Ok(listener) => listener,
        Err(err) => {
            eprintln!(
                "{}:{} 에서 서버를 열지 못했습니다 ({err}). 다른 프로그램이 포트를 쓰고 있다면 --port 8766 처럼 다른 포트를 지정하세요.",
                args.host, args.port
            );
            return ExitCode::FAILURE;
        }
    };
    let bound_port = listener.local_addr().map(|a| a.port()).unwrap_or(args.port);

    #[cfg(windows)]
    enable_windows_vt();

    let state = Arc::new(AppState::new(pin.clone()));
    state.set_tunnel_enabled(tunnel_enabled);
    state.set_public_url(public_url.clone());
    state.set_public_url_cleared(ext.public_url_cleared);
    // CLI flag persists to the settings file; env override stays in memory unless saved via settings.set.
    if let Some(cli_repo) = args.update_repo.clone() {
        if let Err(err) = state.set_update_repo(&cli_repo) {
            eprintln!("--update-repo 저장 실패: {}", err.message);
        }
    } else {
        *state.update_repo.lock().unwrap_or_else(|p| p.into_inner()) = repo.clone();
    }

    tokio::spawn(telemetry::collector_loop(state.clone()));
    tokio::spawn(screen::screen_loop(state.clone()));

    let show_qr = !args.no_qr && (args.qr || std::io::stdout().is_terminal());
    print_banner(&args.host, bound_port, &pin, show_qr, &state);

    // External (LTE/5G) access: named/fixed URL immediately, or Quick Tunnel once cloudflared reports a URL.
    let mut tunnel_proc: Option<tunnel::TunnelProcess> = None;
    if let Some(url) = public_url.clone() {
        print_external_banner(&url, &pin, show_qr, ext.public_url_is_default);
    } else if tunnel_enabled {
        println!();
        println!("  외부 접속(Cloudflare Quick Tunnel) 시작 중… 잠시 후 외부 주소와 QR이 표시됩니다.");
        if !args.tunnel && !env_tunnel && cfg.tunnel {
            println!(
                "  (config.json 의 \"tunnel\": true 로 켜짐 — 고정 도메인을 쓰려면 \"tunnel\": false 로 저장하거나 --public-url {} 로 실행하세요)",
                tunnel::DEFAULT_PUBLIC_URL
            );
        }
        let tunnel_host = match args.host.as_str() {
            "" | "0.0.0.0" | "::" => "127.0.0.1".to_string(),
            "::1" => "[::1]".to_string(),
            h if h.contains(':') && !h.starts_with('[') => format!("[{h}]"),
            h => h.to_string(),
        };
        let local_url = format!("http://{tunnel_host}:{bound_port}");
        tunnel_proc = start_quick_tunnel(state.clone(), &local_url, pin.clone(), show_qr);
    }

    // v6: always check GitHub Releases on launch (background; never blocks or crashes the server).
    let no_update_check = args.no_update_check
        || args::env_truthy(std::env::var("PC_REMOTE_NO_UPDATE_CHECK").ok().as_deref());
    let no_auto_update = args.no_auto_update
        || args::env_truthy(std::env::var("PC_REMOTE_NO_AUTO_UPDATE").ok().as_deref());
    if no_update_check {
        println!("  자동 업데이트 확인: 꺼짐 (--no-update-check)");
    } else {
        spawn_startup_update_check(state.clone(), no_auto_update);
    }

    let app = assets::router(state.clone());
    let shutdown_state = state.clone();
    let server = axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(shutdown_signal(shutdown_state));
    let result = server.await;
    if let Some(proc) = tunnel_proc.as_ref() {
        if let Some(url) = proc.url() {
            println!("외부 터널 종료: {url}");
        }
        proc.stop();
    }
    if let Err(err) = result {
        eprintln!("서버 오류: {err}");
        return ExitCode::FAILURE;
    }
    println!("서버를 종료했습니다.");
    ExitCode::SUCCESS
}

/// Bind the listening socket. A self-update restart spawns the new exe before this process exits,
/// so retry briefly while the port is still held by the previous instance.
async fn bind_with_retry(host: &str, port: u16) -> std::io::Result<TcpListener> {
    const ATTEMPTS: u32 = 20;
    let mut attempt = 1;
    loop {
        match TcpListener::bind((host, port)).await {
            Ok(listener) => return Ok(listener),
            Err(err) if err.kind() == std::io::ErrorKind::AddrInUse && attempt < ATTEMPTS => {
                attempt += 1;
                tokio::time::sleep(Duration::from_millis(250)).await;
            }
            Err(err) => return Err(err),
        }
    }
}

/// Launch-time GitHub Releases check in the background (v6).
///
/// Newer release → banner + (default) download, SHA-256 verify, replace & restart;
/// `--no-auto-update` → banner only. Any network error logs one line and the server keeps running.
fn spawn_startup_update_check(state: Arc<AppState>, no_auto_update: bool) {
    tokio::spawn(async move {
        let repo = state.update_repo();
        let checked = tokio::task::spawn_blocking(move || update::startup_check(&repo, false, no_auto_update)).await;
        let (action, check) = match checked {
            Ok(Ok(Some(found))) => found,
            Ok(Ok(None)) => return, // already up to date
            Ok(Err(err)) => {
                println!();
                println!("  [업데이트] 실행 시 확인 실패 — {} (서버는 계속 실행합니다)", err.message);
                return;
            }
            Err(join) => {
                println!();
                println!("  [업데이트] 확인 작업 오류: {join} (서버는 계속 실행합니다)");
                return;
            }
        };
        let line = "=".repeat(56);
        println!();
        println!("{line}");
        println!("  새 버전 v{} 발견!  (현재 v{})", check.latest, check.current);
        if !check.html_url.is_empty() {
            println!("  릴리스: {}", check.html_url);
        }
        match action {
            update::StartupUpdateAction::Skip => {}
            update::StartupUpdateAction::NotifyOnly => {
                println!("  --no-auto-update: 알림만 하고 자동 업데이트는 하지 않습니다.");
                println!("  적용하려면: pc-iot-remote.exe --update");
                println!("{line}");
            }
            update::StartupUpdateAction::AutoApply => {
                println!("  자동으로 내려받아 SHA-256 검증 후 새 버전으로 재시작합니다…");
                println!("{line}");
                let repo = state.update_repo();
                let applied = tokio::task::spawn_blocking(move || update::apply_update(&repo)).await;
                match applied {
                    Ok(Ok(value)) if value.get("updated").and_then(serde_json::Value::as_bool) == Some(true) => {
                        println!("  새 버전 v{} 설치 완료 — 서버를 종료하고 새 버전으로 전환합니다.", check.latest);
                        let st = state.clone();
                        tokio::spawn(async move {
                            tokio::time::sleep(Duration::from_millis(400)).await;
                            st.shutdown.notify_waiters();
                        });
                    }
                    Ok(Ok(value)) => {
                        println!("  자동 업데이트 결과: {value} — 현재 v{}로 계속 실행합니다.", check.current);
                    }
                    Ok(Err(err)) => {
                        println!(
                            "  자동 업데이트 실패 [{}]: {} — 현재 v{}로 계속 실행합니다.",
                            err.code, err.message, check.current
                        );
                    }
                    Err(join) => {
                        println!("  자동 업데이트 작업 오류: {join} — 현재 v{}로 계속 실행합니다.", check.current);
                    }
                }
            }
        }
    });
}

/// Spawn `cloudflared` for a Quick Tunnel; returns None (LAN server keeps running) when missing/failed.
fn start_quick_tunnel(
    state: Arc<AppState>,
    local_url: &str,
    pin: String,
    show_qr: bool,
) -> Option<tunnel::TunnelProcess> {
    let Some(bin) = tunnel::locate_cloudflared() else {
        println!("  {}", tunnel::INSTALL_HINT);
        println!("  LAN 주소·QR은 그대로 사용할 수 있습니다. 외부 접속 없이 계속 실행합니다.");
        return None;
    };
    let st = state.clone();
    match tunnel::TunnelProcess::spawn(&bin, local_url, move |url| {
        st.set_tunnel_url(Some(url.clone()));
        print_external_banner(&url, &pin, show_qr, false);
    }) {
        Ok(proc) => Some(proc),
        Err(err) => {
            eprintln!("  외부 터널 시작 실패: {err}");
            println!("  LAN 서버는 계속 실행합니다.");
            None
        }
    }
}

/// Print the external (LTE/5G) URL, pairing URI and its QR code.
fn print_external_banner(url: &str, pin: &str, show_qr: bool, is_default: bool) {
    let base = url.trim_end_matches('/');
    let uri = tunnel::external_pairing_uri(base, pin, VERSION);
    let line = "=".repeat(56);
    println!();
    println!("{line}");
    println!("  외부 접속 주소 (LTE/5G · 인터넷): {base}");
    if is_default {
        println!("  기본 고정 도메인 — 다른 주소는 --public-url <URL>, 해제는 --public-url \"\"");
    }
    println!("  외부 페어링 URI: {uri}");
    println!("  브라우저 PWA: {base}/?pin={pin}");
    if show_qr {
        println!("  외부 QR — Android 앱 [QR 촬영] 또는 [사진에서 QR 읽기]로 스캔:");
        match qr::render_qr_ansi(&uri) {
            Some(art) => {
                print!("{art}");
                println!();
            }
            None => println!("  (외부 QR을 만들지 못했습니다)\n"),
        }
    }
    println!("  보안: 이 주소는 PC를 인터넷에 노출합니다. 6자리 PIN을 유지하고, 5회 오답 시 해당 IP가 5분 잠깁니다.");
    println!("{line}");
}

/// `pcremote://pair?host=<LAN_IP>&port=<PORT>&pin=<PIN>&ver=<VERSION>`
pub fn pairing_uri(host: &str, port: u16, pin: &str) -> String {
    format!("pcremote://pair?host={host}&port={port}&pin={pin}&ver={VERSION}")
}

fn print_banner(host: &str, port: u16, pin: &str, show_qr: bool, state: &AppState) {
    println!("Listening on http://{host}:{port}/");

    let local_url = format!("http://127.0.0.1:{port}/");
    let ips = netinfo::lan_ipv4_addresses();
    let mut urls: Vec<String> = Vec::new();
    if host.is_empty() || host == "0.0.0.0" || host == "::" {
        for ip in &ips {
            urls.push(format!("http://{ip}:{port}/"));
        }
        urls.push(local_url);
    } else {
        urls.push(format!("http://{host}:{port}/"));
        if host != "127.0.0.1" && host != "localhost" && host != "::1" {
            for ip in &ips {
                urls.push(format!("http://{ip}:{port}/"));
            }
        }
    }

    // Host the phone should dial from the QR code.
    let pair_host = if host.is_empty() || host == "0.0.0.0" || host == "::" {
        ips.first().cloned().unwrap_or_else(|| "127.0.0.1".to_string())
    } else {
        host.to_string()
    };
    let uri = pairing_uri(&pair_host, port, pin);
    let pwa_pair_url = format!("http://{pair_host}:{port}/?pair={}", url_encode(&uri));

    let line = "=".repeat(56);
    println!("{line}");
    println!("  {APP_NAME} {VERSION}");
    println!("  PC: {}  ({})", state.hostname, state.os_label);
    println!("{line}");
    println!("  폰에서 아래 주소를 여세요 (PC와 같은 Wi-Fi/LAN):");
    for url in &urls {
        println!("    {url}");
    }
    println!();
    println!("  페어링 PIN: {pin}");
    println!("  자동 업데이트 저장소: {}", state.update_repo());
    println!();
    if show_qr {
        println!("  QR — Android 앱의 [QR 촬영]으로 스캔하면 주소·PIN이 자동 입력됩니다:");
        println!("  {uri}");
        match qr::render_qr_ansi(&uri) {
            Some(art) => {
                print!("{art}");
                println!();
            }
            None => println!("  (QR을 만들지 못했습니다)\n"),
        }
        println!("  (브라우저 PWA 로그인용: {pwa_pair_url})");
    }
    if state.tunnel_enabled() || state.public_url().is_some() {
        println!("  외부(LTE/5G) 접속 설정이 켜져 있습니다 — 아래에 표시되는 외부 접속 주소·외부 QR을 사용하세요.");
    }
    println!("  Android 앱(live.koharu.pcremote)에서도 같은 주소·PIN 또는 위 QR로 연결할 수 있습니다.");
    println!("  종료: Ctrl+C");
    println!("{line}");
}

/// Percent-encode the characters that matter inside a query value.
fn url_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 2);
    for b in input.bytes() {
        let c = b as char;
        if c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.' | '~') {
            out.push(c);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

async fn shutdown_signal(state: Arc<AppState>) {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let terminate = async {
        match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            Ok(mut sig) => {
                sig.recv().await;
            }
            Err(_) => std::future::pending::<()>().await,
        }
    };
    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    let update_restart = async {
        state.shutdown.notified().await;
    };

    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
        _ = update_restart => {},
    }
}

#[cfg(windows)]
fn enable_windows_vt() {
    use windows::Win32::System::Console::{
        GetConsoleMode, GetStdHandle, SetConsoleMode, CONSOLE_MODE, ENABLE_VIRTUAL_TERMINAL_PROCESSING,
        STD_OUTPUT_HANDLE,
    };
    unsafe {
        let Ok(handle) = GetStdHandle(STD_OUTPUT_HANDLE) else {
            return;
        };
        let mut mode = CONSOLE_MODE(0);
        if GetConsoleMode(handle, &mut mode).is_ok() {
            let _ = SetConsoleMode(handle, mode | ENABLE_VIRTUAL_TERMINAL_PROCESSING);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pairing_uri_has_expected_format() {
        let uri = pairing_uri("192.168.0.12", 8765, "482913");
        assert_eq!(
            uri,
            format!("pcremote://pair?host=192.168.0.12&port=8765&pin=482913&ver={VERSION}")
        );
        let encoded = url_encode(&uri);
        assert!(!encoded.contains('?'));
        assert!(!encoded.contains('&'));
        assert!(encoded.starts_with("pcremote%3A%2F%2Fpair%3Fhost%3D192.168.0.12"));
    }
}
