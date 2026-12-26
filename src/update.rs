//! Auto-update: GitHub Releases API check + Windows self-replace.
//!
//! Update source: `https://api.github.com/repos/<owner>/<repo>/releases/latest`
//! with assets named `pc-iot-remote.exe`, `pc-iot-remote.apk`, optional
//! `SHA256SUMS.txt`.
//!
//! HTTPS goes through the OS `curl` (Windows 10 1803+ ships `curl.exe`, with a
//! PowerShell fallback). Plain `http://` is handled with a tiny std TcpStream
//! client so the download / checksum logic is unit-testable against a local
//! mock server on any OS.

use std::cmp::Ordering;
use std::fs;
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::Duration;

use serde_json::{json, Value};

use crate::control::CmdError;
use crate::sha256::sha256_hex;
use crate::{APP_NAME, VERSION};

pub const DEFAULT_UPDATE_REPO: &str = "Koharu81/pc-iot-remote";
pub const EXE_ASSET: &str = "pc-iot-remote.exe";
pub const SUMS_ASSET: &str = "SHA256SUMS.txt";
const API_BASE: &str = "https://api.github.com";
const MAX_JSON_BYTES: usize = 4 * 1024 * 1024;
const MAX_DOWNLOAD_BYTES: u64 = 256 * 1024 * 1024;

pub type Fetcher<'a> = &'a dyn Fn(&str) -> Result<Vec<u8>, String>;
pub type Downloader<'a> = &'a dyn Fn(&str, &Path) -> Result<(), String>;

// ---------------------------------------------------------------------------
// repo / settings
// ---------------------------------------------------------------------------

pub fn valid_repo(repo: &str) -> bool {
    let Some((owner, name)) = repo.trim().split_once('/') else {
        return false;
    };
    let ok_seg = |s: &str| {
        !s.is_empty()
            && s.len() <= 100
            && s.chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.'))
    };
    ok_seg(owner) && ok_seg(name) && !name.contains('/')
}

pub fn config_dir() -> PathBuf {
    #[cfg(windows)]
    {
        if let Ok(appdata) = std::env::var("APPDATA") {
            if !appdata.is_empty() {
                return PathBuf::from(appdata).join("pc-iot-remote");
            }
        }
    }
    if let Ok(xdg) = std::env::var("XDG_CONFIG_HOME") {
        if !xdg.is_empty() {
            return PathBuf::from(xdg).join("pc-iot-remote");
        }
    }
    if let Ok(home) = std::env::var("HOME") {
        if !home.is_empty() {
            return PathBuf::from(home).join(".config").join("pc-iot-remote");
        }
    }
    std::env::temp_dir().join("pc-iot-remote")
}

pub fn config_path() -> PathBuf {
    config_dir().join("config.json")
}

/// Persisted settings stored in `config.json` (`%APPDATA%\pc-iot-remote\config.json`).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct ConfigFile {
    pub update_repo: Option<String>,
    /// Start a Cloudflare Quick Tunnel on boot (`--tunnel` / `PC_REMOTE_TUNNEL=1`).
    pub tunnel: bool,
    /// External URL for a Cloudflare Named Tunnel / Tailscale / reverse proxy.
    /// `None` means "use the built-in fixed domain" unless `public_url_cleared` is set.
    pub public_url: Option<String>,
    /// The built-in fixed domain (`https://remote.koharu.live`) was explicitly turned off
    /// with `--public-url ""` / `settings.set public_url ""`. Persisted as `"public_url": ""`.
    pub public_url_cleared: bool,
}

/// Load every known setting; missing/invalid fields fall back to defaults.
pub fn load_config(path: &Path) -> ConfigFile {
    let mut cfg = ConfigFile::default();
    let Ok(text) = fs::read_to_string(path) else {
        return cfg;
    };
    let Ok(value) = serde_json::from_str::<Value>(&text) else {
        return cfg;
    };
    cfg.update_repo = value
        .get("update_repo")
        .and_then(Value::as_str)
        .map(|s| s.trim().to_string())
        .filter(|s| valid_repo(s));
    cfg.tunnel = value.get("tunnel").and_then(Value::as_bool).unwrap_or(false);
    cfg.public_url = value
        .get("public_url")
        .and_then(Value::as_str)
        .map(|s| s.trim().trim_end_matches('/').to_string())
        .filter(|s| !s.is_empty());
    // `"public_url": ""` or `null` = the user explicitly disabled the built-in fixed domain.
    cfg.public_url_cleared = match value.get("public_url") {
        Some(Value::Null) => true,
        Some(Value::String(s)) => s.trim().is_empty(),
        _ => false,
    };
    cfg
}

/// Write the whole config atomically-ish (create dir, then write JSON).
pub fn save_config(path: &Path, cfg: &ConfigFile) -> Result<(), CmdError> {
    if let Some(repo) = &cfg.update_repo {
        if !valid_repo(repo) {
            return Err(CmdError::invalid(
                "update_repo 는 owner/repo 형식이어야 합니다 (예: Koharu81/pc-iot-remote).",
            ));
        }
    }
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| CmdError::new("io_error", format!("설정 폴더 생성 실패: {e}")))?;
    }
    let mut body = serde_json::Map::new();
    if let Some(repo) = &cfg.update_repo {
        body.insert("update_repo".to_string(), json!(repo.trim()));
    }
    body.insert("tunnel".to_string(), json!(cfg.tunnel));
    match cfg.public_url.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        Some(url) => {
            body.insert("public_url".to_string(), json!(url));
        }
        None if cfg.public_url_cleared => {
            body.insert("public_url".to_string(), json!(""));
        }
        None => {}
    }
    fs::write(path, Value::Object(body).to_string())
        .map_err(|e| CmdError::new("io_error", format!("설정 저장 실패: {e}")))
}

pub fn load_update_repo(path: &Path) -> Option<String> {
    load_config(path).update_repo
}

pub fn save_update_repo(path: &Path, repo: &str) -> Result<(), CmdError> {
    if !valid_repo(repo) {
        return Err(CmdError::invalid(
            "update_repo 는 owner/repo 형식이어야 합니다 (예: Koharu81/pc-iot-remote).",
        ));
    }
    let mut cfg = load_config(path);
    cfg.update_repo = Some(repo.trim().to_string());
    save_config(path, &cfg)
}

// ---------------------------------------------------------------------------
// version compare + release JSON
// ---------------------------------------------------------------------------

fn version_parts(v: &str) -> Vec<u64> {
    let core = v
        .trim()
        .trim_start_matches(['v', 'V'])
        .split(['-', '+'])
        .next()
        .unwrap_or("");
    core.split('.')
        .map(|part| {
            let digits: String = part.chars().take_while(|c| c.is_ascii_digit()).collect();
            digits.parse::<u64>().unwrap_or(0)
        })
        .collect()
}

