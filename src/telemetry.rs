//! Telemetry collector.
//!
//! Runs as a single background task. While no authenticated client is connected
//! it is parked on `Notify` (idle CPU ≈ 0). While clients are connected it
//! collects CPU / RAM / disk / network / uptime once per second, serializes the
//! snapshot once, and fans it out through the broadcast channel.
//!
//! `nvidia-smi` runs on a blocking thread at most every 2 s (cached), and the
//! Windows volume state at most every second, so the tick loop stays regular.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use sysinfo::{Disks, Networks, System};

use crate::gpu::{query_gpu, GpuInfo};
use crate::platform;
use crate::state::AppState;
use crate::{now_epoch, GPU_REFRESH_INTERVAL, TELEMETRY_INTERVAL};

type GpuSnapshot = (Option<GpuInfo>, Option<String>);
type VolumeSnapshot = (Option<Value>, Option<String>);

struct Slot<T> {
    inflight: AtomicBool,
    value: Mutex<T>,
}

impl<T> Slot<T> {
    fn new(initial: T) -> Self {
        Self { inflight: AtomicBool::new(false), value: Mutex::new(initial) }
    }
    fn snapshot(&self) -> T
    where
        T: Clone,
    {
        self.value.lock().unwrap_or_else(|p| p.into_inner()).clone()
    }
    fn store(&self, value: T) {
        *self.value.lock().unwrap_or_else(|p| p.into_inner()) = value;
    }
}

fn round1(v: f64) -> f64 {
    (v * 10.0).round() / 10.0
}

fn root_mount_point() -> String {
    #[cfg(windows)]
    {
        match std::env::var("SystemDrive") {
            Ok(drive) if !drive.is_empty() => format!("{}\\", drive.trim_end_matches('\\')),
            _ => "C:\\".to_string(),
        }
    }
    #[cfg(not(windows))]
    {
        "/".to_string()
    }
}

fn mount_matches(mount_point: &str, root: &str) -> bool {
    #[cfg(windows)]
    {
        let norm = |s: &str| {
            let s = s.trim_end_matches('\\').to_ascii_lowercase();
            s
        };
        norm(mount_point) == norm(root)
    }
    #[cfg(not(windows))]
    {
        mount_point == root
    }
}

/// Used / total bytes for the system drive. Falls back to the largest disk.
pub fn system_disk_usage(disks: &Disks) -> (u64, u64) {
    let root = root_mount_point();
    let picked = disks
        .iter()
        .find(|d| mount_matches(&d.mount_point().to_string_lossy(), &root))
        .or_else(|| disks.iter().max_by_key(|d| d.total_space()));
    match picked {
        Some(disk) => {
            let total = disk.total_space();
            let available = disk.available_space();
            (total.saturating_sub(available), total)
        }
        None => (0, 0),
    }
}

/// Build the telemetry JSON payload for one tick.
#[allow(clippy::too_many_arguments)]
pub fn build_snapshot(
    sys: &System,
    disks: &Disks,
    gpu: &GpuSnapshot,
    volume: &VolumeSnapshot,
    rx_bytes: u64,
    tx_bytes: u64,
    elapsed_secs: f64,
    hostname: &str,
    os_label: &str,
    scheduled: &[Value],
) -> Value {
    let elapsed = elapsed_secs.max(0.001);

    let cpu_percent = round1(sys.global_cpu_usage().clamp(0.0, 100.0) as f64);
    let cores = sys.cpus().len();
    let freq_mhz = sys.cpus().first().map(|c| c.frequency()).filter(|&f| f > 0);

    let used_ram = sys.used_memory();
    let total_ram = sys.total_memory();
    let ram_percent = if total_ram > 0 {
        round1(used_ram as f64 / total_ram as f64 * 100.0)
    } else {
        0.0
    };

    let (disk_used, disk_total) = system_disk_usage(disks);
    let disk_percent = if disk_total > 0 {
        round1(disk_used as f64 / disk_total as f64 * 100.0)
    } else {
        0.0
    };

    let up_kbps = round1(tx_bytes as f64 / elapsed / 1024.0);
    let down_kbps = round1(rx_bytes as f64 / elapsed / 1024.0);

    let uptime = System::uptime().unwrap_or(0);

    let (gpu_value, gpu_error) = match &gpu.0 {
        Some(info) => (info.to_json(), Value::Null),
        None => (
            Value::Null,
            gpu.1.clone().map(Value::String).unwrap_or(Value::Null),
        ),
    };
    let (volume_value, volume_error) = match &volume.0 {
        Some(state) => (state.clone(), Value::Null),
        None => (
            Value::Null,
            volume.1.clone().map(Value::String).unwrap_or(Value::Null),
        ),
    };

    json!({
        "type": "telemetry",
        "ts": now_epoch(),
        "hostname": hostname,
        "os": os_label,
        "cpu": { "percent": cpu_percent, "cores": cores, "freq_mhz": freq_mhz },
        "ram": { "percent": ram_percent, "used": used_ram, "total": total_ram },
        "disk": { "percent": disk_percent, "used": disk_used, "total": disk_total },
        "net": { "up_kbps": up_kbps, "down_kbps": down_kbps },
        "uptime": uptime,
        "gpu": gpu_value,
        "gpu_error": gpu_error,
        "volume": volume_value,
        "volume_error": volume_error,
        "scheduled": scheduled,
        "scheduled_count": scheduled.len(),
    })
}

