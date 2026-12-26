//! Platform control actions. Windows implements real volume / media / power /
//! clipboard calls; every other OS returns a clean `unsupported` error.

use crate::control::CmdError;

/// Hide the console window of child processes on Windows (no-op elsewhere).
#[inline]
pub fn hide_console(cmd: &mut std::process::Command) {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    #[cfg(not(windows))]
    {
        let _ = cmd;
    }
}

#[cfg(not(windows))]
mod imp {
    use super::CmdError;
    use serde_json::Value;

    const VOLUME: &str = "볼륨 제어는 Windows에서만 지원됩니다.";
    const MEDIA: &str = "미디어 키 제어는 Windows에서만 지원됩니다.";
    const POWER: &str = "전원 제어는 Windows에서만 지원됩니다.";
    const CLIPBOARD: &str = "클립보드 전송은 Windows에서만 지원됩니다.";

    pub fn volume_get() -> Result<Value, CmdError> {
        Err(CmdError::unsupported(VOLUME))
    }
    pub fn volume_set(_level: f32) -> Result<Value, CmdError> {
        Err(CmdError::unsupported(VOLUME))
    }
    pub fn volume_step(_delta: i32) -> Result<Value, CmdError> {
        Err(CmdError::unsupported(VOLUME))
    }
    pub fn volume_mute_toggle() -> Result<Value, CmdError> {
        Err(CmdError::unsupported(VOLUME))
    }
    pub fn volume_mute(_muted: bool) -> Result<Value, CmdError> {
        Err(CmdError::unsupported(VOLUME))
    }
    pub fn media_key(_key: &str) -> Result<Value, CmdError> {
        Err(CmdError::unsupported(MEDIA))
    }
    pub fn power(_action: &str) -> Result<Value, CmdError> {
        Err(CmdError::unsupported(POWER))
    }
    #[allow(dead_code)]
    pub fn power_delayed(_action: &str, _delay_sec: u64, _reason: Option<&str>) -> Result<Value, CmdError> {
        Err(CmdError::unsupported(POWER))
    }
    pub fn clipboard_set(_text: &str) -> Result<Value, CmdError> {
        Err(CmdError::unsupported(CLIPBOARD))
    }
}

#[cfg(windows)]
mod imp {
    use super::CmdError;
    use serde_json::{json, Value};

    use windows::core::BOOL;
    use windows::Win32::Media::Audio::Endpoints::IAudioEndpointVolume;
    use windows::Win32::Media::Audio::{eConsole, eRender, IMMDeviceEnumerator, MMDeviceEnumerator};
    use windows::Win32::System::Com::{CoCreateInstance, CoInitializeEx, CLSCTX_ALL, COINIT_MULTITHREADED};
    use windows::Win32::System::DataExchange::{
        CloseClipboard, EmptyClipboard, OpenClipboard, SetClipboardData,
    };
    use windows::Win32::Foundation::GlobalFree;
    use windows::Win32::System::Memory::{GlobalAlloc, GlobalLock, GlobalUnlock, GMEM_MOVEABLE};
    use windows::Win32::System::Ole::CF_UNICODETEXT;
    use windows::Win32::UI::Input::KeyboardAndMouse::{
        keybd_event, KEYBD_EVENT_FLAGS, KEYEVENTF_KEYUP, VK_MEDIA_NEXT_TRACK, VK_MEDIA_PLAY_PAUSE,
        VK_MEDIA_PREV_TRACK,
    };

    const POWER_DELAY_SECONDS: u32 = 30;
    const ERROR_NO_SHUTDOWN_IN_PROGRESS: i32 = 1116;

    fn win_err(context: &str, err: windows::core::Error) -> CmdError {
        CmdError::new("command_failed", format!("{context}: {err}"))
    }