/// Compare two semver-like versions (`v2.0.0` vs `2.1.0`).
pub fn compare_versions(a: &str, b: &str) -> Ordering {
    let pa = version_parts(a);
    let pb = version_parts(b);
    let len = pa.len().max(pb.len());
    for i in 0..len {
        let x = pa.get(i).copied().unwrap_or(0);
        let y = pb.get(i).copied().unwrap_or(0);
        match x.cmp(&y) {
            Ordering::Equal => continue,
            other => return other,
        }
    }
    Ordering::Equal
}

// ---------------------------------------------------------------------------
// external access resolution (v6: built-in fixed domain + Quick Tunnel override)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq)]
pub struct ExternalSettings {
    pub tunnel_enabled: bool,
    /// External address the server advertises (`None` = LAN only or Quick Tunnel provides it).
    pub public_url: Option<String>,
    /// `public_url` is the built-in fixed domain, not a user-supplied address.
    pub public_url_is_default: bool,
    /// The user explicitly turned the external address off (`--public-url ""`, config, `settings.set`).
    pub public_url_cleared: bool,
}

/// Resolve external access settings for a server start.
///
/// Precedence: CLI `--public-url` (`""` clears) > `PC_REMOTE_PUBLIC_URL` > `config.json`
/// (`public_url` / `"public_url": ""`) > built-in fixed domain `https://remote.koharu.live`.
/// When a Quick Tunnel is enabled (`--tunnel`, `PC_REMOTE_TUNNEL=1`, config `tunnel`) and no
/// explicit URL was given, the tunnel provides the external URL instead of the fixed domain.
pub fn resolve_external_settings(
    cli_public_url: Option<&str>,
    env_public_url: Option<&str>,
    cli_tunnel: bool,
    env_tunnel: bool,
    cfg: &ConfigFile,
) -> Result<ExternalSettings, String> {
    let tunnel_enabled = cli_tunnel || env_tunnel || cfg.tunnel;
    enum Candidate<'a> {
        Url(&'a str),
        Cleared,
        Default,
    }
    let env_url = env_public_url.map(str::trim).filter(|s| !s.is_empty());
    let cfg_url = cfg.public_url.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let candidate = match cli_public_url.map(str::trim) {
        Some("") => Candidate::Cleared,
        Some(url) => Candidate::Url(url),
        None => match env_url {
            Some(url) => Candidate::Url(url),
            None => match cfg_url {
                Some(url) => Candidate::Url(url),
                None if cfg.public_url_cleared => Candidate::Cleared,
                None => Candidate::Default,
            },
        },
    };
    Ok(match candidate {
        Candidate::Url(raw) => ExternalSettings {
            tunnel_enabled,
            public_url: Some(crate::tunnel::normalize_public_url(raw)?),
            public_url_is_default: false,
            public_url_cleared: false,
        },
        Candidate::Cleared => ExternalSettings {
            tunnel_enabled,
            public_url: None,
            public_url_is_default: false,
            public_url_cleared: true,
        },
        Candidate::Default => {
            if tunnel_enabled {
                ExternalSettings {
                    tunnel_enabled,
                    public_url: None,
                    public_url_is_default: false,
                    public_url_cleared: false,
                }
            } else {
                ExternalSettings {
                    tunnel_enabled,
                    public_url: Some(crate::tunnel::DEFAULT_PUBLIC_URL.to_string()),
                    public_url_is_default: true,
                    public_url_cleared: false,
                }
            }
        }
    })
}

// ---------------------------------------------------------------------------
// startup update check decision (v6: always check GitHub Releases on launch)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StartupUpdateAction {
    /// Check disabled, or the current version already is the latest.
    Skip,
    /// A newer release exists but `--no-auto-update`: print a banner only.
    NotifyOnly,
    /// A newer release exists: download, verify SHA-256 and apply (Windows replaces + restarts).
    AutoApply,
}

/// Pure decision table for the launch-time release check.
pub fn startup_update_action(
    no_update_check: bool,
    no_auto_update: bool,
    current: &str,
    latest: &str,
) -> StartupUpdateAction {
    if no_update_check {
        return StartupUpdateAction::Skip;
    }
    if compare_versions(latest, current) != Ordering::Greater {
        return StartupUpdateAction::Skip;
    }
    if no_auto_update {
        StartupUpdateAction::NotifyOnly
    } else {
        StartupUpdateAction::AutoApply
    }
}

/// Launch-time check against a custom current version + fetcher (unit-testable).
/// Returns `Ok(None)` when the check is disabled or no newer release exists.
pub fn startup_check_for(
    repo: &str,
    current: &str,
    no_update_check: bool,
    no_auto_update: bool,
    fetcher: Fetcher<'_>,
) -> Result<Option<(StartupUpdateAction, UpdateCheck)>, CmdError> {
    if no_update_check {
        return Ok(None);
    }
    let check = check_update_for(repo, current, EXE_ASSET, fetcher)?;
    match startup_update_action(false, no_auto_update, &check.current, &check.latest) {
        StartupUpdateAction::Skip => Ok(None),
        action => Ok(Some((action, check))),
    }
}

/// Launch-time check with the real network fetcher. Never panics; offline is an `Err`.
pub fn startup_check(
    repo: &str,
    no_update_check: bool,
    no_auto_update: bool,
) -> Result<Option<(StartupUpdateAction, UpdateCheck)>, CmdError> {
    startup_check_for(repo, VERSION, no_update_check, no_auto_update, &|url| {
        http_get(url, MAX_JSON_BYTES)
    })
}

#[derive(Debug, Clone, PartialEq)]
pub struct Asset {
    pub name: String,
    pub url: String,
    pub size: u64,
}

#[derive(Debug, Clone)]
pub struct Release {
    pub tag: String,
    #[allow(dead_code)]
    pub name: String,
    pub notes: String,
    pub html_url: String,
    pub assets: Vec<Asset>,
}

pub fn parse_release(bytes: &[u8]) -> Result<Release, String> {
    let value: Value =
        serde_json::from_slice(bytes).map_err(|e| format!("GitHub 응답을 해석하지 못했습니다: {e}"))?;
    if let Some(message) = value.get("message").and_then(Value::as_str) {
        if value.get("tag_name").is_none() {
            return Err(message.to_string());
        }
    }
    let tag = value
        .get("tag_name")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "릴리스 응답에 tag_name 이 없습니다.".to_string())?
        .to_string();
    let assets = value
        .get("assets")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(|a| {
                    let name = a.get("name")?.as_str()?.to_string();
                    let url = a.get("browser_download_url")?.as_str()?.to_string();
                    let size = a.get("size").and_then(Value::as_u64).unwrap_or(0);
                    Some(Asset { name, url, size })
                })
                .collect()
        })
        .unwrap_or_default();
    Ok(Release {
        tag,
        name: value.get("name").and_then(Value::as_str).unwrap_or("").to_string(),
        notes: value
            .get("body")
            .and_then(Value::as_str)
            .unwrap_or("")
            .chars()
            .take(4000)
            .collect(),
        html_url: value.get("html_url").and_then(Value::as_str).unwrap_or("").to_string(),
        assets,
    })
}

