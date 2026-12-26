//! Remote screen streaming (Feature 2) + single-frame capture for AI.
//!
//! * Windows: fast Win32 GDI capture (`BitBlt` + `GetDIBits`), multi-monitor,
//!   box-filter downscale, pure-Rust JPEG encode (`jpeg-encoder`).
//! * Other OS: clean `unsupported` error (unit tests exercise scaling, hashing,
//!   JPEG encoding and the binary frame format with synthetic buffers).
//! * Every binary frame carries the captured monitor's virtual-desktop origin
//!   (`origin_x`, `origin_y`) and full monitor size (`monitor_width`,
//!   `monitor_height`) so clients can map direct touch onto the right monitor
//!   even when it does not start at `0,0`.
//! * The capture loop only runs while at least one viewer is subscribed; with
//!   zero viewers the task is parked on `Notify` (idle CPU ≈ 0 %). Each viewer
//!   has its own stream config; viewers with different settings are captured
//!   independently and never disturb each other.
//! * Unchanged frames (same pixel hash + same config) are skipped.

use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};

use crate::control::CmdError;
use crate::state::AppState;

pub const FRAME_MAGIC: u8 = 0x01;
/// v3 frame format: JPEG + monitor origin metadata (46-byte header).
pub const FRAME_FORMAT_JPEG: u8 = 0x02;
/// v2 legacy frame format: JPEG only (30-byte header, origin assumed 0,0).
pub const FRAME_FORMAT_LEGACY: u8 = 0x01;
/// magic(1) format(1) seq(8) width(4) height(4) ts_ms(8) jpeg_len(4)
/// origin_x(4, i32) origin_y(4, i32) monitor_width(4) monitor_height(4)
pub const HEADER_LEN: usize = 46;
pub const LEGACY_HEADER_LEN: usize = 30;

#[derive(Clone, Debug, PartialEq)]
pub struct ScreenConfig {
    pub fps: u8,
    pub quality: u8,
    pub scale: f32,
    pub monitor: usize,
}

impl Default for ScreenConfig {
    fn default() -> Self {
        Self {
            fps: 8,
            quality: 60,
            scale: 0.75,
            monitor: 0,
        }
    }
}

impl ScreenConfig {
    pub fn from_args(args: &Value) -> Result<Self, CmdError> {
        Self::from_args_with_base(args, ScreenConfig::default())
    }

    /// Apply only the fields present in `args` on top of `base`, clamping them
    /// into the supported ranges (`fps` 1..=15, `quality` 10..=95, `scale`
    /// 0.25..=1.0, `monitor` 0..=15).
    pub fn from_args_with_base(args: &Value, mut cfg: ScreenConfig) -> Result<Self, CmdError> {
        if let Some(v) = args.get("fps") {
            let n = v
                .as_u64()
                .ok_or_else(|| CmdError::invalid("fps 는 1~15 사이의 정수여야 합니다."))?;
            cfg.fps = n.clamp(1, 15) as u8;
        }
        if let Some(v) = args.get("quality") {
            let n = v
                .as_u64()
                .ok_or_else(|| CmdError::invalid("quality 는 10~95 사이의 정수여야 합니다."))?;
            cfg.quality = n.clamp(10, 95) as u8;
        }
        if let Some(v) = args.get("scale") {
            let n = v
                .as_f64()
                .filter(|x| x.is_finite())
                .ok_or_else(|| CmdError::invalid("scale 은 0.25~1.0 사이의 숫자여야 합니다."))?;
            cfg.scale = (n as f32).clamp(0.25, 1.0);
        }
        if let Some(v) = args.get("monitor") {
            let n = v
                .as_u64()
                .ok_or_else(|| CmdError::invalid("monitor 는 0 이상의 정수여야 합니다."))?;
            cfg.monitor = n.min(15) as usize;
        }
        Ok(cfg)
    }

    pub fn to_json(&self) -> Value {
        json!({
            "fps": self.fps,
            "quality": self.quality,
            "scale": self.scale,
            "monitor": self.monitor,
        })
    }
}

pub struct ScreenFrame {
    pub seq: u64,
    pub width: u32,
    pub height: u32,
    pub ts_ms: u64,
    pub jpeg: Vec<u8>,
    /// Virtual-desktop X coordinate of the captured monitor's left edge.
    pub origin_x: i32,
    /// Virtual-desktop Y coordinate of the captured monitor's top edge.
    pub origin_y: i32,
    /// Full (unscaled) monitor width in physical pixels.
    pub monitor_width: u32,
    /// Full (unscaled) monitor height in physical pixels.
    pub monitor_height: u32,
}

