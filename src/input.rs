//! Mouse + keyboard injection (Feature 2) for human and AI control.
//!
//! Windows: `SendInput` — mouse moves (absolute 0..1 over the virtual desktop
//! or relative dx/dy), clicks, down/up, wheel scroll, and Unicode text typing
//! (`KEYEVENTF_UNICODE`) so Korean works regardless of keyboard layout.
//! Key combos like `Ctrl+Shift+Esc` / `Alt+Tab` / `Win+D` / `F5` are parsed by
//! a pure function that is unit-tested on every platform.
//! Other OS: clean `unsupported` error.

use serde_json::Value;
#[cfg(windows)]
use serde_json::json;

use crate::control::CmdError;

// ---------------------------------------------------------------------------
// pure key-combo parser (testable everywhere)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyToken {
    Vk(u16),
    Char(char),
}

fn named_vk(name: &str) -> Option<u16> {
    let n = name.trim().to_ascii_uppercase().replace(' ', "");
    let vk = match n.as_str() {
        "CTRL" | "CONTROL" | "CTRLLEFT" => 0x11,
        "SHIFT" => 0x10,
        "ALT" | "MENU" => 0x12,
        "WIN" | "WINDOWS" | "META" | "SUPER" | "CMD" | "COMMAND" => 0x5B,
        "ENTER" | "RETURN" | "CR" => 0x0D,
        "BACKSPACE" | "BACK" | "BS" => 0x08,
        "TAB" => 0x09,
        "ESC" | "ESCAPE" => 0x1B,
        "SPACE" | "SPACEBAR" => 0x20,
        "DELETE" | "DEL" => 0x2E,
        "INSERT" | "INS" => 0x2D,
        "HOME" => 0x24,
        "END" => 0x23,
        "PAGEUP" | "PGUP" | "PAGE_UP" => 0x21,
        "PAGEDOWN" | "PGDN" | "PAGE_DOWN" => 0x22,
        "UP" | "ARROWUP" => 0x26,
        "DOWN" | "ARROWDOWN" => 0x28,
        "LEFT" | "ARROWLEFT" => 0x25,
        "RIGHT" | "ARROWRIGHT" => 0x27,
        "PRINTSCREEN" | "PRTSC" | "PRTSCN" => 0x2C,
        "CAPSLOCK" | "CAPS" => 0x14,
        "NUMLOCK" => 0x90,
        "F1" => 0x70,
        "F2" => 0x71,
        "F3" => 0x72,
        "F4" => 0x73,
        "F5" => 0x74,
        "F6" => 0x75,
        "F7" => 0x76,
        "F8" => 0x77,
        "F9" => 0x78,
        "F10" => 0x79,
        "F11" => 0x7A,
        "F12" => 0x7B,
        _ => return None,
    };
    Some(vk)
}

/// Parse `Ctrl+Shift+Esc`, `Alt+Tab`, `Win+D`, `Enter`, `F5`, `Ctrl+C` …
/// Modifier tokens come first; the last token is the key.
pub fn parse_key_combo(combo: &str) -> Result<Vec<KeyToken>, String> {
    let trimmed = combo.trim();
    if trimmed.is_empty() {
        return Err("키 조합이 비어 있습니다.".to_string());
    }
    let parts: Vec<&str> = trimmed.split('+').map(str::trim).filter(|s| !s.is_empty()).collect();
    if parts.is_empty() {
        return Err(format!("키 조합을 해석하지 못했습니다: {combo:?}"));
    }
    let mut out = Vec::with_capacity(parts.len());
    for part in parts {
        if let Some(vk) = named_vk(part) {
            out.push(KeyToken::Vk(vk));
            continue;
        }
        let chars: Vec<char> = part.chars().collect();
        if chars.len() == 1 && chars[0].is_ascii_alphanumeric() {
            out.push(KeyToken::Char(chars[0].to_ascii_uppercase()));
            continue;
        }
        return Err(format!("알 수 없는 키: {part:?}"));
    }
    Ok(out)
}

