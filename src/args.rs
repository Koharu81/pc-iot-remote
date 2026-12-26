//! Minimal CLI argument parsing (no clap → small binary, fast build).

#[derive(Debug, Clone)]
pub struct Args {
    pub host: String,
    pub port: u16,
    pub pin: Option<String>,
    pub qr: bool,
    pub no_qr: bool,
    pub wol: Option<String>,
    pub broadcast: String,
    pub wol_port: u16,
    pub update_repo: Option<String>,
    /// Expose this PC over the internet through a Cloudflare Quick Tunnel (`cloudflared`).
    pub tunnel: bool,
    /// User-supplied external URL (Cloudflare Named Tunnel / Tailscale / reverse proxy).
    /// `Some("")` explicitly turns off the built-in fixed domain (`https://remote.koharu.live`).
    pub public_url: Option<String>,
    pub check_update: bool,
    pub update: bool,
    /// Skip the automatic GitHub Releases check that runs on every launch.
    pub no_update_check: bool,
    /// On launch, only announce a newer release instead of auto-downloading and applying it.
    pub no_auto_update: bool,
    pub help: bool,
    pub version: bool,
}

impl Default for Args {
    fn default() -> Self {
        Self {
            host: "0.0.0.0".to_string(),
            port: 8765,
            pin: None,
            qr: false,
            no_qr: false,
            wol: None,
            broadcast: "255.255.255.255".to_string(),
            wol_port: 9,
            update_repo: None,
            tunnel: false,
            public_url: None,
            check_update: false,
            update: false,
            no_update_check: false,
            no_auto_update: false,
            help: false,
            version: false,
        }
    }
}

impl Args {
    pub fn parse_from<I: IntoIterator<Item = String>>(iter: I) -> Result<Self, String> {
        let mut args = Args::default();
        let mut iter = iter.into_iter();
        while let Some(arg) = iter.next() {
            match arg.as_str() {
                "--host" => args.host = next_value(&mut iter, "--host")?,
                "--port" => {
                    let raw = next_value(&mut iter, "--port")?;
                    args.port = raw
                        .parse::<u16>()
                        .map_err(|_| format!("--port 값이 올바르지 않습니다: {raw}"))?;
                }
                "--pin" => args.pin = Some(next_value(&mut iter, "--pin")?),
                "--qr" => args.qr = true,
                "--no-qr" => args.no_qr = true,
                "--wol" => args.wol = Some(next_value(&mut iter, "--wol")?),
                "--broadcast" => args.broadcast = next_value(&mut iter, "--broadcast")?,
                "--wol-port" => {
                    let raw = next_value(&mut iter, "--wol-port")?;
                    args.wol_port = raw
                        .parse::<u16>()
                        .map_err(|_| format!("--wol-port 값이 올바르지 않습니다: {raw}"))?;
                }
                "--update-repo" => args.update_repo = Some(next_value(&mut iter, "--update-repo")?),
                "--tunnel" => args.tunnel = true,
                "--public-url" => args.public_url = Some(next_value(&mut iter, "--public-url")?),
                "--check-update" => args.check_update = true,
                "--update" => args.update = true,
                "--no-update-check" => args.no_update_check = true,
                "--no-auto-update" => args.no_auto_update = true,
                "-h" | "--help" => args.help = true,
                "-V" | "--version" => args.version = true,
                other => return Err(format!("알 수 없는 옵션: {other} (--help 참고)")),
            }
        }
        Ok(args)
    }
}

fn next_value<I: Iterator<Item = String>>(iter: &mut I, flag: &str) -> Result<String, String> {
    iter.next().ok_or_else(|| format!("{flag} 뒤에 값이 필요합니다."))
}