/// Find `sha` for `asset_name` in a `SHA256SUMS.txt` body
/// (`<64 hex>  <name>` or `<64 hex> *<name>`).
pub fn parse_sums(text: &str, asset_name: &str) -> Option<String> {
    for line in text.lines() {
        let mut parts = line.split_whitespace();
        let Some(hash) = parts.next() else { continue };
        let Some(name) = parts.next() else { continue };
        let name = name.trim_start_matches('*');
        if name == asset_name && hash.len() == 64 && hash.chars().all(|c| c.is_ascii_hexdigit()) {
            return Some(hash.to_ascii_lowercase());
        }
    }
    None
}

#[derive(Debug, Clone)]
pub struct UpdateCheck {
    pub current: String,
    pub latest: String,
    pub available: bool,
    pub tag: String,
    pub notes: String,
    pub html_url: String,
    pub asset_name: Option<String>,
    pub download_url: Option<String>,
    pub asset_size: Option<u64>,
    pub sha256: Option<String>,
}

impl UpdateCheck {
    pub fn to_json(&self) -> Value {
        json!({
            "current": self.current,
            "latest": self.latest,
            "available": self.available,
            "tag": self.tag,
            "notes": self.notes,
            "html_url": self.html_url,
            "asset_name": self.asset_name,
            "download_url": self.download_url,
            "asset_size": self.asset_size,
            "sha256": self.sha256,
        })
    }
}

pub fn releases_url(repo: &str) -> String {
    format!("{API_BASE}/repos/{}/releases/latest", repo.trim())
}

pub fn check_update_with(repo: &str, fetcher: Fetcher<'_>) -> Result<UpdateCheck, CmdError> {
    check_update_for(repo, VERSION, EXE_ASSET, fetcher)
}

pub fn check_update_for(
    repo: &str,
    current: &str,
    asset_name: &str,
    fetcher: Fetcher<'_>,
) -> Result<UpdateCheck, CmdError> {
    if !valid_repo(repo) {
        return Err(CmdError::invalid(
            "update_repo 가 올바르지 않습니다. owner/repo 형식으로 설정하세요.",
        ));
    }
    let url = releases_url(repo);
    let body = fetcher(&url).map_err(|e| {
        if e.trim() == "Not Found" {
            CmdError::new(
                "not_found",
                format!("GitHub 릴리스를 찾지 못했습니다 ({repo}) — 저장소가 비공개이거나 릴리스가 아직 없습니다."),
            )
        } else {
            CmdError::new(
                "network_error",
                format!("업데이트 정보를 가져오지 못했습니다 ({repo}): {e}"),
            )
        }
    })?;
    let release = parse_release(&body).map_err(|msg| {
        if msg.to_ascii_lowercase().contains("not found") {
            CmdError::new(
                "not_found",
                format!("GitHub 릴리스를 찾지 못했습니다 ({repo}): {msg}"),
            )
        } else {
            CmdError::new("bad_response", msg)
        }
    })?;

    let latest = release.tag.trim().trim_start_matches(['v', 'V']).to_string();
    let available = compare_versions(&latest, current) == Ordering::Greater;
    let asset = release
        .assets
        .iter()
        .find(|a| a.name == asset_name)
        .or_else(|| release.assets.iter().find(|a| a.name.ends_with(".exe") && asset_name.ends_with(".exe")));

    let mut sha256 = None;
    if available {
        if let Some(sums) = release.assets.iter().find(|a| a.name == SUMS_ASSET) {
            if let Ok(text) = fetcher(&sums.url) {
                sha256 = parse_sums(&String::from_utf8_lossy(&text), asset_name);
            }
        }
    }

    Ok(UpdateCheck {
        current: current.to_string(),
        latest,
        available,
        tag: release.tag,
        notes: release.notes,
        html_url: release.html_url,
        asset_name: asset.map(|a| a.name.clone()),
        download_url: asset.map(|a| a.url.clone()),
        asset_size: asset.map(|a| a.size),
        sha256,
    })
}

// ---------------------------------------------------------------------------
// HTTP (plain std for http://, OS curl/PowerShell for https://)
// ---------------------------------------------------------------------------

struct ParsedUrl {
    host: String,
    port: u16,
    path: String,
}

fn parse_http(url: &str) -> Result<ParsedUrl, String> {
    let rest = url
        .strip_prefix("http://")
        .ok_or_else(|| format!("http URL 이 아닙니다: {url}"))?;
    let (authority, path) = match rest.find('/') {
        Some(i) => (&rest[..i], rest[i..].to_string()),
        None => (rest, "/".to_string()),
    };
    let (host, port) = match authority.rsplit_once(':') {
        Some((h, p)) => (
            h.to_string(),
            p.parse::<u16>().map_err(|_| format!("포트가 올바르지 않습니다: {url}"))?,
        ),
        None => (authority.to_string(), 80u16),
    };
    if host.is_empty() {
        return Err(format!("호스트가 비어 있습니다: {url}"));
    }
    Ok(ParsedUrl { host, port, path })
}

fn http_get_plain(url: &str, max_bytes: usize, depth: usize) -> Result<Vec<u8>, String> {
    if depth > 5 {
        return Err("리다이렉트가 너무 많습니다.".to_string());
    }
    let parsed = parse_http(url)?;
    let addr = (parsed.host.as_str(), parsed.port)
        .to_socket_addrs()
        .map_err(|e| format!("주소 해석 실패: {e}"))?
        .next()
        .ok_or_else(|| "주소를 찾지 못했습니다.".to_string())?;
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(10))
        .map_err(|e| format!("연결 실패: {e}"))?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(10)));
    let request = format!(
        "GET {} HTTP/1.1\r\nHost: {}:{}\r\nUser-Agent: {}/{}\r\nAccept: */*\r\nConnection: close\r\n\r\n",
        parsed.path, parsed.host, parsed.port, APP_NAME, VERSION
    );
    stream
        .write_all(request.as_bytes())
        .map_err(|e| format!("요청 전송 실패: {e}"))?;
    let mut raw = Vec::new();
    let mut buf = [0u8; 8192];
    loop {
        let n = stream.read(&mut buf).map_err(|e| format!("응답 읽기 실패: {e}"))?;
        if n == 0 {
            break;
        }
        raw.extend_from_slice(&buf[..n]);
        if raw.len() > max_bytes + 1024 * 1024 {
            return Err("응답이 너무 큽니다.".to_string());
        }
    }
    let split = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .ok_or_else(|| "HTTP 응답 헤더가 없습니다.".to_string())?;
    let head = String::from_utf8_lossy(&raw[..split]).to_string();
    let mut body = raw[split + 4..].to_vec();
    let mut status = 0u16;
    let mut location: Option<String> = None;
    let mut chunked = false;
    for (i, line) in head.lines().enumerate() {
        if i == 0 {
            status = line.split_whitespace().nth(1).and_then(|s| s.parse().ok()).unwrap_or(0);
        } else if let Some((k, v)) = line.split_once(':') {
            let key = k.trim().to_ascii_lowercase();
            let val = v.trim();
            if key == "location" {
                location = Some(val.to_string());
            } else if key == "transfer-encoding" && val.to_ascii_lowercase().contains("chunked") {
                chunked = true;
            }
        }
    }
    if (300..400).contains(&status) {
        if let Some(loc) = location {
            let next = if loc.starts_with("http://") {
                loc
            } else {
                format!("http://{}:{}{}", parsed.host, parsed.port, loc)
            };
            return http_get_plain(&next, max_bytes, depth + 1);
        }
    }
    if status != 200 {
        let snippet: String = String::from_utf8_lossy(&body).chars().take(200).collect();
        return Err(format!("HTTP {status}: {snippet}"));
    }
    if chunked {
        body = decode_chunked(&body)?;
    }
    if body.len() > max_bytes {
        return Err("응답이 너무 큽니다.".to_string());
    }
    Ok(body)
}

