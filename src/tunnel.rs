//! External access over mobile data (LTE/5G).
//!
//! * `tunnel` mode spawns a Cloudflare Quick Tunnel child process
//!   (`cloudflared tunnel --no-autoupdate --url http://127.0.0.1:<PORT>`), reads
//!   the generated `https://<name>.trycloudflare.com` URL from its output in
//!   real time and kills the child cleanly when the server shuts down.
//! * `public_url` mode accepts a user-managed Cloudflare Named Tunnel,
//!   Tailscale Funnel or reverse-proxy URL directly.
//! * Both produce an external pairing URI
//!   `pcremote://pair?url=<percent-encoded https://...>&pin=<PIN>&ver=<VERSION>`
//!   that the Android app understands.

use std::env;
use std::io::{BufRead, BufReader, Read};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

pub const INSTALL_HINT: &str = "cloudflared가 없습니다. 설치: winget install --id Cloudflare.cloudflared -e (또는 https://github.com/cloudflare/cloudflared/releases/latest)";
/// Built-in external address (fixed domain) advertised when the user has neither
/// overridden it (`--public-url <URL>` / `PC_REMOTE_PUBLIC_URL` / `config.json`) nor
/// turned it off (`--public-url ""` / `settings.set public_url ""`).
pub const DEFAULT_PUBLIC_URL: &str = "https://remote.koharu.live";
const TRYCLOUDFLARE_SUFFIX: &str = ".trycloudflare.com";

/// Percent-encode a query parameter value (RFC 3986 unreserved characters stay).
pub fn percent_encode(input: &str) -> String {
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

/// Extract the first `https://<name>.trycloudflare.com` URL from a cloudflared log line.
///
/// Real output examples:
/// `2026-12-26T09:00:00Z INF |  https://blue-sky-1234.trycloudflare.com   |`
/// `INF Requested quick tunnel URL: https://blue-sky-1234.trycloudflare.com`
pub fn extract_tunnel_url(line: &str) -> Option<String> {
    let mut search_from = 0usize;
    while let Some(rel) = line[search_from..].find("https://") {
        let idx = search_from + rel;
        let rest = &line[idx + "https://".len()..];
        let end = rest
            .find(|c: char| {
                c.is_whitespace()
                    || matches!(c, '|' | '"' | '\'' | ')' | '(' | '>' | '<' | ',' | ';' | ']' | '[')
            })
            .unwrap_or(rest.len());
        let authority = rest[..end].trim_end_matches('/');
        let host = authority.split('/').next().unwrap_or("");
        let host_lower = host.to_ascii_lowercase();
        if let Some(label) = host_lower.strip_suffix(TRYCLOUDFLARE_SUFFIX) {
            let valid = !label.is_empty()
                && label.len() <= 63
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label
                    .chars()
                    .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-');
            if valid {
                return Some(format!("https://{host}"));
            }
        }
        search_from = idx + "https://".len();
    }
    None
}

/// External pairing URI understood by Android v3.2.0+ (`QrPayload`); v7.1.1 emits `ver=7.1.1`.
pub fn external_pairing_uri(url: &str, pin: &str, version: &str) -> String {
    format!(
        "pcremote://pair?url={}&pin={}&ver={}",
        percent_encode(url.trim_end_matches('/')),
        pin,
        version
    )
}

/// Validate + normalize a user-supplied external URL (`https://remote.example.com`).
/// Accepts `http(s)://` and `ws(s)://` (mapped to `http(s)`), strips trailing `/`.
pub fn normalize_public_url(input: &str) -> Result<String, String> {
    let s = input.trim().trim_end_matches('/');
    if s.is_empty() || s.len() > 512 {
        return Err("--public-url 값이 비어 있거나 너무 깁니다. 예: https://remote.koharu.live".to_string());
    }
    if s.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err("--public-url 에는 공백이나 제어문자를 넣을 수 없습니다.".to_string());
    }
    let lower = s.to_ascii_lowercase();
    let (scheme, rest) = if let Some(r) = lower.strip_prefix("https://") {
        ("https", &s[s.len() - r.len()..])
    } else if let Some(r) = lower.strip_prefix("http://") {
        ("http", &s[s.len() - r.len()..])
    } else if let Some(r) = lower.strip_prefix("wss://") {
        ("https", &s[s.len() - r.len()..])
    } else if let Some(r) = lower.strip_prefix("ws://") {
        ("http", &s[s.len() - r.len()..])
    } else {
        return Err("--public-url 은 http:// 또는 https:// 로 시작해야 합니다. 예: https://remote.koharu.live".to_string());
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    if authority.is_empty() || authority.contains('@') {
        return Err("--public-url 에 호스트가 없습니다. 예: https://remote.koharu.live".to_string());
    }
    let host = if let Some(inner) = authority.strip_prefix('[') {
        inner.split(']').next().unwrap_or("")
    } else {
        authority.split(':').next().unwrap_or("")
    };
    if host.is_empty()
        || !host
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-' || c == '_' || c == ':')
    {
        return Err("--public-url 호스트 형식이 올바르지 않습니다.".to_string());
    }
    Ok(format!("{scheme}://{rest}"))
}

fn cloudflared_exe_name() -> &'static str {
    if cfg!(windows) {
        "cloudflared.exe"
    } else {
        "cloudflared"
    }
}

