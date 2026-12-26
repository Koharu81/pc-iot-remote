//! Shared application state: PIN, broadcast channel for serialized events,
//! latest telemetry snapshot, client activity, the screen-viewer hub
//! (mpsc per viewer, capture loop parked at zero viewers) and scheduled power
//! actions.

use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};
use sysinfo::System;
use tokio::sync::{broadcast, mpsc, watch, Notify};

use crate::screen::{ScreenConfig, ScreenFrame};
use crate::update;

pub fn now_unix() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0)
}

pub struct Viewer {
    pub id: u64,
    pub tx: mpsc::Sender<Arc<ScreenFrame>>,
    /// Per-connection stream settings. One viewer changing quality / monitor / fps
    /// must never re-configure or break another active viewer.
    pub config: ScreenConfig,
}

/// Viewers that share the exact same stream settings (captured once per group).
pub struct ViewerGroup {
    pub config: ScreenConfig,
    pub senders: Vec<mpsc::Sender<Arc<ScreenFrame>>>,
}

/// Registry of connections currently receiving screen frames. Each viewer owns
/// its own `ScreenConfig`; the capture loop groups identical configs so every
/// viewer gets the settings it asked for without affecting the others.
pub struct ScreenHub {
    viewers: Mutex<Vec<Viewer>>,
    pub notify: Notify,
}

impl Default for ScreenHub {
    fn default() -> Self {
        Self::new()
    }
}

impl ScreenHub {
    pub fn new() -> Self {
        Self {
            viewers: Mutex::new(Vec::new()),
            notify: Notify::new(),
        }
    }

    /// Register (or replace) a viewer with its own stream settings. Wakes the
    /// parked capture loop when the hub transitions from zero to one viewer.
    #[cfg_attr(not(windows), allow(dead_code))]
    pub fn add_viewer(&self, id: u64, tx: mpsc::Sender<Arc<ScreenFrame>>, config: ScreenConfig) {
        let mut list = self.viewers.lock().unwrap_or_else(|p| p.into_inner());
        list.retain(|v| v.id != id);
        let first = list.is_empty();
        list.push(Viewer { id, tx, config });
        drop(list);
        if first {
            self.notify.notify_one();
        }
    }

    /// Update one connection's stream settings without touching any other viewer.
    /// Returns false when `id` is no longer registered.
    pub fn update_viewer_config(&self, id: u64, config: ScreenConfig) -> bool {
        let mut list = self.viewers.lock().unwrap_or_else(|p| p.into_inner());
        match list.iter_mut().find(|v| v.id == id) {
            Some(v) => {
                v.config = config;
                true
            }
            None => false,
        }
    }

    pub fn remove_viewer(&self, id: u64) {
        let mut list = self.viewers.lock().unwrap_or_else(|p| p.into_inner());
        list.retain(|v| v.id != id);
    }

    pub fn viewer_count(&self) -> usize {
        self.viewers.lock().unwrap_or_else(|p| p.into_inner()).len()
    }

    /// Snapshot of viewers grouped by identical stream config (insertion order kept).
    pub fn viewer_groups(&self) -> Vec<ViewerGroup> {
        let list = self.viewers.lock().unwrap_or_else(|p| p.into_inner());
        let mut groups: Vec<ViewerGroup> = Vec::new();
        for v in list.iter() {
            if let Some(group) = groups.iter_mut().find(|g| g.config == v.config) {
                group.senders.push(v.tx.clone());
            } else {
                groups.push(ViewerGroup {
                    config: v.config.clone(),
                    senders: vec![v.tx.clone()],
                });
            }
        }
        groups
    }

    /// Fan one frame out to the senders of one config group without cloning the
    /// JPEG bytes. Slow viewers (full channel) skip the frame instead of building
    /// backlog; a closed channel is simply skipped (the connection removes itself).
    pub fn broadcast_group(&self, senders: &[mpsc::Sender<Arc<ScreenFrame>>], frame: &Arc<ScreenFrame>) -> usize {
        let mut delivered = 0usize;
        for tx in senders {
            match tx.try_send(frame.clone()) {
                Ok(()) => delivered += 1,
                Err(mpsc::error::TrySendError::Full(_)) => {}
                Err(mpsc::error::TrySendError::Closed(_)) => {}
            }
        }
        delivered
    }
}