fn decode_chunked(mut data: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    loop {
        let Some(pos) = data.windows(2).position(|w| w == b"\r\n") else {
            return Err("chunked 응답 형식 오류".to_string());
        };
        let size_line = String::from_utf8_lossy(&data[..pos]);
        let size_hex = size_line.split(';').next().unwrap_or("").trim();
        let size = usize::from_str_radix(size_hex, 16)
            .map_err(|_| "chunked 크기 해석 실패".to_string())?;
        data = &data[pos + 2..];
        if size == 0 {
            break;
        }
        if data.len() < size {
            return Err("chunked 데이터가 잘렸습니다.".to_string());
        }
        out.extend_from_slice(&data[..size]);
        data = &data[size..];
        if data.starts_with(b"\r\n") {
            data = &data[2..];
        }
    }
    Ok(out)
}

fn find_in_path(name: &str) -> Option<PathBuf> {
    let paths = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&paths) {
        let candidate = dir.join(name);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

fn run_capture(mut cmd: Command, timeout: Duration) -> Result<std::process::Output, String> {
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    let mut child = cmd.spawn().map_err(|e| format!("명령 실행 실패: {e}"))?;
    let started = std::time::Instant::now();
    loop {
        match child.try_wait() {
            Ok(Some(_)) => break,
            Ok(None) => {
                if started.elapsed() > timeout {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err("응답 시간 초과".to_string());
                }
                std::thread::sleep(Duration::from_millis(30));
            }
            Err(e) => return Err(format!("프로세스 확인 실패: {e}")),
        }
    }
    child.wait_with_output().map_err(|e| format!("출력 수집 실패: {e}"))
}

fn curl_binary() -> Option<PathBuf> {
    #[cfg(windows)]
    {
        let system = PathBuf::from(r"C:\Windows\System32\curl.exe");
        if system.is_file() {
            return Some(system);
        }
    }
    find_in_path(if cfg!(windows) { "curl.exe" } else { "curl" })
}

/// GET an https:// URL by invoking the OS `curl` (or PowerShell fallback on Windows).
fn https_via_tool(url: &str, max_bytes: usize) -> Result<Vec<u8>, String> {
    if url.contains('"') || url.contains('\'') || url.contains('\n') || url.contains('\r') {
        return Err("URL 에 허용되지 않는 문자가 있습니다.".to_string());
    }
    if let Some(curl) = curl_binary() {
        let mut cmd = Command::new(curl);
        cmd.args([
            "-sS",
            "-L",
            "--fail",
            "--max-time",
            "90",
            "-A",
            &format!("{APP_NAME}/{VERSION}"),
            "-H",
            "Accept: application/vnd.github+json",
            url,
        ]);
        crate::platform::hide_console(&mut cmd);
        let out = run_capture(cmd, Duration::from_secs(100))?;
        if !out.status.success() {
            let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
            // curl --fail prints "The requested URL returned error: 404" — map the common GitHub cases.
            if err.contains("error: 404") {
                return Err("Not Found".to_string());
            }
            if err.contains("error: 403") {
                return Err("HTTP 403 Forbidden (GitHub API 요청 한도 초과일 수 있습니다)".to_string());
            }
            return Err(if err.is_empty() {
                format!("curl 종료 코드 {:?}", out.status.code())
            } else {
                err
            });
        }
        if out.stdout.len() > max_bytes {
            return Err("응답이 너무 큽니다.".to_string());
        }
        return Ok(out.stdout);
    }
    #[cfg(windows)]
    {
        let script = format!(
            "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; (Invoke-WebRequest -UseBasicParsing -Uri '{}' -Headers @{{'User-Agent'='{}/{}';'Accept'='application/vnd.github+json'}}).Content",
            url, APP_NAME, VERSION
        );
        let mut cmd = Command::new("powershell.exe");
        cmd.args(["-NoLogo", "-NoProfile", "-NonInteractive", "-Command", &script]);
        crate::platform::hide_console(&mut cmd);
        let out = run_capture(cmd, Duration::from_secs(100))?;
        if !out.status.success() {
            return Err(String::from_utf8_lossy(&out.stderr).trim().to_string());
        }
        if out.stdout.len() > max_bytes {
            return Err("응답이 너무 큽니다.".to_string());
        }
        return Ok(out.stdout);
    }
    #[cfg(not(windows))]
    {
        Err("curl 을 찾지 못해 https 요청을 보낼 수 없습니다.".to_string())
    }
}

pub fn http_get(url: &str, max_bytes: usize) -> Result<Vec<u8>, String> {
    if url.starts_with("http://") {
        http_get_plain(url, max_bytes, 0)
    } else if url.starts_with("https://") {
        https_via_tool(url, max_bytes)
    } else {
        Err(format!("지원하지 않는 URL: {url}"))
    }
}

/// Download `url` to `dest` (streaming for http://, curl -o for https://).
pub fn download_to_file(url: &str, dest: &Path) -> Result<(), String> {
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("대상 폴더 생성 실패: {e}"))?;
    }
    if url.starts_with("http://") {
        let data = http_get_plain(url, MAX_DOWNLOAD_BYTES as usize, 0)?;
        fs::write(dest, data).map_err(|e| format!("파일 저장 실패: {e}"))?;
        return Ok(());
    }
    if !url.starts_with("https://") {
        return Err(format!("지원하지 않는 URL: {url}"));
    }
    if url.contains('"') || url.contains('\'') || url.contains('\n') || url.contains('\r') {
        return Err("URL 에 허용되지 않는 문자가 있습니다.".to_string());
    }
    if let Some(curl) = curl_binary() {
        let mut cmd = Command::new(curl);
        cmd.args([
            "-sS",
            "-L",
            "--fail",
            "--max-time",
            "300",
            "-A",
            &format!("{APP_NAME}/{VERSION}"),
            "-o",
            &dest.to_string_lossy(),
            url,
        ]);
        crate::platform::hide_console(&mut cmd);
        let out = run_capture(cmd, Duration::from_secs(310))?;
        if !out.status.success() {
            let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
            return Err(if err.is_empty() {
                format!("curl 종료 코드 {:?}", out.status.code())
            } else {
                err
            });
        }
        return Ok(());
    }
    #[cfg(windows)]
    {
        let script = format!(
            "$ProgressPreference='SilentlyContinue'; Invoke-WebRequest -UseBasicParsing -Uri '{}' -OutFile '{}' -Headers @{{'User-Agent'='{}/{}'}}",
            url,
            dest.to_string_lossy(),
            APP_NAME,
            VERSION
        );
        let mut cmd = Command::new("powershell.exe");
        cmd.args(["-NoLogo", "-NoProfile", "-NonInteractive", "-Command", &script]);
        crate::platform::hide_console(&mut cmd);
        let out = run_capture(cmd, Duration::from_secs(310))?;
        if !out.status.success() {
            return Err(String::from_utf8_lossy(&out.stderr).trim().to_string());
        }
        return Ok(());
    }
    #[cfg(not(windows))]
    {
        Err("curl 을 찾지 못해 https 다운로드를 할 수 없습니다.".to_string())
    }
}