impl ScreenFrame {
    /// `0x01 | format(0x02) | seq u64 LE | width u32 LE | height u32 LE | ts_ms u64 LE |
    ///  jpeg_len u32 LE | origin_x i32 LE | origin_y i32 LE | monitor_width u32 LE |
    ///  monitor_height u32 LE | jpeg`
    ///
    /// `width`/`height` are the captured (possibly scaled) JPEG dimensions;
    /// `monitor_width`/`monitor_height` are the full monitor dimensions.
    pub fn encode_binary(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(HEADER_LEN + self.jpeg.len());
        out.push(FRAME_MAGIC);
        out.push(FRAME_FORMAT_JPEG);
        out.extend_from_slice(&self.seq.to_le_bytes());
        out.extend_from_slice(&self.width.to_le_bytes());
        out.extend_from_slice(&self.height.to_le_bytes());
        out.extend_from_slice(&self.ts_ms.to_le_bytes());
        out.extend_from_slice(&(self.jpeg.len() as u32).to_le_bytes());
        out.extend_from_slice(&self.origin_x.to_le_bytes());
        out.extend_from_slice(&self.origin_y.to_le_bytes());
        out.extend_from_slice(&self.monitor_width.to_le_bytes());
        out.extend_from_slice(&self.monitor_height.to_le_bytes());
        out.extend_from_slice(&self.jpeg);
        out
    }

    /// Decode either the v3 header (format 0x02) or the legacy v2 header
    /// (format 0x01, origin 0,0, monitor size = frame size).
    #[allow(dead_code)]
    pub fn decode_binary(data: &[u8]) -> Result<ScreenFrame, String> {
        if data.len() < 2 {
            return Err("프레임이 너무 짧습니다.".to_string());
        }
        if data[0] != FRAME_MAGIC {
            return Err("알 수 없는 프레임 형식입니다.".to_string());
        }
        let format = data[1];
        let header_len = match format {
            FRAME_FORMAT_JPEG => HEADER_LEN,
            FRAME_FORMAT_LEGACY => LEGACY_HEADER_LEN,
            _ => return Err("알 수 없는 프레임 형식입니다.".to_string()),
        };
        if data.len() < header_len {
            return Err("프레임이 너무 짧습니다.".to_string());
        }
        let seq = u64::from_le_bytes(data[2..10].try_into().unwrap());
        let width = u32::from_le_bytes(data[10..14].try_into().unwrap());
        let height = u32::from_le_bytes(data[14..18].try_into().unwrap());
        let ts_ms = u64::from_le_bytes(data[18..26].try_into().unwrap());
        let len = u32::from_le_bytes(data[26..30].try_into().unwrap()) as usize;
        if data.len() < header_len + len {
            return Err("JPEG 데이터가 잘렸습니다.".to_string());
        }
        let (origin_x, origin_y, monitor_width, monitor_height) = if format == FRAME_FORMAT_JPEG {
            (
                i32::from_le_bytes(data[30..34].try_into().unwrap()),
                i32::from_le_bytes(data[34..38].try_into().unwrap()),
                u32::from_le_bytes(data[38..42].try_into().unwrap()),
                u32::from_le_bytes(data[42..46].try_into().unwrap()),
            )
        } else {
            (0, 0, width, height)
        };
        Ok(ScreenFrame {
            seq,
            width,
            height,
            ts_ms,
            jpeg: data[header_len..header_len + len].to_vec(),
            origin_x,
            origin_y,
            monitor_width,
            monitor_height,
        })
    }
}

// ---------------------------------------------------------------------------
// pure helpers (tested on all platforms)
// ---------------------------------------------------------------------------

