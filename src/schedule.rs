//! Delayed / scheduled power actions (Feature 3).
//!
//! * `delay_sec` (0..=31_536_000) is honoured for restart / shutdown / sleep / lock.
//! * Windows restart/shutdown: `shutdown /r|/s /t <delay_sec>` owns the timer,
//!   and the action is tracked in `AppState.scheduled` so telemetry and
//!   `power.status` show the live countdown.
//! * sleep / lock with delay > 0 run on an internal tokio timer (abortable).
//! * `power.cancel` aborts internal timers AND runs Windows `shutdown /a`.
//! * Every change is broadcast as `{"type":"scheduled_action","actions":[...]}`.

use std::sync::Arc;
use std::time::Duration;

use serde_json::{json, Value};

use crate::control::CmdError;
use crate::platform;
use crate::state::{now_unix, AppState, ScheduledEntry};

pub const MAX_DELAY_SEC: u64 = 31_536_000; // 1 year
/// `shutdown.exe /t` accepts up to 315,360,000 s (our max fits easily).
#[cfg_attr(not(windows), allow(dead_code))]
pub const WINDOWS_SHUTDOWN_MAX_T: u64 = 315_360_000;
/// Default safety window for restart/shutdown when `delay_sec` is omitted.
pub const DEFAULT_RESTART_DELAY_SEC: u64 = 30;

pub type PowerExec = Arc<dyn Fn(&str) -> Result<Value, CmdError> + Send + Sync + 'static>;

pub fn production_exec() -> PowerExec {
    Arc::new(|action: &str| platform::power(action))
}

/// Parse and validate `delay_sec` from a command message (omitted/null → default).
pub fn parse_delay_sec(msg: &Value, default_sec: u64) -> Result<u64, CmdError> {
    match msg.get("delay_sec") {
        None | Some(Value::Null) => Ok(default_sec),
        Some(v) => {
            let n = v.as_u64().ok_or_else(|| {
                CmdError::invalid("delay_sec 는 0 이상의 정수(초)여야 합니다.")
            })?;
            if n > MAX_DELAY_SEC {
                return Err(CmdError::invalid(format!(
                    "delay_sec 는 {MAX_DELAY_SEC}초(1년) 이하여야 합니다."
                )));
            }
            Ok(n)
        }
    }
}

pub fn parse_reason(msg: &Value) -> Option<String> {
    msg.get("reason")
        .and_then(Value::as_str)
        .map(|s| s.trim().chars().take(200).collect::<String>())
        .filter(|s| !s.is_empty())
}

fn default_delay_for(action: &str) -> u64 {
    match action {
        "restart" | "shutdown" => DEFAULT_RESTART_DELAY_SEC,
        _ => 0,
    }
}

/// Schedule a power action (`restart` | `shutdown` | `sleep` | `lock`).
pub async fn schedule_power(
    state: &Arc<AppState>,
    action: &str,
    delay_sec: Option<u64>,
    reason: Option<String>,
    exec: PowerExec,
) -> Result<Value, CmdError> {
    let delay = delay_sec.unwrap_or_else(|| default_delay_for(action));
    if delay > MAX_DELAY_SEC {
        return Err(CmdError::invalid(format!(
            "delay_sec 는 {MAX_DELAY_SEC}초(1년) 이하여야 합니다."
        )));
    }
    match action {
        "restart" | "shutdown" => {
            #[cfg(windows)]
            {
                if delay > WINDOWS_SHUTDOWN_MAX_T {
                    return Err(CmdError::invalid("delay_sec 가 너무 큽니다."));
                }
                // Replace any previous schedule (internal timers + pending shutdown.exe).
                let _ = cancel_all_entries(state);
                platform::power_delayed(action, delay, reason.as_deref())?;
                let id = state.next_schedule_id();
                let execute_at = now_unix() + delay as f64;
                state
                    .scheduled
                    .lock()
                    .unwrap_or_else(|p| p.into_inner())
                    .push(ScheduledEntry {
                        id: id.clone(),
                        action: action.to_string(),
                        delay_sec: delay,
                        execute_at_unix: execute_at,
                        reason: reason.clone(),
                        abort: None,
                        os_shutdown: true,
                    });
                state.broadcast_scheduled();
                Ok(json!({
                    "action": action,
                    "scheduled": true,
                    "id": id,
                    "delay_sec": delay,
                    "delay_seconds": delay,
                    "execute_at_unix": execute_at,
                    "reason": reason,
                }))
            }
            #[cfg(not(windows))]
            {
                let _ = (state, delay, reason, exec);
                Err(CmdError::unsupported("전원 제어는 Windows에서만 지원됩니다."))
            }
        }
        "sleep" | "lock" => {
            if delay == 0 {
                let action_owned = action.to_string();
                match tokio::task::spawn_blocking(move || exec(&action_owned)).await {
                    Ok(Ok(mut data)) => {
                        if let Some(obj) = data.as_object_mut() {
                            obj.insert("scheduled".into(), json!(false));
                            obj.insert("delay_sec".into(), json!(0));
                        }
                        Ok(data)
                    }
                    Ok(Err(e)) => Err(e),
                    Err(e) => Err(CmdError::new("error", format!("작업 실행 실패: {e}"))),
                }
            } else {
                schedule_internal(state.clone(), action, delay, reason, exec).await
            }
        }
        other => Err(CmdError::invalid(format!("알 수 없는 전원 동작: {other}"))),
    }
}

