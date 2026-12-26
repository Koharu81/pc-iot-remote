//! Shared application state: PIN, broadcast channel for serialized events,
//! latest telemetry snapshot, client activity, the screen-viewer hub
//! (mpsc per viewer, capture loop parked at zero viewers) and scheduled power
//! actions.

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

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

/// Per-client-IP PIN failure tracking for internet-facing (tunnel) connections.
///
/// The key is the real client IP: `CF-Connecting-IP` (or the first
/// `X-Forwarded-For` entry) when the direct peer is a loopback proxy such as
/// `cloudflared`, otherwise the socket peer IP. This keeps a brute-force
/// client behind the tunnel locked out without locking out everyone else
/// (all tunnel connections arrive from 127.0.0.1).
pub struct AuthThrottle {
    max_failures: u32,
    window: Duration,
    lockout: Duration,
    entries: Mutex<HashMap<String, FailureRecord>>,
}

#[derive(Clone, Copy)]
struct FailureRecord {
    failures: u32,
    first_at: Instant,
    locked_until: Option<Instant>,
}

impl Default for AuthThrottle {
    fn default() -> Self {
        Self::new()
    }
}

impl AuthThrottle {
    pub const MAX_FAILURES: u32 = 5;
    pub const WINDOW: Duration = Duration::from_secs(600);
    pub const LOCKOUT: Duration = Duration::from_secs(300);

    pub fn new() -> Self {
        Self {
            max_failures: Self::MAX_FAILURES,
            window: Self::WINDOW,
            lockout: Self::LOCKOUT,
            entries: Mutex::new(HashMap::new()),
        }
    }

    /// Remaining lockout for `key`, or `None` when the client may try again.
    pub fn locked_for(&self, key: &str, now: Instant) -> Option<Duration> {
        let mut map = self.entries.lock().unwrap_or_else(|p| p.into_inner());
        let rec = map.get(key)?;
        if let Some(until) = rec.locked_until {
            if until > now {
                return Some(until - now);
            }
            // Lockout expired → fresh slate.
            map.remove(key);
            return None;
        }
        if now.duration_since(rec.first_at) > self.window {
            map.remove(key);
        }
        None
    }

    /// Record one wrong PIN; returns the failure count in the current window.
    /// Reaching `max_failures` locks this client key out for `lockout`.
    pub fn record_failure(&self, key: &str, now: Instant) -> u32 {
        let mut map = self.entries.lock().unwrap_or_else(|p| p.into_inner());
        if map.len() > 1024 {
            map.retain(|_, r| {
                r.locked_until.is_some_and(|u| u > now) || now.duration_since(r.first_at) <= self.window
            });
        }
        let rec = map.entry(key.to_string()).or_insert(FailureRecord {
            failures: 0,
            first_at: now,
            locked_until: None,
        });
        if rec.locked_until.is_none() && now.duration_since(rec.first_at) > self.window {
            rec.failures = 0;
            rec.first_at = now;
        }
        rec.failures = rec.failures.saturating_add(1);
        if rec.failures >= self.max_failures {
            rec.locked_until = Some(now + self.lockout);
        }
        rec.failures
    }

    pub fn record_success(&self, key: &str) {
        self.entries.lock().unwrap_or_else(|p| p.into_inner()).remove(key);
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
    /// Current Cloudflare Quick Tunnel URL (`https://*.trycloudflare.com`), if any.
    pub tunnel_url: Mutex<Option<String>>,
    /// Configured external URL (Named Tunnel / Tailscale / reverse proxy).
    pub public_url: Mutex<Option<String>>,
    /// True when the built-in fixed domain was explicitly turned off (`settings.set public_url ""`).
    pub public_url_cleared: AtomicBool,
    /// Whether a Quick Tunnel is enabled/requested for this run.
    pub tunnel_enabled: AtomicBool,
    /// Per-client-IP PIN lockout (internet-facing connections).
    pub auth_throttle: AuthThrottle,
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
            tunnel_url: Mutex::new(None),
            public_url: Mutex::new(None),
            public_url_cleared: AtomicBool::new(false),
            tunnel_enabled: AtomicBool::new(false),
            auth_throttle: AuthThrottle::new(),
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
            "tunnel": true,
        })
    }

    pub fn update_repo(&self) -> String {
        self.update_repo.lock().unwrap_or_else(|p| p.into_inner()).clone()
    }

    pub fn set_tunnel_url(&self, url: Option<String>) {
        *self.tunnel_url.lock().unwrap_or_else(|p| p.into_inner()) = url;
    }

    pub fn tunnel_url(&self) -> Option<String> {
        self.tunnel_url.lock().unwrap_or_else(|p| p.into_inner()).clone()
    }

    pub fn set_public_url(&self, url: Option<String>) {
        *self.public_url.lock().unwrap_or_else(|p| p.into_inner()) = url;
    }

    pub fn public_url(&self) -> Option<String> {
        self.public_url.lock().unwrap_or_else(|p| p.into_inner()).clone()
    }

    pub fn set_public_url_cleared(&self, cleared: bool) {
        self.public_url_cleared.store(cleared, Ordering::Relaxed);
    }

    pub fn public_url_cleared(&self) -> bool {
        self.public_url_cleared.load(Ordering::Relaxed)
    }

    /// Best external URL to hand to the phone: explicit public URL first, then Quick Tunnel.
    pub fn remote_url(&self) -> Option<String> {
        self.public_url().or_else(|| self.tunnel_url())
    }

    pub fn tunnel_enabled(&self) -> bool {
        self.tunnel_enabled.load(Ordering::Relaxed)
    }

    pub fn set_tunnel_enabled(&self, enabled: bool) {
        self.tunnel_enabled.store(enabled, Ordering::Relaxed);
    }

    /// Persist tunnel settings alongside update_repo in config.json.
    pub fn save_tunnel_config(&self) -> Result<(), crate::control::CmdError> {
        let cfg = update::ConfigFile {
            update_repo: Some(self.update_repo()),
            tunnel: self.tunnel_enabled(),
            public_url: self.public_url(),
            public_url_cleared: self.public_url_cleared(),
        };
        update::save_config(&self.config_path, &cfg)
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