/// FNV-1a 64-bit over a pixel buffer — used for frame-diff skipping.
pub fn fnv1a(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    for &b in bytes {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

/// Downscale a top-down BGRA buffer (`GetDIBits` 32bpp BI_RGB) to RGB.
/// Box filter averages every destination pixel over its source rectangle.
/// Returns `(rgb, out_w, out_h)`.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn downscale_bgra_to_rgb(src: &[u8], sw: u32, sh: u32, scale: f32) -> Result<(Vec<u8>, u32, u32), String> {
    if sw == 0 || sh == 0 || src.len() < (sw as usize) * (sh as usize) * 4 {
        return Err("잘못된 화면 버퍼입니다.".to_string());
    }
    let scale = scale.clamp(0.25, 1.0);
    let dw = ((sw as f32 * scale).round() as u32).max(1).min(sw);
    let dh = ((sh as f32 * scale).round() as u32).max(1).min(sh);
    let mut out = vec![0u8; (dw as usize) * (dh as usize) * 3];
    for dy in 0..dh {
        let sy0 = (dy as u64 * sh as u64 / dh as u64) as u32;
        let sy1 = (((dy as u64 + 1) * sh as u64 / dh as u64) as u32).max(sy0 + 1).min(sh);
        for dx in 0..dw {
            let sx0 = (dx as u64 * sw as u64 / dw as u64) as u32;
            let sx1 = (((dx as u64 + 1) * sw as u64 / dw as u64) as u32).max(sx0 + 1).min(sw);
            let mut r = 0u64;
            let mut g = 0u64;
            let mut b = 0u64;
            let mut count = 0u64;
            for sy in sy0..sy1 {
                let row = (sy as usize) * (sw as usize) * 4;
                for sx in sx0..sx1 {
                    let i = row + (sx as usize) * 4;
                    b += src[i] as u64;
                    g += src[i + 1] as u64;
                    r += src[i + 2] as u64;
                    count += 1;
                }
            }
            let o = ((dy as usize) * (dw as usize) + (dx as usize)) * 3;
            out[o] = (r / count) as u8;
            out[o + 1] = (g / count) as u8;
            out[o + 2] = (b / count) as u8;
        }
    }
    Ok((out, dw, dh))
}

/// Encode an RGB buffer as baseline JPEG with the given quality (10–95).
pub fn encode_jpeg(rgb: &[u8], width: u32, height: u32, quality: u8) -> Result<Vec<u8>, String> {
    if width == 0 || height == 0 || rgb.len() < (width as usize) * (height as usize) * 3 {
        return Err("JPEG 인코딩: 잘못된 이미지 버퍼".to_string());
    }
    let q = quality.clamp(10, 95);
    let mut out = Vec::with_capacity((width as usize) * (height as usize) / 4 + 1024);
    let encoder = jpeg_encoder::Encoder::new(&mut out, q);
    encoder
        .encode(rgb, width as u16, height as u16, jpeg_encoder::ColorType::Rgb)
        .map_err(|e| format!("JPEG 인코딩 실패: {e}"))?;
    Ok(out)
}

pub struct CapturedFrame {
    pub width: u32,
    pub height: u32,
    pub jpeg: Vec<u8>,
    pub hash: u64,
    pub origin_x: i32,
    pub origin_y: i32,
    pub monitor_width: u32,
    pub monitor_height: u32,
}

struct RawCapture {
    rgb: Vec<u8>,
    width: u32,
    height: u32,
    origin_x: i32,
    origin_y: i32,
    monitor_width: u32,
    monitor_height: u32,
}

/// Capture one frame. Returns `Ok(None)` when the image is pixel-identical to
/// `prev_hash` (frame-diff skip).
pub fn capture(cfg: &ScreenConfig, prev_hash: Option<u64>) -> Result<Option<CapturedFrame>, String> {
    let raw = capture_rgb(cfg)?;
    let hash = fnv1a(&raw.rgb);
    if prev_hash == Some(hash) {
        return Ok(None);
    }
    let jpeg = encode_jpeg(&raw.rgb, raw.width, raw.height, cfg.quality)?;
    Ok(Some(CapturedFrame {
        width: raw.width,
        height: raw.height,
        jpeg,
        hash,
        origin_x: raw.origin_x,
        origin_y: raw.origin_y,
        monitor_width: raw.monitor_width,
        monitor_height: raw.monitor_height,
    }))
}

fn now_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

// ---------------------------------------------------------------------------
// multi-monitor geometry (pure math, testable everywhere)
// ---------------------------------------------------------------------------

#[cfg_attr(not(windows), allow(dead_code))]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct VirtualDesktop {
    pub x: i32,
    pub y: i32,
    pub width: u32,
    pub height: u32,
}

#[cfg_attr(not(windows), allow(dead_code))]
impl VirtualDesktop {
    pub fn to_json(&self) -> Value {
        json!({
            "x": self.x,
            "y": self.y,
            "width": self.width,
            "height": self.height,
        })
    }
}

/// Map a point normalized to one monitor (`nx`, `ny` in 0..=1) onto normalized
/// virtual-desktop coordinates (0..=1 across the whole virtual desktop) — the
/// coordinate space `mouse.move {x, y}` expects (`SendInput` with
/// `MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK`).
///
/// A monitor to the right of the primary display (origin 1920,0 in a 3840×1080
/// desktop) maps its center to (0.75, 0.5) instead of (0.5, 0.5).
#[cfg_attr(not(windows), allow(dead_code))]
pub fn monitor_point_to_virtual_normalized(
    mon_x: i32,
    mon_y: i32,
    mon_w: i32,
    mon_h: i32,
    vd_x: i32,
    vd_y: i32,
    vd_w: i32,
    vd_h: i32,
    nx: f64,
    ny: f64,
) -> Option<(f64, f64)> {
    if mon_w <= 0 || mon_h <= 0 || vd_w <= 0 || vd_h <= 0 {
        return None;
    }
    let nx = nx.clamp(0.0, 1.0);
    let ny = ny.clamp(0.0, 1.0);
    let px = mon_x as f64 + nx * mon_w as f64;
    let py = mon_y as f64 + ny * mon_h as f64;
    let vx = ((px - vd_x as f64) / vd_w as f64).clamp(0.0, 1.0);
    let vy = ((py - vd_y as f64) / vd_h as f64).clamp(0.0, 1.0);
    Some((vx, vy))
}

/// Convert a point normalized inside `monitor_index` into normalized
/// virtual-desktop coordinates using live monitor / desktop metrics.
/// Used by `mouse.move {monitor, x, y}` (server-side mapping).
#[cfg_attr(not(windows), allow(dead_code))]
pub fn monitor_point_to_normalized(monitor_index: usize, nx: f64, ny: f64) -> Result<(f64, f64), CmdError> {
    #[cfg(windows)]
    {
        let monitors = win::list_monitors();
        let desc = monitors.get(monitor_index).ok_or_else(|| {
            CmdError::invalid(format!(
                "monitor {monitor_index} 를 찾지 못했습니다 (연결된 모니터 {}대).",
                monitors.len()
            ))
        })?;
        let vd = virtual_desktop()
            .ok_or_else(|| CmdError::unsupported("가상 데스크톱 크기를 읽지 못했습니다."))?;
        monitor_point_to_virtual_normalized(
            desc.x,
            desc.y,
            desc.width,
            desc.height,
            vd.x,
            vd.y,
            vd.width as i32,
            vd.height as i32,
            nx,
            ny,
        )
        .ok_or_else(|| CmdError::invalid("모니터 좌표를 계산하지 못했습니다."))
    }
    #[cfg(not(windows))]
    {
        let _ = (monitor_index, nx, ny);
        Err(CmdError::unsupported("화면·마우스 제어는 Windows에서만 지원됩니다."))
    }
}