/// Internal timer (sleep / lock with delay). Abortable via `power.cancel`.
pub async fn schedule_internal(
    state: Arc<AppState>,
    action: &str,
    delay_sec: u64,
    reason: Option<String>,
    exec: PowerExec,
) -> Result<Value, CmdError> {
    if delay_sec > MAX_DELAY_SEC {
        return Err(CmdError::invalid(format!(
            "delay_sec 는 {MAX_DELAY_SEC}초(1년) 이하여야 합니다."
        )));
    }
    // Replace existing timers for the same action so they do not double-fire.
    {
        let mut list = state.scheduled.lock().unwrap_or_else(|p| p.into_inner());
        let mut keep = Vec::with_capacity(list.len());
        for entry in list.drain(..) {
            if !entry.os_shutdown && entry.action == action {
                if let Some(abort) = &entry.abort {
                    abort.abort();
                }
            } else {
                keep.push(entry);
            }
        }
        *list = keep;
    }

    let id = state.next_schedule_id();
    let execute_at = now_unix() + delay_sec as f64;
    let action_owned = action.to_string();
    let id_for_task = id.clone();
    let state_for_task = state.clone();
    let handle = tokio::spawn(async move {
        tokio::time::sleep(Duration::from_secs(delay_sec)).await;
        let a = action_owned.clone();
        let exec_for_task = exec.clone();
        let result = tokio::task::spawn_blocking(move || exec_for_task(&a)).await;
        {
            let mut list = state_for_task.scheduled.lock().unwrap_or_else(|p| p.into_inner());
            list.retain(|e| e.id != id_for_task);
        }
        let event = match result {
            Ok(Ok(data)) => json!({
                "type": "scheduled_executed", "id": id_for_task, "action": action_owned,
                "ok": true, "data": data
            }),
            Ok(Err(e)) => json!({
                "type": "scheduled_executed", "id": id_for_task, "action": action_owned,
                "ok": false, "code": e.code, "error": e.message
            }),
            Err(e) => json!({
                "type": "scheduled_executed", "id": id_for_task, "action": action_owned,
                "ok": false, "code": "error", "error": e.to_string()
            }),
        };
        let _ = state_for_task.tx.send(Arc::from(event.to_string()));
        state_for_task.broadcast_scheduled();
    });

    state
        .scheduled
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .push(ScheduledEntry {
            id: id.clone(),
            action: action.to_string(),
            delay_sec,
            execute_at_unix: execute_at,
            reason: reason.clone(),
            abort: Some(handle.abort_handle()),
            os_shutdown: false,
        });
    state.broadcast_scheduled();
    Ok(json!({
        "action": action,
        "scheduled": true,
        "id": id,
        "delay_sec": delay_sec,
        "delay_seconds": delay_sec,
        "execute_at_unix": execute_at,
        "reason": reason,
    }))
}

