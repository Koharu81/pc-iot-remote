//! NVIDIA GPU telemetry via `nvidia-smi` (never fabricates numbers).

use std::io::Write;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use serde_json::{json, Value};

pub const GPU_QUERY_FIELDS: &str =
    "name,utilization.gpu,memory.used,memory.total,temperature.gpu,power.draw,fan.speed";

#[cfg(windows)]
const NVIDIA_SMI_FALLBACKS: &[&str] = &[
    r"C:\Windows\System32\nvidia-smi.exe",
    r"C:\Program Files\NVIDIA Corporation\NVSMI\nvidia-smi.exe",
];

#[derive(Debug, Clone, PartialEq)]
pub struct GpuInfo {
    pub name: String,
    pub util: Option<f64>,
    pub mem_used_mb: Option<f64>,
    pub mem_total_mb: Option<f64>,
    pub temp_c: Option<f64>,
    pub power_w: Option<f64>,
    pub fan: Option<f64>,
}

impl GpuInfo {
    pub fn to_json(&self) -> Value {
        json!({
            "name": self.name,
            "util": self.util,
            "mem_used_mb": self.mem_used_mb,
            "mem_total_mb": self.mem_total_mb,
            "temp_c": self.temp_c,
            "power_w": self.power_w,
            "fan": self.fan,
        })
    }
}

pub fn find_nvidia_smi() -> Option<PathBuf> {
    let exe_name = if cfg!(windows) { "nvidia-smi.exe" } else { "nvidia-smi" };
    if let Some(paths) = std::env::var_os("PATH") {
        for dir in std::env::split_paths(&paths) {
            let candidate = dir.join(exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }
    #[cfg(windows)]
    for fallback in NVIDIA_SMI_FALLBACKS {
        let path = PathBuf::from(fallback);
        if path.is_file() {
            return Some(path);
        }
    }
    None
}

fn parse_gpu_number(raw: &str) -> Option<f64> {
    let cleaned = raw.trim().trim_matches(|c| c == '[' || c == ']');
    let cleaned = cleaned.replace("N/A", "");
    let cleaned = cleaned.trim();
    if cleaned.is_empty() {
        return None;
    }
    cleaned.parse::<f64>().ok()
}

/// Parse one line of `nvidia-smi --format=csv,noheader,nounits` output.
pub fn parse_nvidia_smi_line(line: &str) -> Result<GpuInfo, String> {
    let parts: Vec<&str> = line.split(',').map(str::trim).collect();
    if parts.len() < 5 || parts[0].is_empty() {
        return Err(format!("nvidia-smi 출력을 해석하지 못했습니다: {line:?}"));
    }
    Ok(GpuInfo {
        name: parts[0].to_string(),
        util: parse_gpu_number(parts[1]),
        mem_used_mb: parse_gpu_number(parts[2]),
        mem_total_mb: parse_gpu_number(parts[3]),
        temp_c: parse_gpu_number(parts[4]),
        power_w: parts.get(5).and_then(|p| parse_gpu_number(p)),
        fan: parts.get(6).and_then(|p| parse_gpu_number(p)),
    })
}

pub enum RunOutcome {
    Finished(std::process::Output),
    Timeout,
}

/// Run a command with a hard timeout (std has no built-in wait timeout).
pub fn run_with_timeout(mut cmd: Command, timeout: Duration) -> std::io::Result<RunOutcome> {
    let mut child = cmd.spawn()?;
    let started = Instant::now();
    loop {
        if child.try_wait()?.is_some() {
            break;
        }
        if started.elapsed() >= timeout {
            let _ = child.kill();
            let _ = child.wait();
            return Ok(RunOutcome::Timeout);
        }
        std::thread::sleep(Duration::from_millis(25));
    }
    child.wait_with_output().map(RunOutcome::Finished)
}

/// Query the first GPU. Returns `(None, Some(reason))` when unavailable.
pub fn query_gpu() -> (Option<GpuInfo>, Option<String>) {
    let Some(exe) = find_nvidia_smi() else {
        return (
            None,
            Some("nvidia-smi를 찾을 수 없습니다 (NVIDIA 드라이버가 설치되어 있어야 합니다).".to_string()),
        );
    };

    let mut cmd = Command::new(exe);
    cmd.arg(format!("--query-gpu={GPU_QUERY_FIELDS}"))
        .arg("--format=csv,noheader,nounits")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    crate::platform::hide_console(&mut cmd);

    let output = match run_with_timeout(cmd, Duration::from_secs(4)) {
        Err(err) => return (None, Some(format!("nvidia-smi 실행 실패: {err}"))),
        Ok(RunOutcome::Timeout) => return (None, Some("nvidia-smi 응답 시간 초과".to_string())),
        Ok(RunOutcome::Finished(output)) => output,
    };

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        let stdout = String::from_utf8_lossy(&output.stdout);
        let detail = [stderr.trim(), stdout.trim()]
            .into_iter()
            .find(|s| !s.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| format!("종료 코드 {:?}", output.status.code()));
        return (None, Some(format!("nvidia-smi 오류: {detail}")));
    }

    let stdout = String::from_utf8_lossy(&output.stdout);
    let Some(line) = stdout.lines().map(str::trim).find(|l| !l.is_empty()) else {
        return (None, Some("nvidia-smi 출력이 비어 있습니다.".to_string()));
    };
    match parse_nvidia_smi_line(line) {
        Ok(info) => (Some(info), None),
        Err(reason) => (None, Some(reason)),
    }
}

/// Write a brief diagnostic line for tests / help.
#[allow(dead_code)]
pub fn _flush_hint(mut w: impl Write) {
    let _ = writeln!(w, "gpu telemetry uses nvidia-smi ({GPU_QUERY_FIELDS})");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_gtx1050ti_line() {
        let line = "NVIDIA GeForce GTX 1050 Ti, 12, 512, 4096, 41, 22.10, 30";
        let info = parse_nvidia_smi_line(line).unwrap();
        assert_eq!(info.name, "NVIDIA GeForce GTX 1050 Ti");
        assert_eq!(info.util, Some(12.0));
        assert_eq!(info.mem_used_mb, Some(512.0));
        assert_eq!(info.mem_total_mb, Some(4096.0));
        assert_eq!(info.temp_c, Some(41.0));
        assert_eq!(info.power_w, Some(22.10));
        assert_eq!(info.fan, Some(30.0));
    }

    #[test]
    fn parses_not_available_fields_as_none() {
        let line = "NVIDIA GeForce RTX 3060, [N/A], 1024, 12288, 45, [N/A], [N/A]";
        let info = parse_nvidia_smi_line(line).unwrap();
        assert_eq!(info.util, None);
        assert_eq!(info.mem_used_mb, Some(1024.0));
        assert_eq!(info.power_w, None);
        assert_eq!(info.fan, None);
    }

    #[test]
    fn rejects_garbage_lines() {
        assert!(parse_nvidia_smi_line("").is_err());
        assert!(parse_nvidia_smi_line("NVIDIA, 1, 2").is_err());
        assert!(parse_nvidia_smi_line("NVIDIA, abc, 1, 2, 3").is_ok());
    }

    #[test]
    #[cfg(not(windows))]
    fn missing_nvidia_smi_reports_reason() {
        if find_nvidia_smi().is_some() {
            return; // machine actually has nvidia-smi
        }
        let (gpu, error) = query_gpu();
        assert!(gpu.is_none());
        let error = error.unwrap();
        assert!(error.contains("nvidia-smi"), "unexpected reason: {error}");
    }
}