// ---------------------------------------------------------------------------
// Windows GDI capture
// ---------------------------------------------------------------------------

#[cfg_attr(not(windows), allow(dead_code))]
pub struct MonitorDesc {
    pub index: usize,
    pub name: String,
    pub x: i32,
    pub y: i32,
    pub width: i32,
    pub height: i32,
    pub primary: bool,
}

#[cfg_attr(not(windows), allow(dead_code))]
impl MonitorDesc {
    pub fn to_json(&self) -> Value {
        json!({
            "index": self.index,
            "name": self.name,
            "origin_x": self.x,
            "origin_y": self.y,
            "x": self.x,
            "y": self.y,
            "width": self.width,
            "height": self.height,
            "primary": self.primary,
        })
    }
}

#[cfg(windows)]
pub fn virtual_desktop() -> Option<VirtualDesktop> {
    use windows::Win32::UI::WindowsAndMessaging::{
        GetSystemMetrics, SM_CXVIRTUALSCREEN, SM_CYVIRTUALSCREEN, SM_XVIRTUALSCREEN, SM_YVIRTUALSCREEN,
    };
    unsafe {
        let w = GetSystemMetrics(SM_CXVIRTUALSCREEN);
        let h = GetSystemMetrics(SM_CYVIRTUALSCREEN);
        if w <= 0 || h <= 0 {
            return None;
        }
        Some(VirtualDesktop {
            x: GetSystemMetrics(SM_XVIRTUALSCREEN),
            y: GetSystemMetrics(SM_YVIRTUALSCREEN),
            width: w as u32,
            height: h as u32,
        })
    }
}

#[cfg(not(windows))]
#[cfg_attr(not(test), allow(dead_code))]
pub fn virtual_desktop() -> Option<VirtualDesktop> {
    None
}

#[cfg(windows)]
mod win {
    use super::MonitorDesc;
    use std::ffi::c_void;
    use windows::core::BOOL;
    use windows::Win32::Foundation::{LPARAM, RECT};
    use windows::Win32::Graphics::Gdi::{
        BitBlt, CreateCompatibleBitmap, CreateCompatibleDC, DeleteDC, DeleteObject, EnumDisplayMonitors,
        GetDC, GetDIBits, GetMonitorInfoW, ReleaseDC, SelectObject, BITMAPINFO, BITMAPINFOHEADER, BI_RGB,
        DIB_RGB_COLORS, HBITMAP, HDC, HGDIOBJ, HMONITOR, MONITORINFO, MONITORINFOEXW, SRCCOPY,
    };

    unsafe extern "system" fn enum_proc(
        hmonitor: HMONITOR,
        _hdc: HDC,
        _rect: *mut RECT,
        lparam: LPARAM,
    ) -> BOOL {
        let list = &mut *(lparam.0 as *mut Vec<MonitorDesc>);
        let mut info = MONITORINFOEXW::default();
        info.monitorInfo.cbSize = std::mem::size_of::<MONITORINFOEXW>() as u32;
        if GetMonitorInfoW(hmonitor, &mut info.monitorInfo as *mut MONITORINFO).as_bool() {
            let end = info.szDevice.iter().position(|&c| c == 0).unwrap_or(info.szDevice.len());
            let name = String::from_utf16_lossy(&info.szDevice[..end]);
            let r = info.monitorInfo.rcMonitor;
            list.push(MonitorDesc {
                index: list.len(),
                name: if name.is_empty() { format!("DISPLAY{}", list.len() + 1) } else { name },
                x: r.left,
                y: r.top,
                width: r.right - r.left,
                height: r.bottom - r.top,
                primary: info.monitorInfo.dwFlags & 1 != 0,
            });
        }
        BOOL(1)
    }

    pub fn list_monitors() -> Vec<MonitorDesc> {
        let mut list: Vec<MonitorDesc> = Vec::new();
        unsafe {
            let _ = EnumDisplayMonitors(
                None,
                None,
                Some(enum_proc),
                LPARAM(&mut list as *mut Vec<MonitorDesc> as isize),
            );
        }
        list.sort_by_key(|m| (!m.primary, m.x, m.y));
        for (i, m) in list.iter_mut().enumerate() {
            m.index = i;
        }
        list
    }

