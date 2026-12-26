//! `proc.list` / `proc.kill` — process inspection and termination (Feature 4).

use serde_json::{json, Value};
use sysinfo::{ProcessesToUpdate, System};

use crate::control::CmdError;

fn new_system() -> Result<System, CmdError> {
    System::new().map_err(|e| CmdError::new("error", format!("시스템 정보 초기화 실패: {e}")))
}

const DEFAULT_LIMIT: usize = 50;
const MAX_LIMIT: usize = 500;

pub fn list(args: &Value) -> Result<Value, CmdError> {
    let filter = args
        .get("filter")
        .and_then(Value::as_str)
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty());
    let limit = args
        .get("limit")
        .and_then(Value::as_u64)
        .map(|n| (n as usize).clamp(1, MAX_LIMIT))
        .unwrap_or(DEFAULT_LIMIT);

    let mut sys = new_system()?;
    sys.refresh_processes(ProcessesToUpdate::All, true);
    sys.refresh_cpu_usage();

    let mut rows: Vec<Value> = Vec::new();
    for (pid, process) in sys.processes() {
        let name = process.name().to_string_lossy().to_string();
        if let Some(f) = &filter {
            if !name.to_ascii_lowercase().contains(f) {
                continue;
            }
        }
        rows.push(json!({
            "pid": pid.as_u32(),
            "name": name,
            "cpu": (process.cpu_usage() as f64 * 10.0).round() / 10.0,
            "mem_mb": (process.memory() as f64 / 1_048_576.0 * 10.0).round() / 10.0,
        }));
    }
    rows.sort_by(|a, b| {
        let ma = a["mem_mb"].as_f64().unwrap_or(0.0);
        let mb = b["mem_mb"].as_f64().unwrap_or(0.0);
        mb.partial_cmp(&ma).unwrap_or(std::cmp::Ordering::Equal)
    });
    let total_matched = rows.len();
    rows.truncate(limit);
    Ok(json!({
        "processes": rows,
        "count": rows.len(),
        "total_matched": total_matched,
        "truncated": total_matched > rows.len(),
    }))
}

pub fn kill(args: &Value) -> Result<Value, CmdError> {
    let pid = args.get("pid").and_then(Value::as_u64).map(|p| p as u32);
    let name = args
        .get("name")
        .and_then(Value::as_str)
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    if pid.is_none() && name.is_none() {
        return Err(CmdError::invalid("pid 또는 name 중 하나가 필요합니다."));
    }
    let self_pid = std::process::id();

    let mut sys = new_system()?;
    sys.refresh_processes(ProcessesToUpdate::All, true);

    let mut killed: Vec<Value> = Vec::new();
    let mut not_found: Vec<Value> = Vec::new();
    let mut refused: Vec<Value> = Vec::new();

    if let Some(target_pid) = pid {
        if target_pid == self_pid {
            return Err(CmdError::invalid("리모컨 서버 자신의 프로세스는 종료할 수 없습니다."));
        }
        match sys.process(sysinfo::Pid::from_u32(target_pid)) {
            Some(process) => {
                let pname = process.name().to_string_lossy().to_string();
                if process.kill() {
                    killed.push(json!({ "pid": target_pid, "name": pname }));
                } else {
                    refused.push(json!({ "pid": target_pid, "name": pname, "reason": "권한 부족 또는 이미 종료됨" }));
                }
            }
            None => not_found.push(json!({ "pid": target_pid })),
        }
    }
    if let Some(target_name) = name {
        let wanted = target_name.to_ascii_lowercase();
        let wanted_exe = wanted.trim_end_matches(".exe").to_string();
        let mut matched_any = false;
        for (p, process) in sys.processes() {
            let pname = process.name().to_string_lossy().to_string();
            let lower = pname.to_ascii_lowercase();
            let is_match = lower == wanted
                || lower.trim_end_matches(".exe") == wanted_exe
                || lower == format!("{wanted}.exe");
            if !is_match {
                continue;
            }
            matched_any = true;
            if p.as_u32() == self_pid {
                refused.push(json!({ "pid": p.as_u32(), "name": pname, "reason": "리모컨 서버 자신" }));
                continue;
            }
            if process.kill() {
                killed.push(json!({ "pid": p.as_u32(), "name": pname }));
            } else {
                refused.push(json!({ "pid": p.as_u32(), "name": pname, "reason": "권한 부족 또는 이미 종료됨" }));
            }
        }
        if !matched_any {
            not_found.push(json!({ "name": target_name }));
        }
    }

    if killed.is_empty() && !not_found.is_empty() {
        return Err(CmdError::new(
            "not_found",
            format!("해당 프로세스를 찾지 못했습니다: {}", not_found[0]),
        ));
    }
    Ok(json!({
        "killed": killed,
        "not_found": not_found,
        "refused": refused,
        "killed_count": killed.len(),
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lists_processes_with_filter_and_limit() {
        let all = list(&json!({ "limit": 500 })).unwrap();
        assert!(all["count"].as_u64().unwrap() >= 1);
        let first = &all["processes"][0];
        assert!(first["pid"].as_u64().unwrap() > 0);
        assert!(!first["name"].as_str().unwrap().is_empty());
        assert!(first["mem_mb"].as_f64().unwrap() >= 0.0);

        let filtered = list(&json!({ "filter": "definitely-no-such-process-xyz" })).unwrap();
        assert_eq!(filtered["count"], 0);

        let one = list(&json!({ "filter": "sh", "limit": 1 })).unwrap();
        assert!(one["count"].as_u64().unwrap() <= 1);
    }

    #[test]
    fn validates_kill_arguments() {
        assert_eq!(kill(&json!({})).unwrap_err().code, "invalid_value");
        assert_eq!(kill(&json!({ "pid": std::process::id() })).unwrap_err().code, "invalid_value");
        assert_eq!(
            kill(&json!({ "pid": 4_000_000 })).unwrap_err().code,
            "not_found"
        );
        assert_eq!(
            kill(&json!({ "name": "definitely-no-such-process-xyz" })).unwrap_err().code,
            "not_found"
        );
    }

    #[cfg(unix)]
    #[test]
    fn kills_a_spawned_sleep_process() {
        let child = std::process::Command::new("sleep").arg("30").spawn().unwrap();
        let pid = child.id();
        // give the OS a moment to register the process
        std::thread::sleep(std::time::Duration::from_millis(100));
        let result = kill(&json!({ "pid": pid })).unwrap();
        assert_eq!(result["killed_count"], 1);
        let mut child = child;
        let _ = child.wait();
    }
}
