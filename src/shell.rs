//! `shell.exec` — run a command through PowerShell / cmd / sh with a hard
//! timeout and capped UTF-8 output.

use std::io::Read;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use crate::control::CmdError;
use crate::platform;

pub const MAX_STDOUT_BYTES: usize = 64 * 1024;
pub const MAX_STDERR_BYTES: usize = 16 * 1024;
const MAX_COMMAND_CHARS: usize = 32 * 1024;
const MIN_TIMEOUT_SEC: u64 = 1;
const MAX_TIMEOUT_SEC: u64 = 120;

/// Decode captured pipe bytes as UTF-8. When the byte cap cut through a
/// multi-byte character at the very end, keep only the complete characters
/// before it (instead of emitting a broken U+FFFD replacement). Genuinely
/// invalid bytes in the middle still fall back to lossy decoding.
pub fn decode_output(bytes: &[u8]) -> String {
    match std::str::from_utf8(bytes) {
        Ok(s) => s.to_string(),
        Err(e) if e.error_len().is_none() => {
            // `valid_up_to()` is a guaranteed UTF-8 char boundary.
            std::str::from_utf8(&bytes[..e.valid_up_to()])
                .unwrap_or("")
                .to_string()
        }
        Err(_) => String::from_utf8_lossy(bytes).into_owned(),
    }
}

struct PipeCapture {
    handle: std::thread::JoinHandle<(Vec<u8>, u64)>,
}

fn spawn_reader<R: Read + Send + 'static>(mut reader: R, cap: usize) -> PipeCapture {
    let handle = std::thread::spawn(move || {
        let mut stored = Vec::new();
        let mut total = 0u64;
        let mut buf = [0u8; 8192];
        loop {
            match reader.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => {
                    total += n as u64;
                    if stored.len() < cap {
                        let take = (cap - stored.len()).min(n);
                        stored.extend_from_slice(&buf[..take]);
                    }
                }
                Err(_) => break,
            }
        }
        (stored, total)
    });
    PipeCapture { handle }
}

struct RunOutput {
    exit_code: Option<i32>,
    stdout: Vec<u8>,
    stderr: Vec<u8>,
    stdout_total: u64,
    stderr_total: u64,
    timed_out: bool,
    duration_ms: u64,
}

#[cfg(unix)]
fn kill_tree(child: &mut std::process::Child) {
    // The child runs in its own process group (process_group(0)), so a negative
    // pid kills the shell and every command it spawned.
    let pid = child.id() as i32;
    unsafe {
        libc::kill(-pid, libc::SIGKILL);
    }
    let _ = child.kill();
}

#[cfg(windows)]
fn kill_tree(child: &mut std::process::Child) {
    let pid = child.id();
    let mut cmd = Command::new("taskkill.exe");
    cmd.args(["/F", "/T", "/PID", &pid.to_string()])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    platform::hide_console(&mut cmd);
    let _ = cmd.status();
    let _ = child.kill();
}

fn run_command(mut cmd: Command, timeout: Duration) -> Result<RunOutput, std::io::Error> {
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt;
        cmd.process_group(0);
    }
    let started = Instant::now();
    let mut child = cmd.spawn()?;
    let out_reader = spawn_reader(child.stdout.take().unwrap(), MAX_STDOUT_BYTES);
    let err_reader = spawn_reader(child.stderr.take().unwrap(), MAX_STDERR_BYTES);

    let mut exit_code = None;
    let mut timed_out = false;
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                exit_code = status.code();
                break;
            }
            Ok(None) => {
                if started.elapsed() >= timeout {
                    kill_tree(&mut child);
                    if let Ok(status) = child.wait() {
                        exit_code = status.code();
                    }
                    timed_out = true;
                    break;
                }
                std::thread::sleep(Duration::from_millis(15));
            }
            Err(e) => {
                let _ = child.kill();
                return Err(e);
            }
        }
    }
    let (stdout, stdout_total) = out_reader.handle.join().unwrap_or_default();
    let (stderr, stderr_total) = err_reader.handle.join().unwrap_or_default();
    Ok(RunOutput {
        exit_code,
        stdout,
        stderr,
        stdout_total,
        stderr_total,
        timed_out,
        duration_ms: started.elapsed().as_millis() as u64,
    })
}