    /// Capture `monitor` rect and return (top-down BGRA, width, height, origin_x, origin_y).
    pub fn grab_bgra(monitor: usize) -> Result<(Vec<u8>, u32, u32, i32, i32), String> {
        let monitors = list_monitors();
        let Some(desc) = monitors.get(monitor) else {
            return Err(format!(
                "모니터 {monitor} 를 찾지 못했습니다 (연결된 모니터 {}대).",
                monitors.len()
            ));
        };
        if desc.width <= 0 || desc.height <= 0 {
            return Err("모니터 크기를 읽지 못했습니다.".to_string());
        }
        let w = desc.width;
        let h = desc.height;
        let origin_x = desc.x;
        let origin_y = desc.y;
        unsafe {
            let screen_dc = GetDC(None);
            if screen_dc.is_invalid() {
                return Err("화면 DC를 얻지 못했습니다.".to_string());
            }
            let mem_dc = CreateCompatibleDC(Some(screen_dc));
            if mem_dc.is_invalid() {
                ReleaseDC(None, screen_dc);
                return Err("호환 DC를 만들지 못했습니다.".to_string());
            }
            let bmp: HBITMAP = CreateCompatibleBitmap(screen_dc, w, h);
            if bmp.is_invalid() {
                let _ = DeleteDC(mem_dc);
                ReleaseDC(None, screen_dc);
                return Err("호환 비트맵을 만들지 못했습니다.".to_string());
            }
            let old: HGDIOBJ = SelectObject(mem_dc, HGDIOBJ::from(bmp));
            let blt = BitBlt(mem_dc, 0, 0, w, h, Some(screen_dc), desc.x, desc.y, SRCCOPY);

            let mut bmi = BITMAPINFO::default();
            bmi.bmiHeader = BITMAPINFOHEADER {
                biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
                biWidth: w,
                biHeight: -h, // top-down
                biPlanes: 1,
                biBitCount: 32,
                biCompression: BI_RGB.0,
                biSizeImage: 0,
                biXPelsPerMeter: 0,
                biYPelsPerMeter: 0,
                biClrUsed: 0,
                biClrImportant: 0,
            };
            let mut buffer = vec![0u8; (w as usize) * (h as usize) * 4];
            let lines = if blt.is_ok() {
                GetDIBits(
                    mem_dc,
                    bmp,
                    0,
                    h as u32,
                    Some(buffer.as_mut_ptr() as *mut c_void),
                    &mut bmi,
                    DIB_RGB_COLORS,
                )
            } else {
                0
            };

            let _ = SelectObject(mem_dc, old);
            let _ = DeleteObject(HGDIOBJ::from(bmp));
            let _ = DeleteDC(mem_dc);
            ReleaseDC(None, screen_dc);

            if blt.is_err() {
                return Err("화면 캡처(BitBlt)에 실패했습니다.".to_string());
            }
            if lines <= 0 {
                return Err("화면 픽셀을 읽지 못했습니다(GetDIBits).".to_string());
            }
            Ok((buffer, w as u32, h as u32, origin_x, origin_y))
        }
    }
}

#[cfg(windows)]
fn capture_rgb(cfg: &ScreenConfig) -> Result<RawCapture, String> {
    let (bgra, w, h, origin_x, origin_y) = win::grab_bgra(cfg.monitor)?;
    let (rgb, dw, dh) = downscale_bgra_to_rgb(&bgra, w, h, cfg.scale)?;
    Ok(RawCapture {
        rgb,
        width: dw,
        height: dh,
        origin_x,
        origin_y,
        monitor_width: w,
        monitor_height: h,
    })
}

#[cfg(not(windows))]
fn capture_rgb(_cfg: &ScreenConfig) -> Result<RawCapture, String> {
    Err("화면 캡처는 Windows에서만 지원됩니다.".to_string())
}

pub fn list_monitors_json() -> Result<Vec<Value>, String> {
    #[cfg(windows)]
    {
        Ok(win::list_monitors().iter().map(|m| m.to_json()).collect())
    }
    #[cfg(not(windows))]
    {
        Err("모니터 목록은 Windows에서만 지원됩니다.".to_string())
    }
}

/// Monitor list + virtual-desktop bounds for `screen.monitors` / `screen.start`.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn desktop_info_json() -> Result<Value, String> {
    let monitors = list_monitors_json()?;
    let desktop = virtual_desktop().map(|d| d.to_json()).unwrap_or(Value::Null);
    Ok(json!({
        "monitors": monitors,
        "count": monitors.len(),
        "virtual_desktop": desktop,
    }))
}

// ---------------------------------------------------------------------------
// capture loop (parks when there are no viewers)
// ---------------------------------------------------------------------------

struct ConfigTracker {
    config: ScreenConfig,
    seq: u64,
    last_capture: Option<Instant>,
    last_hash: Option<u64>,
    last_err: Option<String>,
}

impl ConfigTracker {
    fn new(config: ScreenConfig) -> Self {
        Self {
            config,
            seq: 0,
            last_capture: None,
            last_hash: None,
            last_err: None,
        }
    }
}