/// Search PATH plus common install locations for the `cloudflared` binary.
pub fn locate_cloudflared() -> Option<PathBuf> {
    let path_var = env::var_os("PATH");
    let exe_dir = env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(Path::to_path_buf));
    locate_cloudflared_with(path_var.as_deref(), exe_dir.as_deref(), &env_candidates())
}

/// Testable core of [`locate_cloudflared`].
pub fn locate_cloudflared_with(
    path_var: Option<&std::ffi::OsStr>,
    exe_dir: Option<&Path>,
    extra_candidates: &[PathBuf],
) -> Option<PathBuf> {
    let name = cloudflared_exe_name();
    if let Some(path_var) = path_var {
        for dir in env::split_paths(path_var) {
            let candidate = dir.join(name);
            if candidate.is_file() {
                return Some(candidate);
            }
            if cfg!(windows) {
                let bare = dir.join("cloudflared");
                if bare.is_file() {
                    return Some(bare);
                }
            }
        }
    }
    if let Some(dir) = exe_dir {
        for candidate in [dir.join(name), dir.join("bin").join(name)] {
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }
    for candidate in extra_candidates {
        if candidate.is_file() {
            return Some(candidate.clone());
        }
    }
    None
}

/// Platform-specific common install paths (checked after PATH and the exe folder).
pub fn env_candidates() -> Vec<PathBuf> {
    let mut out = Vec::new();
    if cfg!(windows) {
        if let Ok(local) = env::var("LOCALAPPDATA") {
            let base = PathBuf::from(local);
            out.push(base.join("Microsoft").join("WinGet").join("Links").join("cloudflared.exe"));
            out.push(base.join("cloudflared").join("cloudflared.exe"));
            out.push(base.join("Programs").join("cloudflared").join("cloudflared.exe"));
        }
        if let Ok(pf) = env::var("PROGRAMFILES") {
            let base = PathBuf::from(pf);
            out.push(base.join("cloudflared").join("cloudflared.exe"));
            out.push(base.join("Cloudflare").join("cloudflared").join("cloudflared.exe"));
        }
        if let Ok(pf86) = env::var("ProgramFiles(x86)") {
            out.push(PathBuf::from(pf86).join("cloudflared").join("cloudflared.exe"));
        }
        out.push(PathBuf::from(r"C:\Cloudflared\bin\cloudflared.exe"));
    } else {
        for p in [
            "/usr/local/bin/cloudflared",
            "/usr/bin/cloudflared",
            "/opt/homebrew/bin/cloudflared",
            "/snap/bin/cloudflared",
        ] {
            out.push(PathBuf::from(p));
        }
        if let Ok(home) = env::var("HOME") {
            out.push(PathBuf::from(home).join(".local").join("bin").join("cloudflared"));
        }
    }
    out
}

/// Running `cloudflared` child process. Killed cleanly on [`TunnelProcess::stop`] / drop.
pub struct TunnelProcess {
    child: Arc<Mutex<Option<Child>>>,
    url: Arc<Mutex<Option<String>>>,
    stopped: Arc<AtomicBool>,
}

impl TunnelProcess {
    /// Spawn `cloudflared tunnel --no-autoupdate --url <local_url>` and stream its output.
    /// `on_url` is invoked exactly once, on a reader thread, with the trycloudflare URL.
    pub fn spawn<F>(bin: &Path, local_url: &str, on_url: F) -> Result<Self, String>
    where
        F: Fn(String) + Send + Sync + 'static,
    {
        let mut cmd = Command::new(bin);
        cmd.arg("tunnel")
            .arg("--no-autoupdate")
            .arg("--url")
            .arg(local_url)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            cmd.creation_flags(CREATE_NO_WINDOW);
        }
        let mut child = cmd
            .spawn()
            .map_err(|e| format!("cloudflared 실행 실패: {e}"))?;

        let stdout = child.stdout.take();
        let stderr = child.stderr.take();
        let child_slot = Arc::new(Mutex::new(Some(child)));
        let url_slot: Arc<Mutex<Option<String>>> = Arc::new(Mutex::new(None));
        let stopped = Arc::new(AtomicBool::new(false));
        let on_url: Arc<dyn Fn(String) + Send + Sync> = Arc::new(on_url);

        let mut streams: Vec<Box<dyn Read + Send>> = Vec::new();
        if let Some(out) = stdout {
            streams.push(Box::new(out));
        }
        if let Some(err) = stderr {
            streams.push(Box::new(err));
        }
        for stream in streams {
            let url_slot = url_slot.clone();
            let stopped = stopped.clone();
            let on_url = on_url.clone();
            std::thread::spawn(move || {
                let reader = BufReader::new(stream);
                for line in reader.lines().map_while(Result::ok) {
                    if stopped.load(Ordering::Relaxed) {
                        break;
                    }
                    if let Some(found) = extract_tunnel_url(&line) {
                        let mut slot = url_slot.lock().unwrap_or_else(|p| p.into_inner());
                        if slot.is_none() {
                            *slot = Some(found.clone());
                            drop(slot);
                            on_url(found);
                        }
                    }
                }
            });
        }

        Ok(Self { child: child_slot, url: url_slot, stopped })
    }

    pub fn url(&self) -> Option<String> {
        self.url.lock().unwrap_or_else(|p| p.into_inner()).clone()
    }

    /// Terminate the child process (`cloudflared`) and wait for it to exit.
    pub fn stop(&self) {
        self.stopped.store(true, Ordering::Relaxed);
        let mut slot = self.child.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(mut child) = slot.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
    }
}