pub fn help_text() -> &'static str {
    "PC IoT Remote 6 — PC↔폰 로컬 WebSocket 리모컨\n\
     \n\
     사용법:\n\
       pc-iot-remote [옵션]\n\
       pc-iot-remote --wol <MAC> [--broadcast 255.255.255.255] [--wol-port 9]\n\
       pc-iot-remote --check-update [--update-repo owner/repo]\n\
       pc-iot-remote --update [--update-repo owner/repo]\n\
     \n\
     옵션:\n\
       --host <주소>           바인딩 주소 (기본 0.0.0.0 = LAN 전체)\n\
       --port <포트>           포트 (기본 8765, 0 = 임의 포트)\n\
       --pin <PIN>             고정 PIN (미지정 시 REMOTE_PIN 환경변수 또는 임의 6자리)\n\
       --qr                    파이프 출력에서도 터미널 QR 항상 출력\n\
       --no-qr                 QR 출력 안 함\n\
       --wol <MAC>             Wake-on-LAN 매직패킷을 보내고 종료 (예: 00:11:22:33:44:55)\n\
       --broadcast <IP>        WOL 브로드캐스트 주소 (기본 255.255.255.255)\n\
       --wol-port <포트>       WOL UDP 포트 (기본 9)\n\
       --update-repo <o/r>     자동 업데이트 GitHub 저장소 (owner/repo, 설정에 저장)\n\
                               기본값: Koharu81/pc-iot-remote, 환경변수 PC_REMOTE_UPDATE_REPO\n\
       --no-update-check       실행 시 자동 GitHub 릴리스 확인을 끔 (환경변수 PC_REMOTE_NO_UPDATE_CHECK=1)\n\
       --no-auto-update        새 버전이 있으면 자동 적용하지 않고 알림만 (환경변수 PC_REMOTE_NO_AUTO_UPDATE=1)\n\
       --tunnel                Cloudflare Quick Tunnel(cloudflared)을 실행해 LTE/5G 외부 주소·QR 생성\n\
                               (기본 고정 도메인보다 우선) 환경변수 PC_REMOTE_TUNNEL=1·config.json tunnel 로도 활성화\n\
       --public-url <URL>      직접 운영하는 외부 주소(Cloudflare Named Tunnel·Tailscale·리버스 프록시)\n\
                               미지정 시 기본 고정 도메인 https://remote.koharu.live\n\
                               빈 문자열(\"\")이면 고정 도메인을 끄고 LAN 전용으로 실행\n\
                               환경변수 PC_REMOTE_PUBLIC_URL\n\
       --check-update          최신 GitHub 릴리스를 확인하고 종료 (업데이트 있으면 종료 코드 1)\n\
       --update                최신 릴리스를 내려받아 검증하고 실행 파일을 교체·재시작 (Windows)\n\
       -V, --version           버전 출력\n\
       -h, --help              이 도움말\n"
}

/// Resolve the pairing PIN from `--pin`, `REMOTE_PIN`, or a random 6-digit code.
pub fn resolve_pin(cli_pin: Option<&str>, env_pin: Option<&str>) -> Result<String, String> {
    let candidate = cli_pin
        .or(env_pin)
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    match candidate {
        None => Ok(generate_pin()),
        Some(pin) => {
            if pin.len() > 32 || pin.chars().any(|c| c.is_whitespace()) {
                return Err("PIN은 공백 없이 32자 이하여야 합니다.".to_string());
            }
            Ok(pin)
        }
    }
}

/// True for `1`, `true`, `yes`, `on` (case-insensitive) — used for env/config flags.
pub fn env_truthy(value: Option<&str>) -> bool {
    matches!(
        value.map(|v| v.trim().to_ascii_lowercase()).as_deref(),
        Some("1" | "true" | "yes" | "on")
    )
}