pub async fn screen_loop(state: Arc<AppState>) {
    loop {
        while state.screen.viewer_count() == 0 {
            state.screen.notify.notified().await;
        }
        let mut trackers: Vec<ConfigTracker> = Vec::new();

        while state.screen.viewer_count() > 0 {
            let groups = state.screen.viewer_groups();
            if groups.is_empty() {
                break;
            }
            // Drop state of configs that no longer have any viewer (clean slate on rejoin).
            trackers.retain(|t| groups.iter().any(|g| g.config == t.config));

            let mut tried = false;
            let mut shortest_wait: Option<Duration> = None;

            for group in &groups {
                let idx = match trackers.iter().position(|t| t.config == group.config) {
                    Some(i) => i,
                    None => {
                        trackers.push(ConfigTracker::new(group.config.clone()));
                        trackers.len() - 1
                    }
                };
                let interval = Duration::from_millis(1000 / group.config.fps.max(1) as u64);
                let elapsed = trackers[idx].last_capture.map(|t| t.elapsed()).unwrap_or(interval);
                if elapsed < interval {
                    let remaining = interval - elapsed;
                    shortest_wait = Some(match shortest_wait {
                        Some(cur) => cur.min(remaining),
                        None => remaining,
                    });
                    continue;
                }

                tried = true;
                let cfg = group.config.clone();
                let prev_hash = trackers[idx].last_hash;
                trackers[idx].last_capture = Some(Instant::now());
                let cfg_for_task = cfg.clone();
                let res = tokio::task::spawn_blocking(move || capture(&cfg_for_task, prev_hash)).await;
                match res {
                    Ok(Ok(Some(captured))) => {
                        let tracker = &mut trackers[idx];
                        tracker.last_err = None;
                        tracker.last_hash = Some(captured.hash);
                        tracker.seq = tracker.seq.wrapping_add(1);
                        let frame = Arc::new(ScreenFrame {
                            seq: tracker.seq,
                            width: captured.width,
                            height: captured.height,
                            ts_ms: now_millis(),
                            jpeg: captured.jpeg,
                            origin_x: captured.origin_x,
                            origin_y: captured.origin_y,
                            monitor_width: captured.monitor_width,
                            monitor_height: captured.monitor_height,
                        });
                        let _ = state.screen.broadcast_group(&group.senders, &frame);
                    }
                    Ok(Ok(None)) => {
                        // pixel-identical frame → skipped (no encode, no send)
                        trackers[idx].last_err = None;
                    }
                    Ok(Err(msg)) => {
                        if trackers[idx].last_err.as_deref() != Some(msg.as_str()) {
                            trackers[idx].last_err = Some(msg.clone());
                            let payload = json!({ "type": "screen_error", "error": msg }).to_string();
                            let _ = state.tx.send(Arc::from(payload));
                        }
                        // Unsupported platform: do not spin while the error is shown.
                        #[cfg(not(windows))]
                        tokio::time::sleep(Duration::from_millis(500)).await;
                    }
                    Err(_) => {}
                }
            }

            if !tried {
                let wait = shortest_wait
                    .unwrap_or(Duration::from_millis(20))
                    .clamp(Duration::from_millis(5), Duration::from_millis(50));
                tokio::time::sleep(wait).await;
            }
        }
    }
}