pub struct ScheduledEntry {
    pub id: String,
    pub action: String,
    pub delay_sec: u64,
    pub execute_at_unix: f64,
    pub reason: Option<String>,
    /// Abort handle for internal timers (`power.sleep` / `power.lock` with delay).
    pub abort: Option<tokio::task::AbortHandle>,
    /// True when Windows `shutdown.exe` owns the timer (restart / shutdown).
    pub os_shutdown: bool,
}

impl ScheduledEntry {
    pub fn to_json(&self, now: f64) -> Value {
        let remaining = (self.execute_at_unix - now).max(0.0).ceil() as u64;
        json!({
            "id": self.id,
            "action": self.action,
            "delay_sec": self.delay_sec,
            "execute_at_unix": self.execute_at_unix,
            "remaining_sec": remaining,
            "reason": self.reason,
            "os_shutdown": self.os_shutdown,
        })
    }
}

pub struct AppState {
    pub pin: String,
    pub hostname: String,
    pub os_label: String,
    /// JSON event strings (telemetry ticks, `scheduled_action`, `screen_error`)
    /// fanned out to every authenticated client.
    pub tx: broadcast::Sender<Arc<str>>,
    /// Most recent telemetry JSON, sent immediately to a freshly authed client.
    pub latest: watch::Sender<Option<Arc<str>>>,
    pub active_clients: AtomicUsize,
    pub collector_notify: Notify,
    pub screen: ScreenHub,
    pub scheduled: Mutex<Vec<ScheduledEntry>>,
    schedule_seq: AtomicU64,
    pub update_repo: Mutex<String>,
    pub config_path: PathBuf,
    /// Notified when the server should exit gracefully (after `update.apply`).
    pub shutdown: Notify,
}

impl AppState {
    pub fn new(pin: String) -> Self {
        let (tx, _rx) = broadcast::channel(16);
        let (latest, _rx) = watch::channel(None);
        let hostname = System::host_name()
            .ok()
            .filter(|h| !h.is_empty())
            .unwrap_or_else(|| "PC".to_string());
        let os_label = System::long_os_version()
            .ok()
            .or_else(|| System::os_version().ok())
            .unwrap_or_else(|| std::env::consts::OS.to_string());
        let config_path = update::config_path();
        let repo = update::load_update_repo(&config_path)
            .unwrap_or_else(|| update::DEFAULT_UPDATE_REPO.to_string());

        Self {
            pin,
            hostname,
            os_label,
            tx,
            latest,
            active_clients: AtomicUsize::new(0),
            collector_notify: Notify::new(),
            screen: ScreenHub::new(),
            scheduled: Mutex::new(Vec::new()),
            schedule_seq: AtomicU64::new(1),
            update_repo: Mutex::new(repo),
            config_path,
            shutdown: Notify::new(),
        }
    }

    pub fn features() -> Value {
        let windows = cfg!(windows);
        json!({
            "volume": windows,
            "media": windows,
            "power": windows,
            "clipboard": windows,
            "screen": windows,
            "input": windows,
            "shell": true,
            "fs": true,
            "proc": true,
            "launch": true,
            "update_check": true,
            "update_apply": windows,
            "schedule": windows,
        })
    }

    pub fn update_repo(&self) -> String {
        self.update_repo.lock().unwrap_or_else(|p| p.into_inner()).clone()
    }

    pub fn set_update_repo(&self, repo: &str) -> Result<(), crate::control::CmdError> {
        update::save_update_repo(&self.config_path, repo)?;
        *self.update_repo.lock().unwrap_or_else(|p| p.into_inner()) = repo.trim().to_string();
        Ok(())
    }

    pub fn next_schedule_id(&self) -> String {
        let seq = self.schedule_seq.fetch_add(1, Ordering::Relaxed);
        format!("{}-{}", now_unix() as u64, seq)
    }

    /// Active scheduled actions as JSON (for telemetry + `scheduled_action` events).
    pub fn scheduled_snapshot(&self) -> Vec<Value> {
        let now = now_unix();
        let list = self.scheduled.lock().unwrap_or_else(|p| p.into_inner());
        list.iter().map(|entry| entry.to_json(now)).collect()
    }

    /// Broadcast the current scheduled-action list to all connected clients.
    pub fn broadcast_scheduled(&self) {
        let payload = json!({
            "type": "scheduled_action",
            "actions": self.scheduled_snapshot(),
        })
        .to_string();
        let _ = self.tx.send(Arc::from(payload));
    }

}