    /// Open the default render device's master volume endpoint.
    /// COM is initialized per worker thread; re-initializing is harmless.
    fn endpoint() -> Result<IAudioEndpointVolume, CmdError> {
        unsafe {
            let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
            let enumerator: IMMDeviceEnumerator =
                CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)
                    .map_err(|e| win_err("오디오 장치 열거자 생성 실패", e))?;
            let device = enumerator
                .GetDefaultAudioEndpoint(eRender, eConsole)
                .map_err(|e| win_err("기본 출력 장치를 찾지 못했습니다", e))?;
            device
                .Activate::<IAudioEndpointVolume>(CLSCTX_ALL, None)
                .map_err(|e| win_err("볼륨 인터페이스 활성화 실패", e))
        }
    }

    fn volume_state(ep: &IAudioEndpointVolume) -> Result<Value, CmdError> {
        unsafe {
            let scalar = ep
                .GetMasterVolumeLevelScalar()
                .map_err(|e| win_err("볼륨 조회 실패", e))?;
            let muted: BOOL = ep.GetMute().map_err(|e| win_err("음소거 상태 조회 실패", e))?;
            let level = (scalar * 100.0).round().clamp(0.0, 100.0) as i32;
            Ok(json!({ "level": level, "muted": muted.as_bool() }))
        }
    }

    pub fn volume_get() -> Result<Value, CmdError> {
        let ep = endpoint()?;
        volume_state(&ep)
    }

    pub fn volume_set(level: f32) -> Result<Value, CmdError> {
        let ep = endpoint()?;
        let scalar = (level.clamp(0.0, 100.0)) / 100.0;
        unsafe {
            ep.SetMasterVolumeLevelScalar(scalar, std::ptr::null())
                .map_err(|e| win_err("볼륨 설정 실패", e))?;
        }
        volume_state(&ep)
    }

    pub fn volume_step(delta: i32) -> Result<Value, CmdError> {
        let ep = endpoint()?;
        let current = unsafe {
            ep.GetMasterVolumeLevelScalar()
                .map_err(|e| win_err("볼륨 조회 실패", e))?
        };
        let target = ((current * 100.0).round() as i32 + delta).clamp(0, 100);
        unsafe {
            ep.SetMasterVolumeLevelScalar(target as f32 / 100.0, std::ptr::null())
                .map_err(|e| win_err("볼륨 설정 실패", e))?;
        }
        volume_state(&ep)
    }

    pub fn volume_mute_toggle() -> Result<Value, CmdError> {
        let ep = endpoint()?;
        let muted = unsafe {
            ep.GetMute()
                .map_err(|e| win_err("음소거 상태 조회 실패", e))?
                .as_bool()
        };
        unsafe {
            ep.SetMute(!muted, std::ptr::null())
                .map_err(|e| win_err("음소거 전환 실패", e))?;
        }
        volume_state(&ep)
    }

    pub fn volume_mute(muted: bool) -> Result<Value, CmdError> {
        let ep = endpoint()?;
        unsafe {
            ep.SetMute(muted, std::ptr::null())
                .map_err(|e| win_err("음소거 설정 실패", e))?;
        }
        volume_state(&ep)
    }

    pub fn media_key(key: &str) -> Result<Value, CmdError> {
        let vk = match key {
            "next" => VK_MEDIA_NEXT_TRACK,
            "prev" => VK_MEDIA_PREV_TRACK,
            "play_pause" => VK_MEDIA_PLAY_PAUSE,
            other => return Err(CmdError::invalid(format!("알 수 없는 미디어 키: {other}"))),
        };
        unsafe {
            keybd_event(vk.0 as u8, 0, KEYBD_EVENT_FLAGS(0), 0);
            keybd_event(vk.0 as u8, 0, KEYEVENTF_KEYUP, 0);
        }
        Ok(json!({ "key": key }))
    }

    fn run_shutdown(args: &[&str]) -> Result<std::process::Output, CmdError> {
        let mut cmd = std::process::Command::new("shutdown");
        cmd.args(args)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::piped());
        super::hide_console(&mut cmd);
        cmd.output()
            .map_err(|e| CmdError::new("command_failed", format!("shutdown 실행 실패: {e}")))
    }

    fn shutdown_detail(output: &std::process::Output) -> String {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
        if !stderr.is_empty() {
            stderr
        } else if !stdout.is_empty() {
            stdout
        } else {
            format!("종료 코드 {:?}", output.status.code())
        }
    }

    pub fn power(action: &str) -> Result<Value, CmdError> {
        match action {
            "lock" => {
                unsafe {
                    windows::Win32::System::Shutdown::LockWorkStation()
                        .map_err(|e| win_err("화면 잠금 실패", e))?;
                }
                Ok(json!({ "action": "lock" }))
            }
            "sleep" => {
                let ok = unsafe { windows::Win32::System::Power::SetSuspendState(0, 1, 0) };
                if ok == 0 {
                    return Err(CmdError::new("command_failed", "절전 모드 전환 호출이 실패했습니다."));
                }
                Ok(json!({ "action": "sleep" }))
            }
            "restart" | "shutdown" => {
                power_delayed(action, POWER_DELAY_SECONDS as u64, None)
            }
            "cancel" => {
                let output = run_shutdown(&["/a"])?;
                if !output.status.success() {
                    if output.status.code() == Some(ERROR_NO_SHUTDOWN_IN_PROGRESS) {
                        return Err(CmdError::new(
                            "not_scheduled",
                            "취소할 예약 종료·재시작이 없습니다.",
                        ));
                    }
                    return Err(CmdError::new(
                        "command_failed",
                        format!("shutdown 취소 실패: {}", shutdown_detail(&output)),
                    ));
                }
                Ok(json!({ "action": "cancel" }))
            }
            other => Err(CmdError::invalid(format!("알 수 없는 전원 동작: {other}"))),
        }
    }

    /// `shutdown /r|/s /t <delay_sec>` — the delay is handed to Windows itself.
    pub fn power_delayed(action: &str, delay_sec: u64, reason: Option<&str>) -> Result<Value, CmdError> {
        let flag = if action == "restart" { "/r" } else { "/s" };
        // Replace any pending OS shutdown (ignore "no shutdown in progress").
        let _ = run_shutdown(&["/a"]);
        let delay = delay_sec.to_string();
        let comment = reason
            .map(|r| r.replace('"', "'").chars().take(200).collect::<String>())
            .filter(|r| !r.trim().is_empty());
        let output = match &comment {
            Some(c) => run_shutdown(&[flag, "/t", &delay, "/c", c])?,
            None => run_shutdown(&[flag, "/t", &delay])?,
        };
        if !output.status.success() {
            return Err(CmdError::new(
                "command_failed",
                format!("shutdown 명령 실패: {}", shutdown_detail(&output)),
            ));
        }
        Ok(json!({
            "action": action,
            "delay_seconds": delay_sec,
            "delay_sec": delay_sec,
            "scheduled": true,
            "reason": comment,
        }))
    }

    pub fn clipboard_set(text: &str) -> Result<Value, CmdError> {
        // UTF-16 with a trailing NUL so Korean text survives the clipboard.
        let wide: Vec<u16> = text.encode_utf16().chain(std::iter::once(0u16)).collect();
        let bytes = wide.len() * std::mem::size_of::<u16>();

        unsafe {
            let mut opened = false;
            for _ in 0..10 {
                if OpenClipboard(None).is_ok() {
                    opened = true;
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(50));
            }
            if !opened {
                return Err(CmdError::new(
                    "command_failed",
                    "클립보드를 열지 못했습니다. 다른 앱이 사용 중일 수 있습니다.",
                ));
            }

            let result = (|| -> Result<(), CmdError> {
                EmptyClipboard().map_err(|e| win_err("클립보드 비우기 실패", e))?;
                let hglobal = GlobalAlloc(GMEM_MOVEABLE, bytes).map_err(|e| win_err("클립보드 메모리 할당 실패", e))?;
                let ptr = GlobalLock(hglobal);
                if ptr.is_null() {
                    let _ = GlobalFree(Some(hglobal));
                    return Err(CmdError::new("command_failed", "클립보드 메모리 잠금 실패"));
                }
                std::ptr::copy_nonoverlapping(wide.as_ptr() as *const u8, ptr as *mut u8, bytes);
                let _ = GlobalUnlock(hglobal);
                let handle = windows::Win32::Foundation::HANDLE(hglobal.0);
                if let Err(e) = SetClipboardData(CF_UNICODETEXT.0 as u32, Some(handle)) {
                    let _ = GlobalFree(Some(hglobal));
                    return Err(win_err("클립보드 데이터 설정 실패", e));
                }
                Ok(())
            })();

            let _ = CloseClipboard();
            result?;
        }
        Ok(json!({ "length": text.chars().count() }))
    }
}

pub use imp::*;