#[allow(dead_code)]
fn is_modifier(t: &KeyToken) -> bool {
    matches!(t, KeyToken::Vk(vk) if matches!(vk, 0x10 | 0x11 | 0x12 | 0x5B))
}

// ---------------------------------------------------------------------------
// Windows SendInput implementation
// ---------------------------------------------------------------------------

#[cfg(windows)]
mod win {
    use super::KeyToken;
    use std::mem::size_of;
    use windows::Win32::UI::Input::KeyboardAndMouse::{
        SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBDINPUT, KEYBD_EVENT_FLAGS,
        KEYEVENTF_KEYUP, KEYEVENTF_UNICODE, MOUSEINPUT, MOUSE_EVENT_FLAGS, MOUSEEVENTF_ABSOLUTE,
        MOUSEEVENTF_HWHEEL, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, MOUSEEVENTF_MIDDLEDOWN,
        MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE, MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP,
        MOUSEEVENTF_VIRTUALDESK, MOUSEEVENTF_WHEEL, VIRTUAL_KEY,
    };
    use windows::Win32::UI::WindowsAndMessaging::{
        GetSystemMetrics, SM_CXVIRTUALSCREEN, SM_CYVIRTUALSCREEN, SM_XVIRTUALSCREEN, SM_YVIRTUALSCREEN,
    };