impl Drop for TunnelProcess {
    fn drop(&mut self) {
        self.stop();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_url_from_cloudflared_log_lines() {
        let box_line = "2026-12-26T09:12:33Z INF |  https://brave-tiger-4821.trycloudflare.com                                    |";
        assert_eq!(
            extract_tunnel_url(box_line).as_deref(),
            Some("https://brave-tiger-4821.trycloudflare.com")
        );
        let plain = "INF Requested quick tunnel URL: https://abc-def-123.trycloudflare.com";
        assert_eq!(
            extract_tunnel_url(plain).as_deref(),
            Some("https://abc-def-123.trycloudflare.com")
        );
        let quoted = "time=\"...\" msg=\"Your quick Tunnel has been created! Visit it at: https://my-tunnel.trycloudflare.com\"";
        assert_eq!(
            extract_tunnel_url(quoted).as_deref(),
            Some("https://my-tunnel.trycloudflare.com")
        );
        // Rejects unrelated URLs and malformed hostnames.
        assert_eq!(extract_tunnel_url("INF https://www.cloudflare.com/docs"), None);
        assert_eq!(extract_tunnel_url("INF https://api.trycloudflare.com.evil.com"), None);
        assert_eq!(extract_tunnel_url("INF https://-bad-.trycloudflare.com"), None);
        assert_eq!(extract_tunnel_url("no url here"), None);
    }

    #[test]
    fn external_pairing_uri_percent_encodes_url() {
        let uri = external_pairing_uri("https://brave-tiger-4821.trycloudflare.com/", "482913", "7.1.1");
        assert_eq!(
            uri,
            "pcremote://pair?url=https%3A%2F%2Fbrave-tiger-4821.trycloudflare.com&pin=482913&ver=7.1.1"
        );
        let custom = external_pairing_uri("https://remote.koharu.live:8443/a b", "482913", "7.1.1");
        assert_eq!(
            custom,
            "pcremote://pair?url=https%3A%2F%2Fremote.koharu.live%3A8443%2Fa%20b&pin=482913&ver=7.1.1"
        );
        assert_eq!(percent_encode("a-b_c.d~"), "a-b_c.d~");
        // v7 default fixed domain pairing URI.
        let fixed = external_pairing_uri(crate::tunnel::DEFAULT_PUBLIC_URL, "482913", "7.1.1");
        assert_eq!(
            fixed,
            "pcremote://pair?url=https%3A%2F%2Fremote.koharu.live&pin=482913&ver=7.1.1"
        );
    }

    #[test]
    fn normalizes_public_urls() {
        assert_eq!(
            normalize_public_url("  https://remote.koharu.live/ ").unwrap(),
            "https://remote.koharu.live"
        );
        assert_eq!(
            normalize_public_url("wss://remote.koharu.live").unwrap(),
            "https://remote.koharu.live"
        );
        assert_eq!(
            normalize_public_url("http://100.64.0.5:8765").unwrap(),
            "http://100.64.0.5:8765"
        );
        assert_eq!(
            normalize_public_url("https://remote.koharu.live/app").unwrap(),
            "https://remote.koharu.live/app"
        );
        assert!(normalize_public_url("").is_err());
        assert!(normalize_public_url("remote.koharu.live").is_err());
        assert!(normalize_public_url("ftp://remote.koharu.live").is_err());
        assert!(normalize_public_url("https://user@evil.com").is_err());
        assert!(normalize_public_url("https://bad host.com").is_err());
        assert!(normalize_public_url("https://").is_err());
    }

    #[test]
    fn locates_cloudflared_in_path_or_extra_dirs() {
        let dir = std::env::temp_dir().join(format!("pc-remote-tunnel-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let name = cloudflared_exe_name();
        let bin = dir.join(name);
        std::fs::write(&bin, b"stub").unwrap();

        // tmp_paths = [dir] — PATH is actually an OsString list joined by platform separator.
        let path_var = std::ffi::OsString::from(dir.as_os_str());
        let found = locate_cloudflared_with(Some(&path_var), None, &[]);
        assert_eq!(found.as_deref(), Some(bin.as_path()));

        // Exe-dir fallback when PATH has no match.
        let empty_path = std::env::temp_dir().join(format!("pc-remote-empty-{}", std::process::id()));
        std::fs::create_dir_all(&empty_path).unwrap();
        let empty_os = std::ffi::OsString::from(empty_path.as_os_str());
        let via_exe_dir = locate_cloudflared_with(Some(&empty_os), Some(&dir), &[]);
        assert_eq!(via_exe_dir.as_deref(), Some(bin.as_path()));

        let via_extra = locate_cloudflared_with(Some(&empty_os), None, &[bin.clone()]);
        assert_eq!(via_extra.as_deref(), Some(bin.as_path()));

        let none = locate_cloudflared_with(Some(&empty_os), None, &[dir.join("missing")]);
        assert!(none.is_none());

        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&empty_path);
    }
}