/// `shell` = "powershell" | "cmd" | "sh". Default: powershell on Windows, sh elsewhere.
pub fn validate_shell(raw: Option<&str>) -> Result<String, CmdError> {
    match raw.map(|s| s.trim().to_ascii_lowercase()) {
        None => Ok(if cfg!(windows) { "powershell".into() } else { "sh".into() }),
        Some(s) if s.is_empty() => Ok(if cfg!(windows) { "powershell".into() } else { "sh".into() }),
        Some(s) if s == "powershell" || s == "cmd" || s == "sh" => Ok(s),
        Some(other) => Err(CmdError::invalid(format!(
            "shell 은 powershell/cmd/sh 중 하나여야 합니다: {other}"
        ))),
    }
}

pub fn exec(command: &str, shell: &str, cwd: Option<&str>, timeout_sec: Option<u64>) -> Result<Value, CmdError> {
    if command.trim().is_empty() {
        return Err(CmdError::invalid("command 가 비어 있습니다."));
    }
    if command.chars().count() > MAX_COMMAND_CHARS {
        return Err(CmdError::invalid(format!("command 가 너무 깁니다 (최대 {MAX_COMMAND_CHARS}자).")));
    }
    let timeout = timeout_sec.unwrap_or(30).clamp(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC);

    let cwd_path = match cwd {
        Some(raw) if !raw.trim().is_empty() => Some(crate::fsops::expand_path(raw)?),
        _ => None,
    };
    if let Some(ref dir) = cwd_path {
        if !dir.is_dir() {
            return Err(CmdError::new("not_a_directory", format!("cwd 가 디렉터리가 아닙니다: {}", dir.display())));
        }
    }

    let mut cmd = match shell {
        "powershell" => {
            #[cfg(windows)]
            {
                let mut c = Command::new("powershell.exe");
                let script = format!(
                    "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; $OutputEncoding=[System.Text.Encoding]::UTF8; $ProgressPreference='SilentlyContinue'; {}",
                    command
                );
                c.args(["-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", &script]);
                c
            }
            #[cfg(not(windows))]
            {
                return Err(CmdError::unsupported("powershell 실행은 Windows에서만 지원됩니다 (sh를 사용하세요)."));
            }
        }
        "cmd" => {
            #[cfg(windows)]
            {
                let mut c = Command::new("cmd.exe");
                let wrapped = format!("chcp 65001>nul & {}", command);
                c.args(["/D", "/S", "/C", &wrapped]);
                c
            }
            #[cfg(not(windows))]
            {
                return Err(CmdError::unsupported("cmd 실행은 Windows에서만 지원됩니다 (sh를 사용하세요)."));
            }
        }
        "sh" => {
            #[cfg(not(windows))]
            {
                let mut c = Command::new("sh");
                c.args(["-c", command]);
                c
            }
            #[cfg(windows)]
            {
                return Err(CmdError::unsupported("sh 실행은 Windows에서 지원되지 않습니다 (cmd 또는 powershell을 사용하세요)."));
            }
        }
        other => return Err(CmdError::invalid(format!("알 수 없는 shell: {other}"))),
    };
    if let Some(dir) = &cwd_path {
        cmd.current_dir(dir);
    }
    platform::hide_console(&mut cmd);

    let output = run_command(cmd, Duration::from_secs(timeout))
        .map_err(|e| CmdError::new("command_failed", format!("명령을 실행하지 못했습니다: {e}")))?;

    let stdout = decode_output(&output.stdout);
    let stderr = decode_output(&output.stderr);
    let truncated = output.stdout_total as usize > output.stdout.len()
        || output.stderr_total as usize > output.stderr.len()
        || stdout.len() < output.stdout.len()
        || stderr.len() < output.stderr.len();

    Ok(json!({
        "exit_code": output.exit_code,
        "stdout": stdout,
        "stderr": stderr,
        "truncated": truncated,
        "timed_out": output.timed_out,
        "duration_ms": output.duration_ms,
        "shell": shell,
        "cwd": cwd_path.map(|p| p.to_string_lossy().to_string()),
        "timeout_sec": timeout,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(not(windows))]
    #[test]
    fn sh_exec_captures_stdout_stderr_and_exit_code() {
        let r = exec("printf 'hello'; printf 'oops' >&2; exit 3", "sh", None, Some(5)).unwrap();
        assert_eq!(r["exit_code"], 3);
        assert_eq!(r["stdout"], "hello");
        assert_eq!(r["stderr"], "oops");
        assert_eq!(r["truncated"], false);
        assert_eq!(r["timed_out"], false);
        assert!(r["duration_ms"].as_u64().is_some());

        let utf8 = exec("printf '안녕 코하루'", "sh", None, None).unwrap();
        assert_eq!(utf8["stdout"], "안녕 코하루");
        assert_eq!(utf8["exit_code"], 0);
    }

    #[cfg(not(windows))]
    #[test]
    fn sh_exec_respects_timeout_and_cwd() {
        let r = exec("sleep 5", "sh", None, Some(1)).unwrap();
        assert_eq!(r["timed_out"], true);
        assert!(r["duration_ms"].as_u64().unwrap() < 4000);

        let r = exec("pwd", "sh", Some("/tmp"), Some(5)).unwrap();
        assert!(r["stdout"].as_str().unwrap().trim().ends_with("/tmp") || r["stdout"].as_str().unwrap().trim() == "/tmp");
    }

    #[cfg(not(windows))]
    #[test]
    fn sh_exec_truncates_large_output() {
        let r = exec("yes 0123456789 | head -c 200000", "sh", None, Some(10)).unwrap();
        let out = r["stdout"].as_str().unwrap();
        assert_eq!(out.len(), MAX_STDOUT_BYTES);
        assert_eq!(r["truncated"], true);
    }

    #[cfg(not(windows))]
    #[test]
    fn sh_exec_keeps_multibyte_characters_intact_at_the_cap() {
        // Each '가' is 3 UTF-8 bytes; 65536 % 3 == 1 so the byte cap splits the last one.
        let r = exec("yes '가' | tr -d '\\n' | head -c 65536", "sh", None, Some(10)).unwrap();
        let out = r["stdout"].as_str().unwrap();
        assert_eq!(out.len(), MAX_STDOUT_BYTES - 1, "incomplete trailing char dropped");
        assert_eq!(out.len() % 3, 0);
        assert!(out.chars().all(|c| c == '가'), "no replacement characters");
        assert_eq!(r["truncated"], true, "dropped tail bytes count as truncated");
    }

    #[test]
    fn decode_output_drops_only_incomplete_trailing_sequence() {
        // "가" = EA B0 80, "나" = EB 82 98
        assert_eq!(decode_output(&[0xEA, 0xB0, 0x80, 0xEB, 0x82, 0x98]), "가나");
        assert_eq!(decode_output(&[0xEA, 0xB0, 0x80, 0xEB]), "가");
        assert_eq!(decode_output(&[0xEA, 0xB0, 0x80, 0xEB, 0x82]), "가");
        // genuinely invalid byte inside → lossy fallback keeps the rest readable
        let lossy = decode_output(&[0x61, 0xFF, 0x62]);
        assert!(lossy.contains('a') && lossy.contains('b'));
        assert!(lossy.contains('\u{FFFD}'));
        assert_eq!(decode_output(b"plain ascii"), "plain ascii");
        assert_eq!(decode_output(&[]), "");
    }

    #[test]
    fn validates_arguments() {
        assert_eq!(exec("", "sh", None, None).unwrap_err().code, "invalid_value");
        assert_eq!(validate_shell(Some("bash")).unwrap_err().code, "invalid_value");
        assert_eq!(validate_shell(Some("SH")).unwrap(), "sh");
        assert_eq!(exec("ls", "sh", Some("/definitely/not/here"), None).unwrap_err().code, "not_a_directory");
        let _ = (MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC);
    }
}