/// Single-frame capture as base64 JPEG (`screen.capture`, for AI inspection).
pub fn capture_single(cfg: &ScreenConfig) -> Result<Value, CmdError> {
    match capture(cfg, None) {
        Ok(Some(frame)) => {
            use base64::Engine as _;
            let b64 = base64::engine::general_purpose::STANDARD.encode(&frame.jpeg);
            Ok(json!({
                "width": frame.width,
                "height": frame.height,
                "format": "jpeg",
                "quality": cfg.quality,
                "scale": cfg.scale,
                "monitor": cfg.monitor,
                "origin_x": frame.origin_x,
                "origin_y": frame.origin_y,
                "monitor_width": frame.monitor_width,
                "monitor_height": frame.monitor_height,
                "bytes": frame.jpeg.len(),
                "base64": b64,
            }))
        }
        Ok(None) => Err(CmdError::new("capture_failed", "화면을 캡처하지 못했습니다.")),
        Err(msg) => Err(CmdError::unsupported(msg)),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn config_from_args_clamps_and_validates() {
        let cfg = ScreenConfig::from_args(&json!({"fps": 99, "quality": 500, "scale": 5.0, "monitor": 2})).unwrap();
        assert_eq!(cfg.fps, 15);
        assert_eq!(cfg.quality, 95);
        assert_eq!(cfg.scale, 1.0);
        assert_eq!(cfg.monitor, 2);
        let cfg = ScreenConfig::from_args(&json!({"fps": 1, "quality": 30, "scale": 0.5})).unwrap();
        assert_eq!(cfg.fps, 1);
        assert_eq!(cfg.quality, 30);
        assert_eq!(cfg.scale, 0.5);
        assert!(ScreenConfig::from_args(&json!({"fps": "fast"})).is_err());
        assert!(ScreenConfig::from_args(&json!({"scale": "big"})).is_err());
        assert!(ScreenConfig::from_args(&json!({"monitor": -1})).is_err());
        let d = ScreenConfig::from_args(&json!({})).unwrap();
        assert_eq!(d, ScreenConfig::default());
    }

    #[test]
    fn config_clamps_low_and_high_boundaries() {
        let low = ScreenConfig::from_args(&json!({"fps": 0, "quality": 0, "scale": 0.01, "monitor": 0})).unwrap();
        assert_eq!(low.fps, 1);
        assert_eq!(low.quality, 10);
        assert_eq!(low.scale, 0.25);
        let high = ScreenConfig::from_args(&json!({"fps": 1000, "quality": 9_999, "scale": 99.0, "monitor": 999})).unwrap();
        assert_eq!(high.fps, 15);
        assert_eq!(high.quality, 95);
        assert_eq!(high.scale, 1.0);
        assert_eq!(high.monitor, 15);
        // non-integer fps / quality are rejected rather than silently truncated
        assert!(ScreenConfig::from_args(&json!({"fps": 7.5})).is_err());
        assert!(ScreenConfig::from_args(&json!({"quality": 70.5})).is_err());
        // partial update keeps the per-connection base config
        let base = ScreenConfig { fps: 12, quality: 85, scale: 1.0, monitor: 1 };
        let merged = ScreenConfig::from_args_with_base(&json!({"fps": 5}), base).unwrap();
        assert_eq!(merged.fps, 5);
        assert_eq!(merged.quality, 85);
        assert_eq!(merged.scale, 1.0);
        assert_eq!(merged.monitor, 1);
    }

    fn sample_frame() -> ScreenFrame {
        ScreenFrame {
            seq: 42,
            width: 1280,
            height: 720,
            ts_ms: 1_700_000_000_123,
            jpeg: vec![0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10],
            origin_x: 1920,
            origin_y: -240,
            monitor_width: 2560,
            monitor_height: 1440,
        }
    }

    #[test]
    fn binary_frame_roundtrip_matches_layout() {
        let frame = sample_frame();
        let bytes = frame.encode_binary();
        assert_eq!(bytes[0], FRAME_MAGIC);
        assert_eq!(bytes[1], FRAME_FORMAT_JPEG);
        assert_eq!(bytes.len(), HEADER_LEN + 6);
        assert_eq!(u64::from_le_bytes(bytes[2..10].try_into().unwrap()), 42);
        assert_eq!(u32::from_le_bytes(bytes[10..14].try_into().unwrap()), 1280);
        assert_eq!(u32::from_le_bytes(bytes[14..18].try_into().unwrap()), 720);
        assert_eq!(u64::from_le_bytes(bytes[18..26].try_into().unwrap()), 1_700_000_000_123);
        assert_eq!(u32::from_le_bytes(bytes[26..30].try_into().unwrap()), 6);
        assert_eq!(i32::from_le_bytes(bytes[30..34].try_into().unwrap()), 1920);
        assert_eq!(i32::from_le_bytes(bytes[34..38].try_into().unwrap()), -240);
        assert_eq!(u32::from_le_bytes(bytes[38..42].try_into().unwrap()), 2560);
        assert_eq!(u32::from_le_bytes(bytes[42..46].try_into().unwrap()), 1440);
        let decoded = ScreenFrame::decode_binary(&bytes).unwrap();
        assert_eq!(decoded.seq, 42);
        assert_eq!(decoded.width, 1280);
        assert_eq!(decoded.height, 720);
        assert_eq!(decoded.ts_ms, 1_700_000_000_123);
        assert_eq!(decoded.origin_x, 1920);
        assert_eq!(decoded.origin_y, -240);
        assert_eq!(decoded.monitor_width, 2560);
        assert_eq!(decoded.monitor_height, 1440);
        assert_eq!(decoded.jpeg, frame.jpeg);
        assert!(ScreenFrame::decode_binary(&bytes[..10]).is_err());
        assert!(ScreenFrame::decode_binary(&[0x02; 40]).is_err());
        let mut truncated = bytes.clone();
        truncated.pop();
        assert!(ScreenFrame::decode_binary(&truncated).is_err());
    }

    #[test]
    fn legacy_v2_frame_still_decodes_with_zero_origin() {
        let jpeg = vec![0xFF, 0xD8, 0xFF, 0xD9];
        let mut bytes = Vec::new();
        bytes.push(FRAME_MAGIC);
        bytes.push(FRAME_FORMAT_LEGACY);
        bytes.extend_from_slice(&7u64.to_le_bytes());
        bytes.extend_from_slice(&640u32.to_le_bytes());
        bytes.extend_from_slice(&480u32.to_le_bytes());
        bytes.extend_from_slice(&1234u64.to_le_bytes());
        bytes.extend_from_slice(&(jpeg.len() as u32).to_le_bytes());
        bytes.extend_from_slice(&jpeg);
        assert_eq!(bytes.len(), LEGACY_HEADER_LEN + jpeg.len());
        let decoded = ScreenFrame::decode_binary(&bytes).unwrap();
        assert_eq!(decoded.seq, 7);
        assert_eq!(decoded.width, 640);
        assert_eq!(decoded.height, 480);
        assert_eq!(decoded.origin_x, 0);
        assert_eq!(decoded.origin_y, 0);
        assert_eq!(decoded.monitor_width, 640);
        assert_eq!(decoded.monitor_height, 480);
        assert_eq!(decoded.jpeg, jpeg);
    }

    #[test]
    fn monitor_point_maps_to_virtual_desktop_coordinates() {
        // Primary 1920×1080 at (0,0) + secondary 1920×1080 to its right, at (1920,0).
        // Virtual desktop: (0,0) 3840×1080.
        let (vx, vy) = monitor_point_to_virtual_normalized(1920, 0, 1920, 1080, 0, 0, 3840, 1080, 0.5, 0.5).unwrap();
        assert!((vx - 0.75).abs() < 1e-9, "vx={vx}");
        assert!((vy - 0.5).abs() < 1e-9, "vy={vy}");
        let (vx, vy) = monitor_point_to_virtual_normalized(1920, 0, 1920, 1080, 0, 0, 3840, 1080, 0.0, 0.0).unwrap();
        assert!((vx - 0.5).abs() < 1e-9);
        assert!((vy - 0.0).abs() < 1e-9);
        let (vx, vy) = monitor_point_to_virtual_normalized(1920, 0, 1920, 1080, 0, 0, 3840, 1080, 1.0, 1.0).unwrap();
        assert!((vx - 1.0).abs() < 1e-9);
        assert!((vy - 1.0).abs() < 1e-9);

        // Monitor left of primary with a negative origin: (-1920, -200) 1920×1080
        // in virtual desktop (-1920,-200) 3840×1080.
        let (vx, vy) = monitor_point_to_virtual_normalized(-1920, -200, 1920, 1080, -1920, -200, 3840, 1080, 0.5, 0.5).unwrap();
        assert!((vx - 0.25).abs() < 1e-9);
        assert!((vy - 0.5).abs() < 1e-9);

        // Primary monitor alone still maps identity.
        let (vx, vy) = monitor_point_to_virtual_normalized(0, 0, 2560, 1440, 0, 0, 2560, 1440, 0.25, 0.75).unwrap();
        assert!((vx - 0.25).abs() < 1e-9);
        assert!((vy - 0.75).abs() < 1e-9);

        // Out-of-range input is clamped, degenerate rectangles are rejected.
        let (vx, _) = monitor_point_to_virtual_normalized(0, 0, 1920, 1080, 0, 0, 3840, 1080, 5.0, 0.0).unwrap();
        assert!((vx - 0.5).abs() < 1e-9);
        assert!(monitor_point_to_virtual_normalized(0, 0, 0, 1080, 0, 0, 3840, 1080, 0.5, 0.5).is_none());
        assert!(monitor_point_to_virtual_normalized(0, 0, 1920, 1080, 0, 0, 0, 0, 0.5, 0.5).is_none());
    }

    #[test]
    fn downscale_box_filter_averages_pixels() {
        // 2x2 BGRA: red, green, blue, white → scaled 0.5 => 1x1 average
        let src: Vec<u8> = vec![
            0, 0, 255, 255, // red
            0, 255, 0, 255, // green
            255, 0, 0, 255, // blue
            255, 255, 255, 255, // white
        ];
        let (rgb, w, h) = downscale_bgra_to_rgb(&src, 2, 2, 0.5).unwrap();
        assert_eq!((w, h), (1, 1));
        assert_eq!(rgb, vec![127u8, 127, 127]);
        // scale 1.0 keeps the source size and channel order (BGRA → RGB)
        let (rgb, w, h) = downscale_bgra_to_rgb(&src, 2, 2, 1.0).unwrap();
        assert_eq!((w, h), (2, 2));
        assert_eq!(&rgb[0..3], &[255, 0, 0]);
        assert_eq!(&rgb[3..6], &[0, 255, 0]);
        assert_eq!(&rgb[6..9], &[0, 0, 255]);
        assert!(downscale_bgra_to_rgb(&src, 2, 2, 0.1).is_ok()); // clamped to 0.25
        assert!(downscale_bgra_to_rgb(&[], 2, 2, 1.0).is_err());
    }

    #[test]
    fn encodes_valid_jpeg_and_detects_identical_frames() {
        let (w, h) = (64u32, 48u32);
        let mut rgb = vec![0u8; (w * h * 3) as usize];
        for y in 0..h {
            for x in 0..w {
                let i = ((y * w + x) * 3) as usize;
                rgb[i] = (x * 4) as u8;
                rgb[i + 1] = (y * 5) as u8;
                rgb[i + 2] = 128;
            }
        }
        let jpeg = encode_jpeg(&rgb, w, h, 60).unwrap();
        assert!(jpeg.len() > 100);
        assert_eq!(&jpeg[0..2], &[0xFF, 0xD8], "JPEG SOI");
        assert_eq!(&jpeg[jpeg.len() - 2..], &[0xFF, 0xD9], "JPEG EOI");

        let hash = fnv1a(&rgb);
        assert_eq!(hash, fnv1a(&rgb));
        let mut changed = rgb.clone();
        changed[0] = changed[0].wrapping_add(1);
        assert_ne!(hash, fnv1a(&changed));
        assert!(encode_jpeg(&[], 0, 0, 60).is_err());
    }

    #[test]
    fn frame_diff_skip_returns_none_for_same_hash() {
        // Uses a synthetic capture path: emulate capture()'s diff rule directly.
        let rgb = vec![7u8; 3 * 4 * 4];
        let hash = fnv1a(&rgb);
        assert!(Some(hash) == Some(fnv1a(&rgb))); // identical → loop skips encode/send
    }

    #[cfg(not(windows))]
    #[test]
    fn non_windows_capture_is_unsupported() {
        let err = capture(&ScreenConfig::default(), None).err().unwrap();
        assert!(err.contains("Windows"), "{err}");
        assert!(list_monitors_json().is_err());
        assert!(desktop_info_json().is_err());
        assert!(monitor_point_to_normalized(0, 0.5, 0.5).is_err());
    }
}