// ---------------------------------------------------------------------------
// apply (check -> download -> sha256 verify -> replace + restart)
// ---------------------------------------------------------------------------

#[derive(Debug)]
pub struct VerifiedDownload {
    pub check: UpdateCheck,
    pub temp_path: PathBuf,
    pub sha256: String,
    pub verified: bool,
}

pub fn old_exe_path(current: &Path) -> PathBuf {
    let mut name = current.file_name().map(|n| n.to_os_string()).unwrap_or_default();
    name.push(".old");
    current.with_file_name(name)
}

pub fn temp_update_path(current: &Path) -> PathBuf {
    let mut name = current.file_name().map(|n| n.to_os_string()).unwrap_or_default();
    name.push(".update.tmp");
    current.with_file_name(name)
}

/// Delete the leftover `<exe>.old` from a previous self-update. Safe to call always.
pub fn cleanup_old_exe() {
    if let Ok(current) = std::env::current_exe() {
        let old = old_exe_path(&current);
        if old.exists() {
            let _ = fs::remove_file(&old);
        }
    }
}

fn sha256_file(path: &Path) -> Result<String, String> {
    let data = fs::read(path).map_err(|e| format!("다운로드 파일 읽기 실패: {e}"))?;
    Ok(sha256_hex(&data))
}

/// Returns `Ok(None)` when already up to date; otherwise downloads and verifies.
pub fn prepare_update_with(
    repo: &str,
    fetcher: Fetcher<'_>,
    downloader: Downloader<'_>,
) -> Result<Option<VerifiedDownload>, CmdError> {
    let check = check_update_with(repo, fetcher)?;
    if !check.available {
        return Ok(None);
    }
    let url = check.download_url.clone().ok_or_else(|| {
        CmdError::new(
            "no_asset",
            format!(
                "릴리스 {} 에 {EXE_ASSET} 자산이 없습니다.",
                check.tag
            ),
        )
    })?;
    let current = std::env::current_exe()
        .map_err(|e| CmdError::new("io_error", format!("현재 실행 경로를 찾지 못했습니다: {e}")))?;
    let temp = temp_update_path(&current);
    if temp.exists() {
        let _ = fs::remove_file(&temp);
    }
    downloader(&url, &temp).map_err(|e| {
        CmdError::new("download_failed", format!("업데이트 다운로드 실패: {e}"))
    })?;
    let actual = sha256_file(&temp).map_err(|e| CmdError::new("io_error", e))?;
    let verified = match &check.sha256 {
        Some(expected) => {
            if !expected.eq_ignore_ascii_case(&actual) {
                let _ = fs::remove_file(&temp);
                return Err(CmdError::new(
                    "checksum_mismatch",
                    format!(
                        "SHA-256 불일치 — 다운로드 파일을 삭제했습니다 (기대 {}, 실제 {}).",
                        expected, actual
                    ),
                ));
            }
            true
        }
        None => false,
    };
    Ok(Some(VerifiedDownload {
        check,
        temp_path: temp,
        sha256: actual,
        verified,
    }))
}

/// `update.apply` — check, download, verify, then (Windows only) swap the exe and restart.
pub fn apply_update(repo: &str) -> Result<Value, CmdError> {
    let Some(prepared) = prepare_update_with(
        repo,
        &|url| http_get(url, MAX_JSON_BYTES),
        &download_to_file,
    )?
    else {
        let check = check_update_with(repo, &|url| http_get(url, MAX_JSON_BYTES))?;
        return Ok(json!({
            "updated": false,
            "reason": "up_to_date",
            "current": check.current,
            "latest": check.latest,
        }));
    };
    #[cfg(windows)]
    {
        replace_and_restart(&prepared)
    }
    #[cfg(not(windows))]
    {
        let _ = fs::remove_file(&prepared.temp_path);
        Err(CmdError::unsupported(format!(
            "자동 업데이트 적용(실행 파일 교체·재시작)은 Windows에서만 지원됩니다. v{} 다운로드와 SHA-256 검증{}은 완료했습니다 (SHA-256 {}).",
            prepared.check.latest,
            if prepared.verified { " 일치" } else { "(체크섬 없음)" },
            prepared.sha256
        )))
    }
}

#[cfg(windows)]
fn replace_and_restart(prepared: &VerifiedDownload) -> Result<Value, CmdError> {
    let current = std::env::current_exe()
        .map_err(|e| CmdError::new("io_error", format!("현재 실행 경로를 찾지 못했습니다: {e}")))?;
    let old = old_exe_path(&current);
    if old.exists() {
        let _ = fs::remove_file(&old);
    }
    fs::rename(&current, &old).map_err(|e| {
        CmdError::new(
            "replace_failed",
            format!("실행 중인 파일의 이름을 바꾸지 못했습니다: {e}"),
        )
    })?;
    if let Err(e) = fs::rename(&prepared.temp_path, &current) {
        let _ = fs::rename(&old, &current);
        return Err(CmdError::new(
            "replace_failed",
            format!("새 실행 파일을 배치하지 못했습니다(원래 파일로 복구): {e}"),
        ));
    }
    let spawn = Command::new(&current)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn();
    if let Err(e) = spawn {
        // roll back so the old version remains usable
        let _ = fs::rename(&current, &prepared.temp_path);
        let _ = fs::rename(&old, &current);
        return Err(CmdError::new(
            "restart_failed",
            format!("새 버전 실행에 실패해 이전 버전으로 되돌렸습니다: {e}"),
        ));
    }
    Ok(json!({
        "updated": true,
        "current": prepared.check.current,
        "latest": prepared.check.latest,
        "sha256": prepared.sha256,
        "verified": prepared.verified,
        "restarted": true,
    }))
}