fn initial_volume_slot() -> Slot<VolumeSnapshot> {
    if cfg!(windows) {
        Slot::new((None, None))
    } else {
        Slot::new((
            None,
            Some("볼륨 제어는 Windows에서만 지원됩니다.".to_string()),
        ))
    }
}

/// Collect telemetry forever, only while at least one client is connected.
fn init_collector() -> Option<(System, Networks, Disks)> {
    let sys = System::new().ok()?;
    let networks = Networks::new_with_refreshed_list().ok()?;
    let disks = Disks::new_with_refreshed_list().ok()?;
    Some((sys, networks, disks))
}

pub async fn collector_loop(state: Arc<AppState>) {
    let Some((mut sys, mut networks, mut disks)) = init_collector() else {
        eprintln!("텔레메트리 초기화 실패: 시스템 정보를 읽을 수 없습니다.");
        return;
    };

    let gpu: Arc<Slot<GpuSnapshot>> = Arc::new(Slot::new((
        None,
        Some("GPU 상태 확인 중".to_string()),
    )));
    let volume: Arc<Slot<VolumeSnapshot>> = Arc::new(initial_volume_slot());

    loop {
        // Park until a client authenticates (idle CPU ≈ 0%).
        while state.active_clients.load(Ordering::Acquire) == 0 {
            state.collector_notify.notified().await;
        }

        // Prime CPU and network counters so the first frames are meaningful.
        sys.refresh_cpu_usage();
        sys.refresh_memory();
        networks.refresh(true);
        let mut last_net_at = Instant::now();
        let mut last_gpu_check = Instant::now() - GPU_REFRESH_INTERVAL;
        let mut last_disk_refresh = Instant::now();

        while state.active_clients.load(Ordering::Acquire) > 0 {
            let tick = Instant::now();

            // --- GPU (blocking nvidia-smi, cached 2s) -------------------
            if !gpu.inflight.load(Ordering::Acquire)
                && tick.duration_since(last_gpu_check) >= GPU_REFRESH_INTERVAL
            {
                last_gpu_check = tick;
                gpu.inflight.store(true, Ordering::Release);
                let slot = gpu.clone();
                tokio::task::spawn_blocking(move || {
                    let result = query_gpu();
                    slot.store(result);
                    slot.inflight.store(false, Ordering::Release);
                });
            }

            // --- volume (Windows COM, cached 1s) ------------------------
            if cfg!(windows)
                && !volume.inflight.load(Ordering::Acquire)
            {
                volume.inflight.store(true, Ordering::Release);
                let slot = volume.clone();
                tokio::task::spawn_blocking(move || {
                    let result = match platform::volume_get() {
                        Ok(state) => (Some(state), None),
                        Err(err) => (None, Some(err.message)),
                    };
                    slot.store(result);
                    slot.inflight.store(false, Ordering::Release);
                });
            }

            // --- disk every 5s, cpu/ram/network every tick --------------
            if tick.duration_since(last_disk_refresh) >= Duration::from_secs(5) {
                disks.refresh(true);
                last_disk_refresh = tick;
            }
            sys.refresh_cpu_usage();
            sys.refresh_memory();
            networks.refresh(true);

            let now = Instant::now();
            let elapsed = now.duration_since(last_net_at).as_secs_f64();
            last_net_at = now;

            let mut rx_bytes = 0u64;
            let mut tx_bytes = 0u64;
            for (_, data) in networks.iter() {
                rx_bytes = rx_bytes.saturating_add(data.received());
                tx_bytes = tx_bytes.saturating_add(data.transmitted());
            }

            let gpu_snapshot = gpu.snapshot();
            let volume_snapshot = volume.snapshot();
            let scheduled = state.scheduled_snapshot();
            let snapshot = build_snapshot(
                &sys,
                &disks,
                &gpu_snapshot,
                &volume_snapshot,
                rx_bytes,
                tx_bytes,
                elapsed,
                &state.hostname,
                &state.os_label,
                &scheduled,
            );

            let serialized: Arc<str> = Arc::from(snapshot.to_string());
            let _ = state.latest.send(Some(serialized.clone()));
            let _ = state.tx.send(serialized);

            if let Some(remaining) = TELEMETRY_INTERVAL.checked_sub(tick.elapsed()) {
                tokio::time::sleep(remaining).await;
            }
        }
    }
}