/// Abort every internal timer and remove all entries. Returns the removed entries.
pub fn cancel_all_entries(state: &AppState) -> Vec<ScheduledEntry> {
    let mut list = state.scheduled.lock().unwrap_or_else(|p| p.into_inner());
    let entries: Vec<ScheduledEntry> = list.drain(..).collect();
    for entry in &entries {
        if let Some(abort) = &entry.abort {
            abort.abort();
        }
    }
    entries
}

/// `power.cancel`: abort internal timers and Windows `shutdown /a`.
pub async fn cancel_power(state: &Arc<AppState>) -> Result<Value, CmdError> {
    let cancelled = cancel_all_entries(state);
    let ids: Vec<String> = cancelled.iter().map(|e| e.id.clone()).collect();
    let actions: Vec<String> = cancelled.iter().map(|e| e.action.clone()).collect();

    let mut os_cancelled = false;
    let mut os_error: Option<CmdError> = None;
    if cfg!(windows) {
        match platform::power("cancel") {
            Ok(_) => os_cancelled = true,
            Err(e) if e.code == "not_scheduled" => {}
            Err(e) => os_error = Some(e),
        }
    }
    state.broadcast_scheduled();

    if !cancelled.is_empty() || os_cancelled {
        Ok(json!({
            "action": "cancel",
            "cancelled": cancelled.len(),
            "ids": ids,
            "actions": actions,
            "os_cancelled": os_cancelled,
        }))
    } else if let Some(err) = os_error {
        Err(err)
    } else {
        Err(CmdError::new(
            "not_scheduled",
            "취소할 예약 종료·재시작이 없습니다.",
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    fn test_state() -> Arc<AppState> {
        Arc::new(AppState::new("123456".to_string()))
    }

    fn recording_exec() -> (PowerExec, Arc<Mutex<Vec<String>>>) {
        let calls = Arc::new(Mutex::new(Vec::new()));
        let calls2 = calls.clone();
        let exec: PowerExec = Arc::new(move |action: &str| {
            calls2.lock().unwrap().push(action.to_string());
            Ok(json!({ "action": action }))
        });
        (exec, calls)
    }

    #[test]
    fn parses_and_bounds_delay_sec() {
        assert_eq!(parse_delay_sec(&json!({}), 30).unwrap(), 30);
        assert_eq!(parse_delay_sec(&json!({"delay_sec": null}), 0).unwrap(), 0);
        assert_eq!(parse_delay_sec(&json!({"delay_sec": 10800}), 0).unwrap(), 10800);
        assert_eq!(parse_delay_sec(&json!({"delay_sec": 0}), 30).unwrap(), 0);
        assert_eq!(parse_delay_sec(&json!({"delay_sec": MAX_DELAY_SEC}), 0).unwrap(), MAX_DELAY_SEC);
        assert_eq!(parse_delay_sec(&json!({"delay_sec": MAX_DELAY_SEC + 1}), 0).unwrap_err().code, "invalid_value");
        assert_eq!(parse_delay_sec(&json!({"delay_sec": -5}), 0).unwrap_err().code, "invalid_value");
        assert_eq!(parse_delay_sec(&json!({"delay_sec": 1.5}), 0).unwrap_err().code, "invalid_value");
        assert_eq!(parse_delay_sec(&json!({"delay_sec": "10800"}), 0).unwrap_err().code, "invalid_value");
    }

    #[tokio::test]
    async fn delayed_sleep_fires_after_delay_and_broadcasts() {
        let state = test_state();
        let (exec, calls) = recording_exec();
        let mut rx = state.tx.subscribe();

        let result = schedule_power(&state, "sleep", Some(1), Some("테스트".into()), exec.clone())
            .await
            .unwrap();
        assert_eq!(result["scheduled"], true);
        assert_eq!(result["delay_sec"], 1);
        assert_eq!(result["reason"], "테스트");
        let id = result["id"].as_str().unwrap().to_string();

        // metadata visible immediately
        let snap = state.scheduled_snapshot();
        assert_eq!(snap.len(), 1);
        assert_eq!(snap[0]["action"], "sleep");
        assert!(snap[0]["remaining_sec"].as_u64().unwrap() <= 1);

        // scheduled_action broadcast went out
        let ev1 = tokio::time::timeout(Duration::from_secs(1), rx.recv()).await.unwrap().unwrap();
        let ev1: Value = serde_json::from_str(&ev1).unwrap();
        assert_eq!(ev1["type"], "scheduled_action");
        assert_eq!(ev1["actions"][0]["id"], id);

        // nothing executed yet
        assert!(calls.lock().unwrap().is_empty());

        // wait for execution (delay 1s)
        let mut executed = Value::Null;
        let deadline = tokio::time::Instant::now() + Duration::from_secs(4);
        while tokio::time::Instant::now() < deadline {
            if let Ok(Ok(msg)) = tokio::time::timeout(Duration::from_secs(1), rx.recv()).await {
                let v: Value = serde_json::from_str(&msg).unwrap();
                if v["type"] == "scheduled_executed" {
                    executed = v;
                    break;
                }
            }
        }
        assert_eq!(executed["type"], "scheduled_executed");
        assert_eq!(executed["id"], id);
        assert_eq!(executed["action"], "sleep");
        assert_eq!(executed["ok"], true);
        assert_eq!(calls.lock().unwrap().as_slice(), &["sleep".to_string()]);
        assert!(state.scheduled_snapshot().is_empty(), "entry removed after firing");
    }

    #[tokio::test]
    async fn cancel_aborts_pending_timer() {
        let state = test_state();
        let (exec, calls) = recording_exec();
        let result = schedule_power(&state, "lock", Some(30), None, exec.clone()).await.unwrap();
        assert_eq!(state.scheduled_snapshot().len(), 1);
        let cancel = cancel_power(&state).await.unwrap();
        assert_eq!(cancel["cancelled"], 1);
        assert_eq!(cancel["ids"][0], result["id"]);
        assert!(state.scheduled_snapshot().is_empty());
        tokio::time::sleep(Duration::from_millis(150)).await;
        assert!(calls.lock().unwrap().is_empty());
        // second cancel → nothing scheduled
        assert_eq!(cancel_power(&state).await.unwrap_err().code, "not_scheduled");
    }

    #[tokio::test]
    async fn immediate_sleep_runs_right_away() {
        let state = test_state();
        let (exec, calls) = recording_exec();
        let result = schedule_power(&state, "lock", Some(0), None, exec).await.unwrap();
        assert_eq!(result["action"], "lock");
        assert_eq!(result["delay_sec"], 0);
        assert_eq!(result["scheduled"], false);
        assert_eq!(calls.lock().unwrap().as_slice(), &["lock".to_string()]);
        assert!(state.scheduled_snapshot().is_empty());
    }

    #[tokio::test]
    async fn rescheduling_same_action_replaces_previous_timer() {
        let state = test_state();
        let (exec, _calls) = recording_exec();
        let a = schedule_power(&state, "sleep", Some(60), None, exec.clone()).await.unwrap();
        let b = schedule_power(&state, "sleep", Some(120), None, exec.clone()).await.unwrap();
        let snap = state.scheduled_snapshot();
        assert_eq!(snap.len(), 1);
        assert_ne!(a["id"], b["id"]);
        assert_eq!(snap[0]["id"], b["id"]);
        assert_eq!(snap[0]["delay_sec"], 120);
        cancel_all_entries(&state);
    }

    #[tokio::test]
    async fn omitted_delay_uses_default_per_action() {
        assert_eq!(default_delay_for("restart"), 30);
        assert_eq!(default_delay_for("shutdown"), 30);
        assert_eq!(default_delay_for("sleep"), 0);
        assert_eq!(default_delay_for("lock"), 0);
        // non-Windows restart/shutdown → unsupported immediately
        #[cfg(not(windows))]
        {
            let state = test_state();
            let (exec, _calls) = recording_exec();
            let err = schedule_power(&state, "restart", Some(10800), None, exec.clone()).await.unwrap_err();
            assert_eq!(err.code, "unsupported");
            assert!(err.message.contains("Windows"));
            let err = schedule_power(&state, "shutdown", None, None, exec).await.unwrap_err();
            assert_eq!(err.code, "unsupported");
        }
    }
}