    fn mouse_input(dx: i32, dy: i32, data: u32, flags: MOUSE_EVENT_FLAGS) -> INPUT {
        INPUT {
            r#type: INPUT_MOUSE,
            Anonymous: INPUT_0 {
                mi: MOUSEINPUT {
                    dx,
                    dy,
                    mouseData: data,
                    dwFlags: flags,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        }
    }

    fn key_input(vk: u16, scan: u16, flags: KEYBD_EVENT_FLAGS) -> INPUT {
        INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: VIRTUAL_KEY(vk),
                    wScan: scan,
                    dwFlags: flags,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        }
    }

    fn send(inputs: &[INPUT]) -> Result<(), String> {
        unsafe {
            let sent = SendInput(inputs, size_of::<INPUT>() as i32);
            if sent as usize != inputs.len() {
                return Err(format!(
                    "SendInput 이 일부만 처리되었습니다 ({sent}/{}).",
                    inputs.len()
                ));
            }
        }
        Ok(())
    }

    pub fn mouse_move_abs(nx: f64, ny: f64) -> Result<(), String> {
        let nx = nx.clamp(0.0, 1.0);
        let ny = ny.clamp(0.0, 1.0);
        unsafe {
            // MOUSEEVENTF_ABSOLUTE|VIRTUALDESK maps 0..65535 across the whole
            // virtual desktop (all monitors) for the phone's direct-touch mode.
            let _ = (
                GetSystemMetrics(SM_XVIRTUALSCREEN),
                GetSystemMetrics(SM_YVIRTUALSCREEN),
                GetSystemMetrics(SM_CXVIRTUALSCREEN),
                GetSystemMetrics(SM_CYVIRTUALSCREEN),
            );
            let abs_x = (nx * 65535.0).round() as i32;
            let abs_y = (ny * 65535.0).round() as i32;
            send(&[mouse_input(
                abs_x,
                abs_y,
                0,
                MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
            )])
        }
    }

    pub fn mouse_move_rel(dx: i32, dy: i32) -> Result<(), String> {
        send(&[mouse_input(dx, dy, 0, MOUSEEVENTF_MOVE)])
    }

    fn button_flags(button: &str) -> Result<(MOUSE_EVENT_FLAGS, MOUSE_EVENT_FLAGS), String> {
        match button {
            "left" => Ok((MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP)),
            "right" => Ok((MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP)),
            "middle" => Ok((MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP)),
            other => Err(format!("알 수 없는 마우스 버튼: {other}")),
        }
    }

    pub fn mouse_click(button: &str, double: bool) -> Result<(), String> {
        let (down, up) = button_flags(button)?;
        let mut inputs = Vec::with_capacity(4);
        inputs.push(mouse_input(0, 0, 0, down));
        inputs.push(mouse_input(0, 0, 0, up));
        if double {
            inputs.push(mouse_input(0, 0, 0, down));
            inputs.push(mouse_input(0, 0, 0, up));
        }
        send(&inputs)
    }

    pub fn mouse_down(button: &str) -> Result<(), String> {
        let (down, _) = button_flags(button)?;
        send(&[mouse_input(0, 0, 0, down)])
    }

    pub fn mouse_up(button: &str) -> Result<(), String> {
        let (_, up) = button_flags(button)?;
        send(&[mouse_input(0, 0, 0, up)])
    }

    pub fn mouse_scroll(dy: i32, dx: i32) -> Result<(), String> {
        let mut inputs = Vec::new();
        if dy != 0 {
            inputs.push(mouse_input(0, 0, (dy * 120) as u32, MOUSEEVENTF_WHEEL));
        }
        if dx != 0 {
            inputs.push(mouse_input(0, 0, (dx * 120) as u32, MOUSEEVENTF_HWHEEL));
        }
        if inputs.is_empty() {
            return Ok(());
        }
        send(&inputs)
    }

    pub fn key_type(text: &str) -> Result<(), String> {
        let mut inputs = Vec::new();
        for unit in text.encode_utf16() {
            inputs.push(key_input(0, unit, KEYEVENTF_UNICODE));
            inputs.push(key_input(0, unit, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP));
        }
        for chunk in inputs.chunks(64) {
            send(chunk)?;
        }
        Ok(())
    }

    pub fn key_press(tokens: &[KeyToken]) -> Result<(), String> {
        let mut vks: Vec<u16> = Vec::with_capacity(tokens.len());
        for t in tokens {
            let vk = match t {
                KeyToken::Vk(vk) => *vk,
                KeyToken::Char(c) => *c as u16, // 'A'..'Z' and '0'..'9' == VK codes
            };
            vks.push(vk);
        }
        let (mods, keys) = vks.split_at(vks.len().saturating_sub(1));
        let mut inputs = Vec::new();
        for &m in mods {
            inputs.push(key_input(m, 0, KEYBD_EVENT_FLAGS(0)));
        }
        for &k in keys {
            inputs.push(key_input(k, 0, KEYBD_EVENT_FLAGS(0)));
            inputs.push(key_input(k, 0, KEYEVENTF_KEYUP));
        }
        for &m in mods.iter().rev() {
            inputs.push(key_input(m, 0, KEYEVENTF_KEYUP));
        }
        send(&inputs)
    }
}

#[cfg_attr(windows, allow(dead_code))]
fn unsupported(what: &str) -> CmdError {
    CmdError::unsupported(format!("{what} 제어는 Windows에서만 지원됩니다."))
}

pub fn mouse_move_abs(x: f64, y: f64) -> Result<Value, CmdError> {
    #[cfg(windows)]
    {
        win::mouse_move_abs(x, y).map_err(|e| CmdError::new("input_failed", e))?;
        Ok(json!({ "x": x, "y": y }))
    }
    #[cfg(not(windows))]
    {
        let _ = (x, y);
        Err(unsupported("마우스"))
    }
}

/// Move the cursor to `x, y` normalized inside `monitor` (0..=1) on that
/// monitor, converting to normalized virtual-desktop coordinates using the
/// monitor's origin/size and the virtual desktop bounds.
pub fn mouse_move_monitor(monitor: usize, x: f64, y: f64) -> Result<Value, CmdError> {
    if !(0.0..=1.0).contains(&x) || !(0.0..=1.0).contains(&y) {
        return Err(CmdError::invalid("x, y 는 0.0~1.0 사이의 정규화 좌표여야 합니다."));
    }
    #[cfg(windows)]
    {
        let (vx, vy) = crate::screen::monitor_point_to_normalized(monitor, x, y)?;
        win::mouse_move_abs(vx, vy).map_err(|e| CmdError::new("input_failed", e))?;
        Ok(json!({ "x": vx, "y": vy, "monitor": monitor, "monitor_x": x, "monitor_y": y }))
    }
    #[cfg(not(windows))]
    {
        let _ = (monitor, x, y);
        Err(unsupported("마우스"))
    }
}

pub fn mouse_move_rel(dx: i32, dy: i32) -> Result<Value, CmdError> {
    #[cfg(windows)]
    {
        win::mouse_move_rel(dx, dy).map_err(|e| CmdError::new("input_failed", e))?;
        Ok(json!({ "dx": dx, "dy": dy }))
    }
    #[cfg(not(windows))]
    {
        let _ = (dx, dy);
        Err(unsupported("마우스"))
    }
}

fn check_button(button: &str) -> Result<&str, CmdError> {
    match button {
        "left" | "right" | "middle" => Ok(button),
        other => Err(CmdError::invalid(format!(
            "button 은 left/right/middle 중 하나여야 합니다: {other}"
        ))),
    }
}

pub fn mouse_click(button: &str, double: bool) -> Result<Value, CmdError> {
    let button = check_button(button)?;
    #[cfg(windows)]
    {
        win::mouse_click(button, double).map_err(|e| CmdError::new("input_failed", e))?;
        Ok(json!({ "button": button, "double": double }))
    }
    #[cfg(not(windows))]
    {
        let _ = (button, double);
        Err(unsupported("마우스"))
    }
}

pub fn mouse_down(button: &str) -> Result<Value, CmdError> {
    let button = check_button(button)?;
    #[cfg(windows)]
    {
        win::mouse_down(button).map_err(|e| CmdError::new("input_failed", e))?;
        Ok(json!({ "button": button, "state": "down" }))
    }
    #[cfg(not(windows))]
    {
        let _ = button;
        Err(unsupported("마우스"))
    }
}

pub fn mouse_up(button: &str) -> Result<Value, CmdError> {
    let button = check_button(button)?;
    #[cfg(windows)]
    {
        win::mouse_up(button).map_err(|e| CmdError::new("input_failed", e))?;
        Ok(json!({ "button": button, "state": "up" }))
    }
    #[cfg(not(windows))]
    {
        let _ = button;
        Err(unsupported("마우스"))
    }
}

pub fn mouse_scroll(dy: i32, dx: i32) -> Result<Value, CmdError> {
    if dy == 0 && dx == 0 {
        return Err(CmdError::invalid("dy 또는 dx 중 하나는 0이 아니어야 합니다."));
    }
    #[cfg(windows)]
    {
        win::mouse_scroll(dy, dx).map_err(|e| CmdError::new("input_failed", e))?;
        Ok(json!({ "dy": dy, "dx": dx }))
    }
    #[cfg(not(windows))]
    {
        Err(unsupported("마우스"))
    }
}

pub fn key_type(text: &str) -> Result<Value, CmdError> {
    if text.is_empty() {
        return Err(CmdError::invalid("text 가 비어 있습니다."));
    }
    if text.chars().count() > 4000 {
        return Err(CmdError::invalid("text 는 4000자를 넘을 수 없습니다."));
    }
    #[cfg(windows)]
    {
        win::key_type(text).map_err(|e| CmdError::new("input_failed", e))?;
        Ok(json!({ "length": text.chars().count() }))
    }
    #[cfg(not(windows))]
    {
        Err(unsupported("키보드"))
    }
}

pub fn key_press(combo: &str) -> Result<Value, CmdError> {
    let tokens = parse_key_combo(combo).map_err(|e| CmdError::invalid(e))?;
    #[cfg(windows)]
    {
        win::key_press(&tokens).map_err(|e| CmdError::new("input_failed", e))?;
        Ok(json!({ "combo": combo.trim(), "keys": tokens.len() }))
    }
    #[cfg(not(windows))]
    {
        let _ = tokens;
        Err(unsupported("키보드"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_named_keys_and_modifiers() {
        assert_eq!(
            parse_key_combo("Ctrl+C").unwrap(),
            vec![KeyToken::Vk(0x11), KeyToken::Char('C')]
        );
        assert_eq!(
            parse_key_combo("Ctrl+Shift+Esc").unwrap(),
            vec![KeyToken::Vk(0x11), KeyToken::Vk(0x10), KeyToken::Vk(0x1B)]
        );
        assert_eq!(
            parse_key_combo("Alt+Tab").unwrap(),
            vec![KeyToken::Vk(0x12), KeyToken::Vk(0x09)]
        );
        assert_eq!(
            parse_key_combo("Win+D").unwrap(),
            vec![KeyToken::Vk(0x5B), KeyToken::Char('D')]
        );
        assert_eq!(parse_key_combo("enter").unwrap(), vec![KeyToken::Vk(0x0D)]);
        assert_eq!(parse_key_combo("Backspace").unwrap(), vec![KeyToken::Vk(0x08)]);
        assert_eq!(parse_key_combo("ArrowUp").unwrap(), vec![KeyToken::Vk(0x26)]);
        assert_eq!(parse_key_combo("F12").unwrap(), vec![KeyToken::Vk(0x7B)]);
        assert_eq!(parse_key_combo("Ctrl+V").unwrap(), vec![KeyToken::Vk(0x11), KeyToken::Char('V')]);
    }

    #[test]
    fn rejects_unknown_or_empty_combos() {
        assert!(parse_key_combo("").is_err());
        assert!(parse_key_combo("   ").is_err());
        assert!(parse_key_combo("Hyper+X").is_err());
        assert!(parse_key_combo("Ctrl+").unwrap() == vec![KeyToken::Vk(0x11)]); // trailing '+' ignored
        assert!(parse_key_combo("F13").is_err());
    }

    #[test]
    fn modifiers_are_recognized() {
        assert!(is_modifier(&KeyToken::Vk(0x11)));
        assert!(is_modifier(&KeyToken::Vk(0x10)));
        assert!(is_modifier(&KeyToken::Vk(0x12)));
        assert!(is_modifier(&KeyToken::Vk(0x5B)));
        assert!(!is_modifier(&KeyToken::Char('C')));
    }

    #[test]
    fn validates_arguments_before_dispatch() {
        assert_eq!(mouse_click("side", false).unwrap_err().code, "invalid_value");
        assert_eq!(mouse_scroll(0, 0).unwrap_err().code, "invalid_value");
        assert_eq!(key_type("").unwrap_err().code, "invalid_value");
        assert_eq!(key_press("Hyper+X").unwrap_err().code, "invalid_value");
        assert_eq!(mouse_move_monitor(0, 1.5, 0.5).unwrap_err().code, "invalid_value");
        assert_eq!(mouse_move_monitor(0, f64::NAN, 0.5).unwrap_err().code, "invalid_value");
    }

    #[cfg(not(windows))]
    #[test]
    fn non_windows_input_is_unsupported() {
        for err in [
            mouse_move_abs(0.5, 0.5).unwrap_err(),
            mouse_move_monitor(0, 0.5, 0.5).unwrap_err(),
            mouse_move_rel(10, -5).unwrap_err(),
            mouse_click("left", false).unwrap_err(),
            mouse_down("left").unwrap_err(),
            mouse_up("left").unwrap_err(),
            mouse_scroll(1, 0).unwrap_err(),
            key_type("안녕").unwrap_err(),
            key_press("Ctrl+C").unwrap_err(),
        ] {
            assert_eq!(err.code, "unsupported");
            assert!(err.message.contains("Windows"), "{}", err.message);
        }
    }
}