// ---------------------------------------------------------------------------
// CLI helpers
// ---------------------------------------------------------------------------

pub fn print_check_result(result: &Result<UpdateCheck, CmdError>) -> i32 {
    match result {
        Ok(c) => {
            println!("{APP_NAME} {current} (현재)", current = c.current);
            println!("최신 릴리스: {tag}", tag = c.tag);
            if c.available {
                println!("업데이트가 있습니다: v{current} → v{latest}", current = c.current, latest = c.latest);
                if let Some(name) = &c.asset_name {
                    println!("자산: {name} ({size})", size = c.asset_size.map(|s| format!("{s} bytes")).unwrap_or_else(|| "크기 미상".into()));
                }
                if let Some(sha) = &c.sha256 {
                    println!("SHA-256: {sha}");
                } else {
                    println!("SHA-256: (SHA256SUMS.txt 없음)");
                }
                if !c.notes.is_empty() {
                    println!("\n변경 사항:\n{}", c.notes);
                }
                1
            } else {
                println!("최신 버전입니다.");
                0
            }
        }
        Err(err) => {
            eprintln!("업데이트 확인 실패 [{}]: {}", err.code, err.message);
            2
        }
    }
}

pub fn run_check_update_cli(repo: &str) -> i32 {
    let result = check_update_with(repo, &|url| http_get(url, MAX_JSON_BYTES));
    if result.as_ref().map(|c| c.available).unwrap_or(false) {
        let code = print_check_result(&result);
        return code; // 1 = update available (same convention as many CLI tools)
    }
    print_check_result(&result)
}