fn generate_pin() -> String {
    format!("{:06}", rand::random_range(0..1_000_000u32))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_defaults_and_overrides() {
        let a = Args::parse_from(Vec::<String>::new()).unwrap();
        assert_eq!(a.host, "0.0.0.0");
        assert_eq!(a.port, 8765);
        assert!(a.pin.is_none());
        assert!(!a.check_update);
        assert!(!a.update);
        assert!(a.update_repo.is_none());

        let a = Args::parse_from(
            vec![
                "--host", "127.0.0.1", "--port", "0", "--pin", "123456", "--no-qr",
            ]
            .into_iter()
            .map(String::from),
        )
        .unwrap();
        assert_eq!(a.host, "127.0.0.1");
        assert_eq!(a.port, 0);
        assert_eq!(a.pin.as_deref(), Some("123456"));
        assert!(a.no_qr);
    }

    #[test]
    fn parses_wol_flags() {
        let a = Args::parse_from(
            vec!["--wol", "aa:bb:cc:dd:ee:ff", "--broadcast", "192.168.0.255", "--wol-port", "7"]
                .into_iter()
                .map(String::from),
        )
        .unwrap();
        assert_eq!(a.wol.as_deref(), Some("aa:bb:cc:dd:ee:ff"));
        assert_eq!(a.broadcast, "192.168.0.255");
        assert_eq!(a.wol_port, 7);
    }

    #[test]
    fn parses_update_flags() {
        let a = Args::parse_from(
            vec!["--check-update", "--update-repo", "Koharu81/pc-iot-remote"]
                .into_iter()
                .map(String::from),
        )
        .unwrap();
        assert!(a.check_update);
        assert!(!a.update);
        assert_eq!(a.update_repo.as_deref(), Some("Koharu81/pc-iot-remote"));

        let a = Args::parse_from(vec!["--update".to_string()]).unwrap();
        assert!(a.update);
        assert!(Args::parse_from(vec!["--update-repo".to_string()]).is_err());
    }

    #[test]
    fn parses_tunnel_and_public_url_flags() {
        let a = Args::parse_from(
            vec!["--tunnel", "--public-url", "https://remote.koharu.live"]
                .into_iter()
                .map(String::from),
        )
        .unwrap();
        assert!(a.tunnel);
        assert_eq!(a.public_url.as_deref(), Some("https://remote.koharu.live"));
        assert!(Args::parse_from(vec!["--public-url".to_string()]).is_err());
        assert!(env_truthy(Some("1")));
        assert!(env_truthy(Some(" TRUE ")));
        assert!(env_truthy(Some("yes")));
        assert!(!env_truthy(Some("0")));
        assert!(!env_truthy(None));
    }

    #[test]
    fn rejects_unknown_and_missing_values() {
        assert!(Args::parse_from(vec!["--bogus".to_string()]).is_err());
        assert!(Args::parse_from(vec!["--port".to_string()]).is_err());
        assert!(Args::parse_from(vec!["--port".to_string(), "x".to_string()]).is_err());
    }

    #[test]
    fn help_mentions_v2_flags() {
        for flag in ["--update-repo", "--check-update", "--update", "--wol", "--pin", "--tunnel", "--public-url", "--no-update-check", "--no-auto-update"] {
            assert!(help_text().contains(flag), "{flag}");
        }
    }

    #[test]
    fn parses_v6_no_update_flags() {
        let a = Args::parse_from(Vec::<String>::new()).unwrap();
        assert!(!a.no_update_check);
        assert!(!a.no_auto_update);
        assert!(a.public_url.is_none());
        let a = Args::parse_from(vec!["--no-update-check".to_string(), "--no-auto-update".to_string()]).unwrap();
        assert!(a.no_update_check);
        assert!(a.no_auto_update);
        // --public-url "" is kept as Some("") so the fixed domain can be turned off.
        let a = Args::parse_from(vec!["--public-url".to_string(), String::new()]).unwrap();
        assert_eq!(a.public_url.as_deref(), Some(""));
    }

    #[test]
    fn pin_resolution_order() {
        let generated = resolve_pin(None, None).unwrap();
        assert_eq!(generated.len(), 6);
        assert!(generated.chars().all(|c| c.is_ascii_digit()));
        assert_eq!(resolve_pin(Some("123456"), None).unwrap(), "123456");
        assert_eq!(resolve_pin(None, Some("654321")).unwrap(), "654321");
        assert_eq!(resolve_pin(Some("1111"), Some("654321")).unwrap(), "1111");
        assert!(resolve_pin(Some("has space"), None).is_err());
        assert!(resolve_pin(None, Some(&"9".repeat(33))).is_err());
    }
}