pub fn run_update_cli(repo: &str) -> i32 {
    let check = check_update_with(repo, &|url| http_get(url, MAX_JSON_BYTES));
    match &check {
        Ok(c) if !c.available => {
            println!("이미 최신 버전입니다 (v{}).", c.current);
            0
        }
        Err(err) => {
            eprintln!("업데이트 확인 실패 [{}]: {}", err.code, err.message);
            2
        }
        Ok(c) => {
            println!("v{} → v{} 업데이트를 시작합니다…", c.current, c.latest);
            match apply_update(repo) {
                Ok(value) => {
                    println!("{}", value);
                    if value.get("updated").and_then(Value::as_bool) == Some(true) {
                        println!("새 버전을 실행했습니다. 이 창은 닫아도 됩니다.");
                    }
                    0
                }
                Err(err) => {
                    eprintln!("업데이트 실패 [{}]: {}", err.code, err.message);
                    1
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    #[test]
    fn compares_semver_tags() {
        assert_eq!(compare_versions("2.0.0", "2.0.0"), Ordering::Equal);
        assert_eq!(compare_versions("v2.0.0", "2.1.0"), Ordering::Less);
        assert_eq!(compare_versions("2.10.0", "2.9.9"), Ordering::Greater);
        assert_eq!(compare_versions("v2.0", "2.0.0"), Ordering::Equal);
        assert_eq!(compare_versions("3", "2.99.99"), Ordering::Greater);
    }

    #[test]
    fn config_file_roundtrip_preserves_tunnel_fields() {
        let dir = std::env::temp_dir().join(format!("pc-remote-cfg-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let path = dir.join("config.json");
        let cfg = ConfigFile {
            update_repo: Some("Koharu81/pc-iot-remote".to_string()),
            tunnel: true,
            public_url: Some("https://remote.koharu.live".to_string()),
            public_url_cleared: false,
        };
        save_config(&path, &cfg).unwrap();
        assert_eq!(load_config(&path), cfg);
        // Saving update_repo must not wipe tunnel/public_url.
        save_update_repo(&path, "someone/other").unwrap();
        let after = load_config(&path);
        assert_eq!(after.update_repo.as_deref(), Some("someone/other"));
        assert!(after.tunnel);
        assert_eq!(after.public_url.as_deref(), Some("https://remote.koharu.live"));
        // Explicitly clearing the fixed domain persists as `"public_url": ""`.
        let cleared = ConfigFile {
            update_repo: Some("Koharu81/pc-iot-remote".to_string()),
            tunnel: false,
            public_url: None,
            public_url_cleared: true,
        };
        save_config(&path, &cleared).unwrap();
        assert_eq!(load_config(&path), cleared);
        let raw: Value = serde_json::from_str(&std::fs::read_to_string(&path).unwrap()).unwrap();
        assert_eq!(raw["public_url"], json!(""));
        // Missing or corrupt config falls back to defaults.
        assert_eq!(load_config(&dir.join("missing.json")), ConfigFile::default());
        std::fs::write(&path, "{not json").unwrap();
        assert_eq!(load_config(&path), ConfigFile::default());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn resolves_fixed_domain_with_overrides_and_clear() {
        let empty = ConfigFile::default();
        // v6: no flags/config -> built-in fixed domain.
        let ext = resolve_external_settings(None, None, false, false, &empty).unwrap();
        assert_eq!(ext.public_url.as_deref(), Some("https://remote.koharu.live"));
        assert!(ext.public_url_is_default);
        assert!(!ext.tunnel_enabled);
        assert!(!ext.public_url_cleared);

        // CLI -> normalized override.
        let ext = resolve_external_settings(Some("https://example.com/"), None, false, false, &empty).unwrap();
        assert_eq!(ext.public_url.as_deref(), Some("https://example.com"));
        assert!(!ext.public_url_is_default);
        // CLI empty string clears the default domain.
        let ext = resolve_external_settings(Some(""), None, false, false, &empty).unwrap();
        assert_eq!(ext.public_url, None);
        assert!(ext.public_url_cleared);
        assert!(!ext.public_url_is_default);
        // CLI beats env/config.
        let cfg = ConfigFile {
            public_url: Some("https://cfg.example.com".to_string()),
            ..Default::default()
        };
        let ext = resolve_external_settings(Some(""), Some("https://env.example.com"), false, false, &cfg).unwrap();
        assert_eq!(ext.public_url, None);
        assert!(ext.public_url_cleared);

        // env -> override; config -> override; config cleared -> off.
        let ext = resolve_external_settings(None, Some("https://env.example.com"), false, false, &empty).unwrap();
        assert_eq!(ext.public_url.as_deref(), Some("https://env.example.com"));
        let ext = resolve_external_settings(None, None, false, false, &cfg).unwrap();
        assert_eq!(ext.public_url.as_deref(), Some("https://cfg.example.com"));
        let cfg_cleared = ConfigFile { public_url_cleared: true, ..Default::default() };
        let ext = resolve_external_settings(None, None, false, false, &cfg_cleared).unwrap();
        assert_eq!(ext.public_url, None);
        assert!(ext.public_url_cleared);

        // Quick Tunnel (--tunnel / env / config) overrides the default domain.
        for (cli_t, env_t, cfg_t) in [(true, false, false), (false, true, false), (false, false, true)] {
            let cfg_tunnel = ConfigFile { tunnel: cfg_t, ..Default::default() };
            let ext = resolve_external_settings(None, None, cli_t, env_t, &cfg_tunnel).unwrap();
            assert!(ext.tunnel_enabled);
            assert_eq!(ext.public_url, None, "tunnel should own the URL");
            assert!(!ext.public_url_is_default);
        }
        // Invalid override is rejected.
        assert!(resolve_external_settings(Some("ftp://bad"), None, false, false, &empty).is_err());
    }

    #[test]
    fn startup_update_decision_table() {
        use StartupUpdateAction::*;
        // newer version triggers auto-apply by default
        assert_eq!(startup_update_action(false, false, "6.0.0", "6.0.1"), AutoApply);
        assert_eq!(startup_update_action(false, false, "6.0.0", "7.0.0"), AutoApply);
        // equal / older skip
        assert_eq!(startup_update_action(false, false, "6.0.0", "6.0.0"), Skip);
        assert_eq!(startup_update_action(false, false, "6.0.0", "3.2.0"), Skip);
        assert_eq!(startup_update_action(false, false, "6.0.0", "5.9.9"), Skip);
        // --no-update-check skips even when a newer release exists
        assert_eq!(startup_update_action(true, false, "6.0.0", "9.9.9"), Skip);
        // --no-auto-update notifies only
        assert_eq!(startup_update_action(false, true, "6.0.0", "9.9.9"), NotifyOnly);
        assert_eq!(startup_update_action(false, true, "6.0.0", "6.0.0"), Skip);
        assert_eq!(startup_update_action(true, true, "6.0.0", "9.9.9"), Skip);
    }

    #[test]
    fn startup_check_reads_release_and_decides() {
        let fetcher_newer = |url: &str| -> Result<Vec<u8>, String> {
            if url.ends_with("/releases/latest") {
                Ok(release_json("v9.9.9"))
            } else {
                Ok(format!("{}  pc-iot-remote.exe\n", "a".repeat(64)).into_bytes())
            }
        };
        let (action, check) = startup_check_for("Koharu81/pc-iot-remote", "6.0.0", false, false, &fetcher_newer)
            .unwrap()
            .expect("newer release should trigger");
        assert_eq!(action, StartupUpdateAction::AutoApply);
        assert_eq!(check.latest, "9.9.9");
        assert!(check.available);

        let (action, _) = startup_check_for("Koharu81/pc-iot-remote", "6.0.0", false, true, &fetcher_newer)
            .unwrap()
            .expect("notify only");
        assert_eq!(action, StartupUpdateAction::NotifyOnly);

        // --no-update-check never touches the network.
        let no_fetch = |_: &str| -> Result<Vec<u8>, String> { Err("network must not be called".into()) };
        assert!(startup_check_for("Koharu81/pc-iot-remote", "6.0.0", true, false, &no_fetch).unwrap().is_none());

        // same / older release -> nothing to announce.
        let fetcher_same = |_: &str| -> Result<Vec<u8>, String> { Ok(release_json("v6.0.0")) };
        assert!(startup_check_for("Koharu81/pc-iot-remote", "6.0.0", false, false, &fetcher_same).unwrap().is_none());
        let fetcher_old = |_: &str| -> Result<Vec<u8>, String> { Ok(release_json("v3.2.0")) };
        assert!(startup_check_for("Koharu81/pc-iot-remote", "6.0.0", false, false, &fetcher_old).unwrap().is_none());

        // offline -> Err (caller logs one line and keeps serving).
        let offline = |_: &str| -> Result<Vec<u8>, String> { Err("Could not resolve host".into()) };
        assert!(startup_check_for("Koharu81/pc-iot-remote", "6.0.0", false, false, &offline).is_err());
    }

    #[test]
    fn validates_repo_names() {
        assert!(valid_repo("Koharu81/pc-iot-remote"));
        assert!(valid_repo("a/b"));
        assert!(!valid_repo("no-slash"));
        assert!(!valid_repo("owner/"));
        assert!(!valid_repo("/repo"));
        assert!(!valid_repo("ow ner/repo"));
        assert!(!valid_repo("owner/re/po"));
    }

    fn release_json(tag: &str) -> Vec<u8> {
        json!({
            "tag_name": tag,
            "name": format!("PC IoT Remote {tag}"),
            "body": "## 변경 사항\n- 원격 화면\n- 자동 업데이트",
            "html_url": "https://github.com/Koharu81/pc-iot-remote/releases/tag/x",
            "assets": [
                {"name": "pc-iot-remote.exe", "browser_download_url": "http://127.0.0.1:1/exe", "size": 2_000_000},
                {"name": "SHA256SUMS.txt", "browser_download_url": "http://127.0.0.1:1/sums", "size": 80}
            ]
        })
        .to_string()
        .into_bytes()
    }

    #[test]
    fn parses_release_and_assets() {
        let rel = parse_release(&release_json("v2.1.0")).unwrap();
        assert_eq!(rel.tag, "v2.1.0");
        assert_eq!(rel.assets.len(), 2);
        assert_eq!(rel.assets[0].name, "pc-iot-remote.exe");
        assert!(rel.notes.contains("원격 화면"));
        let err = parse_release(br#"{"message":"Not Found"}"#).unwrap_err();
        assert_eq!(err, "Not Found");
    }

    #[test]
    fn parses_checksum_lines() {
        let sums = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  pc-iot-remote.exe\nbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb *pc-iot-remote.apk\n";
        assert_eq!(
            parse_sums(sums, "pc-iot-remote.exe").as_deref(),
            Some("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        );
        assert_eq!(
            parse_sums(sums, "pc-iot-remote.apk").as_deref(),
            Some("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        );
        assert!(parse_sums(sums, "other.bin").is_none());
    }

    #[test]
    fn check_reports_available_and_sha() {
        let sum = sha256_hex(b"new-exe");
        let sums_body = format!("{sum}  pc-iot-remote.exe\n");
        let fetcher = |url: &str| -> Result<Vec<u8>, String> {
            if url.ends_with("/releases/latest") {
                Ok(release_json("v9.9.9"))
            } else if url.ends_with("/sums") {
                Ok(sums_body.clone().into_bytes())
            } else {
                Err("unexpected".into())
            }
        };
        let check = check_update_with("Koharu81/pc-iot-remote", &fetcher).unwrap();
        assert!(check.available);
        assert_eq!(check.latest, "9.9.9");
        assert_eq!(check.download_url.as_deref(), Some("http://127.0.0.1:1/exe"));
        assert_eq!(check.sha256.as_deref(), Some(sum.as_str()));

        let same = |_: &str| Ok(release_json("v1.0.0"));
        let check = check_update_with("Koharu81/pc-iot-remote", &same).unwrap();
        assert!(!check.available);
        assert!(check.sha256.is_none());
    }

    #[test]
    fn check_maps_not_found_release() {
        let fetcher = |_: &str| Ok(br#"{"message":"Not Found"}"#.to_vec());
        let err = check_update_with("Koharu81/nope", &fetcher).unwrap_err();
        assert_eq!(err.code, "not_found");
        assert!(err.message.contains("Koharu81/nope"));
    }

    #[test]
    fn prepare_downloads_and_verifies_sha() {
        let payload = b"brand-new-exe-bytes".to_vec();
        let sum = sha256_hex(&payload);
        let sums_body = format!("{sum}  pc-iot-remote.exe\n");
        let fetcher = |url: &str| -> Result<Vec<u8>, String> {
            if url.ends_with("/releases/latest") {
                Ok(release_json("v9.9.9"))
            } else {
                Ok(sums_body.clone().into_bytes())
            }
        };
        let downloader = |_url: &str, dest: &Path| -> Result<(), String> {
            fs::write(dest, &payload).map_err(|e| e.to_string())
        };
        let prepared = prepare_update_with("Koharu81/pc-iot-remote", &fetcher, &downloader)
            .unwrap()
            .expect("update available");
        assert!(prepared.verified);
        assert_eq!(prepared.sha256, sum);
        assert!(prepared.temp_path.exists());
        let _ = fs::remove_file(&prepared.temp_path);
    }

    #[test]
    fn prepare_rejects_checksum_mismatch_and_deletes_file() {
        let fetcher = |url: &str| -> Result<Vec<u8>, String> {
            if url.ends_with("/releases/latest") {
                Ok(release_json("v9.9.9"))
            } else {
                Ok(format!("{}  pc-iot-remote.exe\n", "0".repeat(64)).into_bytes())
            }
        };
        let downloader = |_url: &str, dest: &Path| fs::write(dest, b"tampered").map_err(|e| e.to_string());
        let err = prepare_update_with("Koharu81/pc-iot-remote", &fetcher, &downloader)
            .unwrap_err();
        assert_eq!(err.code, "checksum_mismatch");
        let tmp = temp_update_path(&std::env::current_exe().unwrap());
        assert!(!tmp.exists(), "mismatched download must be deleted");
    }

    #[test]
    fn prepare_without_sums_marks_unverified_and_up_to_date_is_none() {
        let release = br#"{"tag_name":"v9.9.9","assets":[{"name":"pc-iot-remote.exe","browser_download_url":"http://127.0.0.1:1/exe","size":10}]}"#;
        let fetcher = |_: &str| Ok(release.to_vec());
        let downloader = |_url: &str, dest: &Path| fs::write(dest, b"bytes").map_err(|e| e.to_string());
        let prepared = prepare_update_with("Koharu81/pc-iot-remote", &fetcher, &downloader)
            .unwrap()
            .unwrap();
        assert!(!prepared.verified);
        let _ = fs::remove_file(&prepared.temp_path);

        let old = br#"{"tag_name":"v0.1.0","assets":[]}"#;
        let fetcher = |_: &str| Ok(old.to_vec());
        let none = prepare_update_with("Koharu81/pc-iot-remote", &fetcher, &downloader).unwrap();
        assert!(none.is_none());
    }

    #[test]
    fn plain_http_get_serves_body_and_redirects() {
        use std::net::TcpListener;
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        std::thread::spawn(move || {
            for stream in listener.incoming().take(3) {
                let Ok(mut stream) = stream else { break };
                let mut buf = [0u8; 1024];
                let _ = stream.read(&mut buf);
                let req = String::from_utf8_lossy(&buf).to_string();
                let body = if req.starts_with("GET /redirect") {
                    format!("HTTP/1.1 302 Found\r\nLocation: /final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                } else {
                    let body = "hello-body";
                    format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}", body.len(), body)
                };
                let _ = stream.write_all(body.as_bytes());
            }
        });
        let first = http_get(&format!("http://127.0.0.1:{port}/redirect"), 1024).unwrap();
        assert_eq!(first, b"hello-body");
        let second = http_get(&format!("http://127.0.0.1:{port}/final"), 1024).unwrap();
        assert_eq!(second, b"hello-body");
    }

    #[test]
    fn end_to_end_check_against_local_http_mock() {
        use std::net::TcpListener;
        let payload = b"exe-bytes".to_vec();
        let sum = sha256_hex(&payload);
        let release = json!({
            "tag_name": "v3.0.0",
            "body": "release notes",
            "assets": [
                {"name": "pc-iot-remote.exe", "browser_download_url": "", "size": payload.len()},
                {"name": "SHA256SUMS.txt", "browser_download_url": "", "size": 100}
            ]
        });
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let mut release = release;
        release["assets"][0]["browser_download_url"] = json!(format!("http://127.0.0.1:{port}/exe"));
        release["assets"][1]["browser_download_url"] = json!(format!("http://127.0.0.1:{port}/sums"));
        let release_body = release.to_string();
        let sums_body = format!("{sum}  pc-iot-remote.exe\n");
        let hits = std::sync::Arc::new(Mutex::new(0usize));
        let hits2 = hits.clone();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { break };
                let mut buf = [0u8; 2048];
                let n = stream.read(&mut buf).unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]).to_string();
                let body: Vec<u8> = if req.starts_with("GET /exe") {
                    payload.clone()
                } else if req.starts_with("GET /sums") {
                    sums_body.clone().into_bytes()
                } else {
                    release_body.clone().into_bytes()
                };
                let head = format!(
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    body.len()
                );
                let _ = stream.write_all(head.as_bytes());
                let _ = stream.write_all(&body);
                *hits2.lock().unwrap() += 1;
            }
        });
        // Use the plain-http client through check_update_for by fetching release URL directly.
        let fetcher = |url: &str| http_get(url, 1024 * 1024);
        let rel = parse_release(&fetcher(&format!("http://127.0.0.1:{port}/latest")).unwrap()).unwrap();
        assert_eq!(rel.tag, "v3.0.0");
        let downloaded = fetcher(&rel.assets[0].url).unwrap();
        assert_eq!(sha256_hex(&downloaded), sum);
        assert_eq!(parse_sums(&String::from_utf8_lossy(&fetcher(&rel.assets[1].url).unwrap()), "pc-iot-remote.exe").as_deref(), Some(sum.as_str()));
        assert!(*hits.lock().unwrap() >= 3);
    }
}
