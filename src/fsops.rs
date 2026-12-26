//! File-system + app-launch commands for the AI agent (Feature 4).
//! All responses are structured JSON. Paths accept `~` expansion and are
//! returned absolute.

use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use serde_json::{json, Value};

use crate::control::CmdError;
#[cfg(windows)]
use crate::platform;

const MAX_LIST_ENTRIES: usize = 500;
const MAX_READ_BYTES: u64 = 4 * 1024 * 1024;
const MAX_WRITE_BYTES: usize = 8 * 1024 * 1024;
const READ_DEFAULT_LINES: usize = 200;
const READ_MAX_LINES: usize = 2000;

pub fn home_dir() -> Option<PathBuf> {
    #[cfg(windows)]
    {
        if let Ok(p) = std::env::var("USERPROFILE") {
            if !p.is_empty() {
                return Some(PathBuf::from(p));
            }
        }
    }
    std::env::var("HOME").ok().filter(|h| !h.is_empty()).map(PathBuf::from)
}

// ---------------------------------------------------------------------------
// Special folders & Windows Known Folders (v7.1.1)
// ---------------------------------------------------------------------------

/// Windows known folders that can be spoken as a path prefix.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum KnownFolder {
    Desktop,
    Downloads,
    Documents,
    Pictures,
    Music,
    Videos,
    Home,
}

/// Map a spoken Korean/English folder name (`바탕화면`, `바탕 화면`, `Desktop`, `다운로드` …) to a [KnownFolder].
pub(crate) fn known_folder_from_head(head: &str) -> Option<KnownFolder> {
    let key: String = head.trim().to_lowercase().chars().filter(|c| !c.is_whitespace()).collect();
    match key.as_str() {
        "바탕화면" | "데스크톱" | "데스크탑" | "desktop" => Some(KnownFolder::Desktop),
        "다운로드" | "downloads" | "download" => Some(KnownFolder::Downloads),
        "문서" | "내문서" | "documents" | "document" | "docs" => Some(KnownFolder::Documents),
        "사진" | "그림" | "pictures" | "photos" | "photo" => Some(KnownFolder::Pictures),
        "음악" | "music" => Some(KnownFolder::Music),
        "동영상" | "비디오" | "videos" | "video" => Some(KnownFolder::Videos),
        "홈" | "home" | "~" => Some(KnownFolder::Home),
        _ => None,
    }
}

/// Value name inside `HKCU\Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders`.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn registry_value_name(kind: KnownFolder) -> Option<&'static str> {
    match kind {
        KnownFolder::Desktop => Some("Desktop"),
        KnownFolder::Downloads => Some("{374DE290-123F-4565-9164-39C4925E467B}"),
        KnownFolder::Documents => Some("Personal"),
        KnownFolder::Pictures => Some("My Pictures"),
        KnownFolder::Music => Some("My Music"),
        KnownFolder::Videos => Some("My Video"),
        KnownFolder::Home => None,
    }
}

/// Expand `%VAR%` placeholders (case-insensitive, like Windows). Unknown variables stay intact.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn expand_env_vars(input: &str, env: &dyn Fn(&str) -> Option<String>) -> String {
    fn lookup(env: &dyn Fn(&str) -> Option<String>, name: &str) -> Option<String> {
        let upper = name.to_ascii_uppercase();
        let lower = name.to_ascii_lowercase();
        let mut title = lower.clone();
        if let Some(first) = title.get_mut(0..1) {
            first.make_ascii_uppercase();
        }
        for cand in [name, upper.as_str(), lower.as_str(), title.as_str()] {
            if let Some(v) = env(cand) {
                if !v.is_empty() {
                    return Some(v);
                }
            }
        }
        None
    }
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(start) = rest.find('%') {
        out.push_str(&rest[..start]);
        let after = &rest[start + 1..];
        match after.find('%') {
            Some(end) if end > 0 => {
                let name = &after[..end];
                let valid = name
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '_' || matches!(c, '(' | ')'));
                match (valid, lookup(env, name)) {
                    (true, Some(v)) => out.push_str(&v),
                    _ => {
                        out.push('%');
                        out.push_str(name);
                        out.push('%');
                    }
                }
                rest = &after[end + 1..];
            }
            _ => {
                out.push_str(&rest[start..]);
                rest = "";
            }
        }
    }
    out.push_str(rest);
    out
}

/// Fallback candidate folders when the OS lookup fails.
/// `%USERPROFILE%` variants come FIRST (Desktop, 바탕 화면, 바탕화면) — OneDrive is only a last resort,
/// because a leftover OneDrive folder can exist after OneDrive was uninstalled while it is NOT the visible Desktop.
pub(crate) fn known_folder_candidates(kind: KnownFolder, profile: &Path) -> Vec<PathBuf> {
    let od = profile.join("OneDrive");
    let mut own: Vec<PathBuf> = Vec::new();
    let mut onedrive: Vec<PathBuf> = Vec::new();
    match kind {
        KnownFolder::Desktop => {
            own.extend([profile.join("Desktop"), profile.join("바탕 화면"), profile.join("바탕화면")]);
            onedrive.extend([od.join("Desktop"), od.join("바탕 화면"), od.join("바탕화면")]);
        }
        KnownFolder::Downloads => {
            own.extend([profile.join("Downloads"), profile.join("다운로드")]);
            onedrive.extend([od.join("Downloads"), od.join("다운로드")]);
        }
        KnownFolder::Documents => {
            own.extend([profile.join("Documents"), profile.join("문서"), profile.join("내 문서")]);
            onedrive.extend([od.join("Documents"), od.join("문서")]);
        }
        KnownFolder::Pictures => {
            own.extend([profile.join("Pictures"), profile.join("사진"), profile.join("그림")]);
            onedrive.extend([od.join("Pictures"), od.join("사진")]);
        }
        KnownFolder::Music => {
            own.extend([profile.join("Music"), profile.join("음악")]);
            onedrive.extend([od.join("Music"), od.join("음악")]);
        }
        KnownFolder::Videos => {
            own.extend([profile.join("Videos"), profile.join("동영상"), profile.join("비디오")]);
            onedrive.extend([od.join("Videos"), od.join("동영상")]);
        }
        KnownFolder::Home => {
            own.push(profile.to_path_buf());
        }
    }
    own.extend(onedrive);
    own
}

/// First existing candidate; when none exists default to the first `%USERPROFILE%` variant (`<profile>\Desktop`).
pub(crate) fn fallback_known_folder(kind: KnownFolder, profile: &Path, exists: &dyn Fn(&Path) -> bool) -> PathBuf {
    let cands = known_folder_candidates(kind, profile);
    cands.iter().find(|p| exists(p)).cloned().unwrap_or_else(|| cands[0].clone())
}

fn trim_trailing_seps(s: &str) -> &str {
    let t = s.trim();
    let trimmed = t.trim_end_matches(['\\', '/']);
    if trimmed.is_empty() || trimmed.ends_with(':') {
        t
    } else {
        trimmed
    }
}

/// Resolve a Windows known folder.
/// 1) [os_path] — `SHGetKnownFolderPath` (always trust Windows itself first).
/// 2) [registry_value] — `HKCU\...\Explorer\User Shell Folders` (`REG_EXPAND_SZ`, expanded with [env]).
/// 3) fallback candidates: `%USERPROFILE%\Desktop` / `바탕 화면` / `바탕화면` first, OneDrive last.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn resolve_windows_known_folder(
    kind: KnownFolder,
    profile: &Path,
    os_path: Option<&str>,
    registry_value: Option<&str>,
    env: &dyn Fn(&str) -> Option<String>,
    exists: &dyn Fn(&Path) -> bool,
) -> PathBuf {
    if let Some(p) = os_path.map(str::trim).filter(|s| !s.is_empty()) {
        let expanded = expand_env_vars(p, env);
        let t = trim_trailing_seps(&expanded);
        if !t.is_empty() {
            return PathBuf::from(t);
        }
    }
    if let Some(v) = registry_value.map(str::trim).filter(|s| !s.is_empty()) {
        let expanded = expand_env_vars(v, env);
        let t = trim_trailing_seps(&expanded);
        if !t.is_empty() {
            return PathBuf::from(t);
        }
    }
    fallback_known_folder(kind, profile, exists)
}

/// `SHGetKnownFolderPath` + `User Shell Folders` registry lookup on Windows (v7.1.1).
#[cfg(windows)]
pub(crate) fn windows_known_folder(kind: KnownFolder, profile: &Path) -> Option<PathBuf> {
    let env = |k: &str| std::env::var(k).ok().filter(|v| !v.is_empty());
    let os = win_known::shell_known_folder(kind);
    let reg = win_known::registry_user_shell_folder(kind);
    Some(resolve_windows_known_folder(
        kind,
        profile,
        os.as_deref(),
        reg.as_deref(),
        &env,
        &|p| p.exists(),
    ))
}

#[cfg(windows)]
mod win_known {
    use super::KnownFolder;
    use windows::core::{GUID, PCWSTR};
    use windows::Win32::Foundation::ERROR_SUCCESS;
    use windows::Win32::System::Com::CoTaskMemFree;
    use windows::Win32::System::Registry::{
        RegCloseKey, RegOpenKeyExW, RegQueryValueExW, HKEY, HKEY_CURRENT_USER, KEY_READ, REG_EXPAND_SZ, REG_SZ,
        REG_VALUE_TYPE,
    };
    use windows::Win32::UI::Shell::{
        SHGetKnownFolderPath, FOLDERID_Desktop, FOLDERID_Documents, FOLDERID_Downloads, FOLDERID_Music,
        FOLDERID_Pictures, FOLDERID_Profile, FOLDERID_Videos, KNOWN_FOLDER_FLAG,
    };

    fn folder_id(kind: KnownFolder) -> Option<&'static GUID> {
        match kind {
            KnownFolder::Desktop => Some(&FOLDERID_Desktop),
            KnownFolder::Downloads => Some(&FOLDERID_Downloads),
            KnownFolder::Documents => Some(&FOLDERID_Documents),
            KnownFolder::Pictures => Some(&FOLDERID_Pictures),
            KnownFolder::Music => Some(&FOLDERID_Music),
            KnownFolder::Videos => Some(&FOLDERID_Videos),
            KnownFolder::Home => Some(&FOLDERID_Profile),
        }
    }

    /// `SHGetKnownFolderPath` — the exact folder Explorer shows (redirection, localization, KFM).
    pub fn shell_known_folder(kind: KnownFolder) -> Option<String> {
        let rfid = folder_id(kind)?;
        unsafe {
            let path = SHGetKnownFolderPath(rfid as *const GUID, KNOWN_FOLDER_FLAG(0), None).ok()?;
            let out = path.to_string().ok().map(|s| s.trim().to_string()).filter(|s| !s.is_empty());
            CoTaskMemFree(Some(path.0 as *const core::ffi::c_void));
            out
        }
    }

    /// `HKCU\Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders` value (not yet expanded).
    pub fn registry_user_shell_folder(kind: KnownFolder) -> Option<String> {
        let value_name = super::registry_value_name(kind)?;
        let subkey: Vec<u16> = "Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\User Shell Folders\0"
            .encode_utf16()
            .collect();
        let name: Vec<u16> = value_name.encode_utf16().chain(std::iter::once(0)).collect();
        unsafe {
            let mut hkey = HKEY(std::ptr::null_mut());
            if RegOpenKeyExW(HKEY_CURRENT_USER, PCWSTR(subkey.as_ptr()), Some(0), KEY_READ, &mut hkey) != ERROR_SUCCESS {
                return None;
            }
            let mut result = None;
            let mut ty = REG_VALUE_TYPE(0);
            let mut size: u32 = 0;
            if RegQueryValueExW(hkey, PCWSTR(name.as_ptr()), None, Some(&mut ty), None, Some(&mut size)) == ERROR_SUCCESS
                && size > 0
                && (ty == REG_SZ || ty == REG_EXPAND_SZ)
            {
                let mut buf = vec![0u16; (size as usize).div_ceil(2) + 1];
                let mut size2 = size;
                if RegQueryValueExW(
                    hkey,
                    PCWSTR(name.as_ptr()),
                    None,
                    Some(&mut ty),
                    Some(buf.as_mut_ptr() as *mut u8),
                    Some(&mut size2),
                ) == ERROR_SUCCESS
                {
                    let n = ((size2 as usize) / 2).min(buf.len());
                    let s = String::from_utf16_lossy(&buf[..n]);
                    let s = s.trim_end_matches('\0').trim();
                    if !s.is_empty() {
                        result = Some(s.to_string());
                    }
                }
            }
            let _ = RegCloseKey(hkey);
            result
        }
    }
}

fn split_first_component(raw: &str) -> (&str, Option<&str>) {
    match raw.find(['/', '\\']) {
        Some(i) => (&raw[..i], Some(&raw[i + 1..])),
        None => (raw, None),
    }
}

fn push_relative_parts(base: &mut PathBuf, rest: Option<&str>) {
    if let Some(rest) = rest {
        for part in rest.split(['/', '\\']).filter(|s| !s.is_empty() && *s != ".") {
            base.push(part);
        }
    }
}

/// Explicit `OneDrive\<폴더>\...` input: keep it inside `<profile>\OneDrive` (never guess this path on our own).
fn onedrive_folder(
    profile: &Path,
    written_head: &str,
    kind: KnownFolder,
    exists: &dyn Fn(&Path) -> bool,
    known: &dyn Fn(KnownFolder) -> Option<PathBuf>,
) -> PathBuf {
    let od = profile.join("OneDrive");
    let mut cands: Vec<PathBuf> = vec![od.join(written_head.trim())];
    for c in known_folder_candidates(kind, profile) {
        if c.starts_with(&od) && !cands.contains(&c) {
            cands.push(c);
        }
    }
    if let Some(k) = known(kind) {
        if k.starts_with(&od) && !cands.contains(&k) {
            cands.push(k);
        }
    }
    cands.iter().find(|p| exists(p)).cloned().unwrap_or_else(|| cands[0].clone())
}

/// Resolve a spoken Korean/English special-folder prefix under [profile].
/// `바탕 화면/hello.txt` → the real Desktop, `다운로드` → Downloads, `문서/notes.md` → Documents,
/// `~/test.txt` → `<profile>/test.txt` …
/// [known] is the authoritative OS lookup (Windows Known Folder API/registry); when it returns `None`
/// (non-Windows, or API/registry failure) the `%USERPROFILE%` candidates are used.
/// [exists] lets tests inject a mock filesystem. Returns `None` when the first component is not a
/// special-folder name, so ordinary relative paths keep their old meaning.
pub(crate) fn resolve_special_folder_with(
    raw: &str,
    profile: &Path,
    exists: &dyn Fn(&Path) -> bool,
    known: &dyn Fn(KnownFolder) -> Option<PathBuf>,
) -> Option<PathBuf> {
    let trimmed = raw.trim().trim_matches('"');
    if trimmed.is_empty() {
        return None;
    }
    if trimmed == "~" {
        return Some(known(KnownFolder::Home).unwrap_or_else(|| profile.to_path_buf()));
    }
    if let Some(rest) = trimmed.strip_prefix("~/").or_else(|| trimmed.strip_prefix("~\\")) {
        let mut p = known(KnownFolder::Home).unwrap_or_else(|| profile.to_path_buf());
        push_relative_parts(&mut p, Some(rest));
        return Some(p);
    }
    let (head, rest) = split_first_component(trimmed);
    let head_key: String = head.trim().to_lowercase().chars().filter(|c| !c.is_whitespace()).collect();
    if head_key == "onedrive" {
        let rest1 = rest?;
        let (head2, rest2) = split_first_component(rest1);
        let kind2 = known_folder_from_head(head2)?;
        let mut p = onedrive_folder(profile, head2, kind2, exists, known);
        push_relative_parts(&mut p, rest2);
        return Some(p);
    }
    let kind = known_folder_from_head(head)?;
    let mut base = match kind {
        KnownFolder::Home => known(kind).unwrap_or_else(|| profile.to_path_buf()),
        _ => known(kind).unwrap_or_else(|| fallback_known_folder(kind, profile, exists)),
    };
    push_relative_parts(&mut base, rest);
    Some(base)
}

/// Convenience wrapper without an OS lookup (tests).
#[cfg(test)]
pub(crate) fn resolve_special_folder(raw: &str, profile: &Path, exists: &dyn Fn(&Path) -> bool) -> Option<PathBuf> {
    resolve_special_folder_with(raw, profile, exists, &|_| None)
}

pub fn expand_path(raw: &str) -> Result<PathBuf, CmdError> {
    let trimmed_raw = raw.trim().trim_matches('"');
    if trimmed_raw.is_empty() {
        return Err(CmdError::invalid("path 가 비어 있습니다."));
    }
    #[cfg(windows)]
    let input = expand_env_vars(trimmed_raw, &|k| std::env::var(k).ok().filter(|v| !v.is_empty()));
    #[cfg(not(windows))]
    let input = trimmed_raw.to_string();
    let profile = home_dir();
    let known = |kind: KnownFolder| -> Option<PathBuf> {
        #[cfg(windows)]
        {
            profile.as_deref().and_then(|p| windows_known_folder(kind, p))
        }
        #[cfg(not(windows))]
        {
            let _ = (kind, &profile);
            None
        }
    };
    let special = profile
        .as_deref()
        .and_then(|p| resolve_special_folder_with(&input, p, &|path| path.exists(), &known));
    let expanded = match special {
        Some(p) => p,
        None => PathBuf::from(&input),
    };
    Ok(std::path::absolute(&expanded).unwrap_or(expanded))
}

fn modified_unix(meta: &fs::Metadata) -> Option<f64> {
    meta.modified()
        .ok()?
        .duration_since(UNIX_EPOCH)
        .ok()
        .map(|d| d.as_secs_f64())
}

fn io_err(context: &str, e: std::io::Error) -> CmdError {
    let code = match e.kind() {
        std::io::ErrorKind::NotFound => "not_found",
        std::io::ErrorKind::PermissionDenied => "permission_denied",
        std::io::ErrorKind::AlreadyExists => "already_exists",
        _ => "io_error",
    };
    CmdError::new(code, format!("{context}: {e}"))
}

fn required_path(args: &Value, key: &str) -> Result<PathBuf, CmdError> {
    let raw = args
        .get(key)
        .and_then(Value::as_str)
        .ok_or_else(|| CmdError::invalid(format!("{key} (경로 문자열) 가 필요합니다.")))?;
    expand_path(raw)
}

fn entry_json(path: &Path, meta: &fs::Metadata) -> Value {
    json!({
        "name": path.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default(),
        "path": path.to_string_lossy(),
        "is_dir": meta.is_dir(),
        "size": if meta.is_dir() { 0 } else { meta.len() },
        "modified": modified_unix(meta),
    })
}

fn walk(dir: &Path, depth_left: u32, out: &mut Vec<Value>, truncated: &mut bool) -> std::io::Result<()> {
    let mut children: Vec<(PathBuf, fs::Metadata)> = Vec::new();
    for entry in fs::read_dir(dir)? {
        let entry = match entry {
            Ok(e) => e,
            Err(_) => continue,
        };
        let path = entry.path();
        let meta = match fs::symlink_metadata(&path) {
            Ok(m) => m,
            Err(_) => continue,
        };
        children.push((path, meta));
    }
    children.sort_by(|a, b| {
        let da = a.1.is_dir();
        let db = b.1.is_dir();
        db.cmp(&da).then_with(|| a.0.file_name().cmp(&b.0.file_name()))
    });
    for (path, meta) in children {
        if out.len() >= MAX_LIST_ENTRIES {
            *truncated = true;
            return Ok(());
        }
        let is_dir = meta.is_dir();
        out.push(entry_json(&path, &meta));
        if is_dir && depth_left > 1 {
            let _ = walk(&path, depth_left - 1, out, truncated);
        }
    }
    Ok(())
}

pub fn fs_list(args: &Value) -> Result<Value, CmdError> {
    let path = match args.get("path").and_then(Value::as_str) {
        Some(raw) if !raw.trim().is_empty() => expand_path(raw)?,
        _ => std::env::current_dir().map_err(|e| io_err("현재 디렉터리 확인 실패", e))?,
    };
    let depth = args
        .get("depth")
        .and_then(Value::as_u64)
        .map(|d| d.clamp(1, 4) as u32)
        .unwrap_or(1);
    let meta = fs::metadata(&path).map_err(|e| io_err("경로를 읽지 못했습니다", e))?;
    if !meta.is_dir() {
        return Err(CmdError::new("not_a_directory", format!("디렉터리가 아닙니다: {}", path.display())));
    }
    let mut entries = Vec::new();
    let mut truncated = false;
    if let Err(e) = walk(&path, depth, &mut entries, &mut truncated) {
        return Err(io_err("디렉터리를 나열하지 못했습니다", e));
    }
    let count = entries.len();
    Ok(json!({
        "path": path.to_string_lossy(),
        "depth": depth,
        "entries": entries,
        "count": count,
        "truncated": truncated,
    }))
}

pub fn fs_read_text(path: &Path) -> Result<String, CmdError> {
    let meta = fs::metadata(path).map_err(|e| io_err("파일을 읽지 못했습니다", e))?;
    if meta.is_dir() {
        return Err(CmdError::new("is_directory", format!("디렉터리입니다: {}", path.display())));
    }
    if meta.len() > MAX_READ_BYTES {
        return Err(CmdError::new(
            "too_large",
            format!("파일이 너무 큽니다 ({} bytes, 최대 {} bytes).", meta.len(), MAX_READ_BYTES),
        ));
    }
    let bytes = fs::read(path).map_err(|e| io_err("파일을 읽지 못했습니다", e))?;
    if bytes.iter().take(8192).any(|&b| b == 0) {
        return Err(CmdError::new("binary_file", "바이너리 파일은 텍스트로 읽을 수 없습니다."));
    }
    String::from_utf8(bytes).map_err(|_| CmdError::new("invalid_utf8", "UTF-8 텍스트 파일이 아닙니다."))
}

pub fn fs_read(args: &Value) -> Result<Value, CmdError> {
    let path = required_path(args, "path")?;
    let content = fs_read_text(&path)?;
    let lines: Vec<&str> = content.lines().collect();
    let total_lines = lines.len();
    let start = args
        .get("offset_line")
        .and_then(Value::as_u64)
        .map(|n| n.max(1) as usize)
        .unwrap_or(1);
    let max_lines = args
        .get("max_lines")
        .and_then(Value::as_u64)
        .map(|n| (n as usize).clamp(1, READ_MAX_LINES))
        .unwrap_or(READ_DEFAULT_LINES);
    let start_idx = start - 1;
    let slice: Vec<&str> = lines.iter().skip(start_idx).take(max_lines).copied().collect();
    // When offset_line is past EOF the reported range ends at total_lines (never
    // smaller than it should be / inverted against start_line).
    let end_line = if slice.is_empty() {
        start_idx.min(total_lines)
    } else {
        start_idx + slice.len()
    };
    let truncated = end_line < total_lines;
    Ok(json!({
        "path": path.to_string_lossy(),
        "content": slice.join("\n"),
        "start_line": start,
        "end_line": end_line,
        "total_lines": total_lines,
        "truncated": truncated,
        "size": content.len(),
    }))
}

fn atomic_write(path: &Path, bytes: &[u8]) -> Result<(), CmdError> {
    let parent = path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .ok_or_else(|| CmdError::invalid("파일 경로가 올바르지 않습니다."))?;
    let file_name = path
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .ok_or_else(|| CmdError::invalid("파일 이름이 없습니다."))?;
    let tmp = parent.join(format!(".{file_name}.pc-remote-{}.tmp", std::process::id()));
    {
        let mut f = fs::File::create(&tmp).map_err(|e| io_err("임시 파일을 만들지 못했습니다", e))?;
        f.write_all(bytes).map_err(|e| {
            let _ = fs::remove_file(&tmp);
            io_err("파일을 쓰지 못했습니다", e)
        })?;
        let _ = f.sync_all();
    }
    if let Err(e) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(io_err("파일을 교체하지 못했습니다", e));
    }
    Ok(())
}

/// Exact on-disk path for display: canonical (resolves junctions/symlinks) without the `\\?\` prefix.
fn canonical_display_path(path: &Path) -> PathBuf {
    let resolved = fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
    let s = resolved.to_string_lossy();
    if let Some(rest) = s.strip_prefix(r"\\?\UNC\") {
        return PathBuf::from(format!(r"\\{}", rest));
    }
    if let Some(rest) = s.strip_prefix(r"\\?\") {
        return PathBuf::from(rest.to_string());
    }
    resolved
}

pub fn fs_write(args: &Value) -> Result<Value, CmdError> {
    let path = required_path(args, "path")?;
    let content = args
        .get("content")
        .and_then(Value::as_str)
        .ok_or_else(|| CmdError::invalid("content (문자열) 가 필요합니다."))?;
    if content.len() > MAX_WRITE_BYTES {
        return Err(CmdError::invalid(format!("content 가 너무 큽니다 (최대 {MAX_WRITE_BYTES} bytes).")));
    }
    if path.is_dir() {
        return Err(CmdError::new("is_directory", "대상이 디렉터리입니다."));
    }
    let create_dirs = args.get("create_dirs").and_then(Value::as_bool).unwrap_or(false);
    if let Some(parent) = path.parent() {
        if !parent.exists() {
            if create_dirs {
                fs::create_dir_all(parent).map_err(|e| io_err("상위 디렉터리 생성 실패", e))?;
            } else {
                return Err(CmdError::new(
                    "not_found",
                    format!("상위 디렉터리가 없습니다: {} (create_dirs: true 로 생성)", parent.display()),
                ));
            }
        }
    }
    atomic_write(&path, content.as_bytes())?;
    // v7.1.1: confirm the file really landed on disk and report the exact path that was written.
    let meta = fs::metadata(&path).map_err(|e| io_err("파일 저장 확인 실패", e))?;
    let final_path = canonical_display_path(&path);
    let on_disk = meta.len();
    let message = format!("저장 완료: {} ({} bytes)", final_path.display(), on_disk);
    Ok(json!({
        "path": final_path.to_string_lossy(),
        "bytes": content.len(),
        "size": on_disk,
        "verified": true,
        "message": message,
    }))
}

pub fn fs_edit(args: &Value) -> Result<Value, CmdError> {
    let path = required_path(args, "path")?;
    let old_text = args
        .get("old_text")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| CmdError::invalid("old_text (비어 있지 않은 문자열) 가 필요합니다."))?;
    let new_text = args
        .get("new_text")
        .and_then(Value::as_str)
        .ok_or_else(|| CmdError::invalid("new_text (문자열) 가 필요합니다."))?;
    let replace_all = args.get("replace_all").and_then(Value::as_bool).unwrap_or(false);
    let content = fs_read_text(&path)?;
    let count = content.matches(old_text).count();
    if count == 0 {
        return Err(CmdError::new("not_found", "old_text 와 일치하는 부분을 찾지 못했습니다."));
    }
    if count > 1 && !replace_all {
        return Err(CmdError::new(
            "ambiguous_match",
            format!(
                "old_text 가 {count}곳에서 일치합니다. 더 구체적인 old_text 를 쓰거나 replace_all: true 를 지정하세요."
            ),
        ));
    }
    let (updated, replacements) = if replace_all {
        (content.replace(old_text, new_text), count)
    } else {
        (content.replacen(old_text, new_text, 1), 1)
    };
    atomic_write(&path, updated.as_bytes())?;
    Ok(json!({
        "path": path.to_string_lossy(),
        "replacements": replacements,
        "bytes": updated.len(),
    }))
}

pub fn fs_mkdir(args: &Value) -> Result<Value, CmdError> {
    let path = required_path(args, "path")?;
    // v7.1.2: an existing directory (e.g. 바탕화면) is not an error — report it cleanly.
    if path.is_dir() {
        return Ok(json!({
            "ok": true,
            "already_exists": true,
            "created": false,
            "path": path.to_string_lossy(),
        }));
    }
    if path.exists() {
        return Err(CmdError::new("already_exists", "같은 이름의 파일이 이미 있습니다."));
    }
    fs::create_dir_all(&path).map_err(|e| io_err("디렉터리를 만들지 못했습니다", e))?;
    Ok(json!({
        "ok": true,
        "already_exists": false,
        "created": true,
        "path": path.to_string_lossy(),
    }))
}

pub fn fs_move(args: &Value) -> Result<Value, CmdError> {
    let src = required_path(args, "src")?;
    let dst = required_path(args, "dst")?;
    if !src.exists() {
        return Err(CmdError::new("not_found", format!("원본이 없습니다: {}", src.display())));
    }
    if let Some(parent) = dst.parent() {
        if !parent.exists() {
            fs::create_dir_all(parent).map_err(|e| io_err("대상 폴더 생성 실패", e))?;
        }
    }
    fs::rename(&src, &dst).map_err(|e| io_err("이동하지 못했습니다", e))?;
    Ok(json!({ "src": src.to_string_lossy(), "dst": dst.to_string_lossy() }))
}

fn is_protected_path(path: &Path) -> bool {
    if path.parent().is_none() || path.file_name().is_none() {
        return true; // "/" or "C:\"
    }
    if let Some(home) = home_dir() {
        if let Ok(h) = std::path::absolute(&home) {
            if h == path {
                return true;
            }
        }
    }
    if let Ok(cwd) = std::env::current_dir() {
        if cwd == path {
            return true;
        }
    }
    false
}

pub fn fs_delete(args: &Value) -> Result<Value, CmdError> {
    let path = required_path(args, "path")?;
    let recursive = args.get("recursive").and_then(Value::as_bool).unwrap_or(false);
    if is_protected_path(&path) {
        return Err(CmdError::invalid(format!(
            "보호된 경로는 삭제할 수 없습니다: {}",
            path.display()
        )));
    }
    let meta = fs::symlink_metadata(&path).map_err(|e| io_err("삭제할 경로를 찾지 못했습니다", e))?;
    if meta.is_dir() {
        if recursive {
            fs::remove_dir_all(&path).map_err(|e| io_err("디렉터리를 삭제하지 못했습니다", e))?;
        } else {
            fs::remove_dir(&path).map_err(|e| {
                if e.kind() == std::io::ErrorKind::DirectoryNotEmpty {
                    CmdError::new(
                        "directory_not_empty",
                        "디렉터리가 비어 있지 않습니다. recursive: true 를 지정하세요.",
                    )
                } else {
                    io_err("디렉터리를 삭제하지 못했습니다", e)
                }
            })?;
        }
    } else {
        fs::remove_file(&path).map_err(|e| io_err("파일을 삭제하지 못했습니다", e))?;
    }
    Ok(json!({ "path": path.to_string_lossy(), "deleted": true, "recursive": recursive }))
}

// ---------------------------------------------------------------------------
// app.launch / url.open
// ---------------------------------------------------------------------------

pub fn validate_url(raw: &str) -> Result<String, CmdError> {
    let url = raw.trim();
    if url.is_empty() || url.len() > 2048 {
        return Err(CmdError::invalid("url 이 비어 있거나 너무 깁니다."));
    }
    if !(url.starts_with("http://") || url.starts_with("https://")) {
        return Err(CmdError::invalid("http:// 또는 https:// URL 만 열 수 있습니다."));
    }
    if url.chars().any(|c| c.is_whitespace() || c.is_control() || matches!(c, '"' | '\'' | '<' | '>')) {
        return Err(CmdError::invalid("url 에 허용되지 않는 문자가 있습니다."));
    }
    Ok(url.to_string())
}

pub fn url_open(args: &Value) -> Result<Value, CmdError> {
    let raw = args
        .get("url")
        .and_then(Value::as_str)
        .ok_or_else(|| CmdError::invalid("url 이 필요합니다."))?;
    let url = validate_url(raw)?;
    #[cfg(windows)]
    {
        let mut cmd = std::process::Command::new("rundll32.exe");
        cmd.args(["url.dll,FileProtocolHandler", &url]);
        platform::hide_console(&mut cmd);
        cmd.stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        cmd.spawn()
            .map_err(|e| CmdError::new("launch_failed", format!("브라우저를 열지 못했습니다: {e}")))?;
    }
    #[cfg(not(windows))]
    {
        std::process::Command::new("xdg-open")
            .arg(&url)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .spawn()
            .map_err(|e| CmdError::new("launch_failed", format!("xdg-open 실행 실패: {e}")))?;
    }
    Ok(json!({ "url": url }))
}

// ---------------------------------------------------------------------------
// app.launch target resolution (v7.1.0)
// ---------------------------------------------------------------------------

/// Alias table: (normalized key — lowercase, no spaces) → (canonical target, Start Menu hint).
#[cfg_attr(not(windows), allow(dead_code))]
const APP_ALIASES: &[(&str, &str, &str)] = &[
    ("디스코드", "discord", "Discord"),
    ("디코", "discord", "Discord"),
    ("discord", "discord", "Discord"),
    ("크롬", "chrome", "Google Chrome"),
    ("크롬브라우저", "chrome", "Google Chrome"),
    ("구글크롬", "chrome", "Google Chrome"),
    ("chrome", "chrome", "Google Chrome"),
    ("googlechrome", "chrome", "Google Chrome"),
    ("엣지", "msedge", "Microsoft Edge"),
    ("edge", "msedge", "Microsoft Edge"),
    ("msedge", "msedge", "Microsoft Edge"),
    ("마이크로소프트엣지", "msedge", "Microsoft Edge"),
    ("microsoftedge", "msedge", "Microsoft Edge"),
    ("카카오톡", "kakaotalk", "KakaoTalk"),
    ("카톡", "kakaotalk", "KakaoTalk"),
    ("kakaotalk", "kakaotalk", "KakaoTalk"),
    ("kakao", "kakaotalk", "KakaoTalk"),
    ("메모장", "notepad", "Notepad"),
    ("notepad", "notepad", "Notepad"),
    ("계산기", "calc", "Calculator"),
    ("calc", "calc", "Calculator"),
    ("calculator", "calc", "Calculator"),
    ("그림판", "mspaint", "Paint"),
    ("mspaint", "mspaint", "Paint"),
    ("paint", "mspaint", "Paint"),
    ("탐색기", "explorer", "File Explorer"),
    ("파일탐색기", "explorer", "File Explorer"),
    ("윈도우탐색기", "explorer", "File Explorer"),
    ("explorer", "explorer", "File Explorer"),
    ("작업관리자", "taskmgr", "Task Manager"),
    ("taskmgr", "taskmgr", "Task Manager"),
    ("taskmanager", "taskmgr", "Task Manager"),
    ("설정", "ms-settings:", "Settings"),
    ("윈도우설정", "ms-settings:", "Settings"),
    ("windowssettings", "ms-settings:", "Settings"),
    ("터미널", "wt", "Windows Terminal"),
    ("terminal", "wt", "Windows Terminal"),
    ("wt", "wt", "Windows Terminal"),
    ("windowsterminal", "wt", "Windows Terminal"),
    ("파워쉘", "powershell", "PowerShell"),
    ("파워셸", "powershell", "PowerShell"),
    ("powershell", "powershell", "PowerShell"),
    ("cmd", "cmd", "Command Prompt"),
    ("명령프롬프트", "cmd", "Command Prompt"),
    ("commandprompt", "cmd", "Command Prompt"),
    ("vscode", "code", "Visual Studio Code"),
    ("브이에스코드", "code", "Visual Studio Code"),
    ("비주얼스튜디오코드", "code", "Visual Studio Code"),
    ("visualstudiocode", "code", "Visual Studio Code"),
    ("스팀", "steam", "Steam"),
    ("steam", "steam", "Steam"),
    ("스포티파이", "spotify", "Spotify"),
    ("spotify", "spotify", "Spotify"),
    ("노션", "notion", "Notion"),
    ("notion", "notion", "Notion"),
    ("슬랙", "slack", "Slack"),
    ("slack", "slack", "Slack"),
    ("옵시디언", "obsidian", "Obsidian"),
    ("obsidian", "obsidian", "Obsidian"),
    ("텔레그램", "telegram", "Telegram"),
    ("telegram", "telegram", "Telegram"),
];

/// Lowercase key with quotes/whitespace removed and a trailing `.exe` stripped.
#[cfg_attr(not(windows), allow(dead_code))]
fn app_key(raw: &str) -> String {
    let mut s: String = raw
        .trim()
        .trim_matches(|c| matches!(c, '"' | '\'' | '“' | '”' | '‘' | '’'))
        .to_lowercase();
    if let Some(stripped) = s.strip_suffix(".exe") {
        s = stripped.to_string();
    }
    s.chars().filter(|c| !c.is_whitespace()).collect()
}

#[cfg_attr(not(windows), allow(dead_code))]
fn strip_korean_particle(key: &str) -> Option<&str> {
    for suffix in ["으로", "에서", "로", "를", "을", "이", "가", "은", "는", "도", "만", "좀"] {
        if let Some(rest) = key.strip_suffix(suffix) {
            if rest.chars().count() >= 2 {
                return Some(rest);
            }
        }
    }
    None
}

/// Resolve a Korean/English app alias (`디스코드`/`디코`/`discord` → `discord`, `크롬` → `chrome` …).
#[cfg_attr(not(windows), allow(dead_code))]
pub fn resolve_app_alias(raw: &str) -> Option<&'static str> {
    let key = app_key(raw);
    if key.is_empty() {
        return None;
    }
    if let Some((_, canonical, _)) = APP_ALIASES.iter().find(|(k, _, _)| *k == key) {
        return Some(*canonical);
    }
    if let Some(rest) = strip_korean_particle(&key) {
        if let Some((_, canonical, _)) = APP_ALIASES.iter().find(|(k, _, _)| *k == rest) {
            return Some(*canonical);
        }
    }
    None
}

#[cfg_attr(not(windows), allow(dead_code))]
fn alias_shortcut_hints(canonical: &str) -> Vec<&'static str> {
    APP_ALIASES
        .iter()
        .filter(|(_, c, _)| *c == canonical)
        .map(|(_, _, hint)| *hint)
        .collect()
}

/// Candidate shortcut display names for a launch request (raw text, canonical name, alias hints).
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn shortcut_queries(raw: &str, canonical: Option<&str>) -> Vec<String> {
    let mut q = vec![raw.trim().to_string()];
    if let Some(c) = canonical {
        q.push(c.to_string());
        for h in alias_shortcut_hints(c) {
            q.push(h.to_string());
        }
    }
    q.sort();
    q.dedup();
    q
}

/// Normalize an app / shortcut name for fuzzy comparison (lowercase letters+digits only).
#[cfg_attr(not(windows), allow(dead_code))]
fn shortcut_key(raw: &str) -> String {
    let base = raw.trim();
    let base = base
        .strip_suffix(".lnk")
        .or_else(|| base.strip_suffix(".url"))
        .or_else(|| base.strip_suffix(".appref-ms"))
        .unwrap_or(base);
    base.to_lowercase().chars().filter(|c| c.is_alphanumeric()).collect()
}

/// Pick the best Start Menu shortcut index for [queries] among [names].
/// Exact > prefix > query-contains-name > name-contains-query; ties go to the shortest name.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn pick_shortcut_name(queries: &[String], names: &[String]) -> Option<usize> {
    let qkeys: Vec<String> = queries
        .iter()
        .map(|q| shortcut_key(q))
        .filter(|k| k.chars().count() >= 2)
        .collect();
    if qkeys.is_empty() {
        return None;
    }
    let mut best: Option<(u8, usize, usize)> = None;
    for (i, name) in names.iter().enumerate() {
        let nkey = shortcut_key(name);
        if nkey.is_empty() {
            continue;
        }
        let nlen = nkey.chars().count();
        for q in &qkeys {
            let rank = if nkey == *q {
                Some(0u8)
            } else if nkey.starts_with(q.as_str()) {
                Some(1)
            } else if nlen >= 2 && q.contains(nkey.as_str()) {
                Some(2)
            } else if nkey.contains(q.as_str()) {
                Some(3)
            } else {
                None
            };
            if let Some(r) = rank {
                let cand = (r, name.chars().count(), i);
                if best.map_or(true, |b| (cand.0, cand.1) < (b.0, b.1)) {
                    best = Some(cand);
                }
            }
        }
    }
    best.map(|(_, _, i)| i)
}

/// True for protocol URIs (`ms-settings:`, `discord://`, `spotify:`) — never drive paths like `C:\`.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn is_protocol_uri(s: &str) -> bool {
    let t = s.trim();
    if t.len() < 3 || t.len() > 256 {
        return false;
    }
    if t.chars().any(|c| c.is_whitespace() || c.is_control() || matches!(c, '"' | '\'' | '\\')) {
        return false;
    }
    let Some((scheme, rest)) = t.split_once(':') else {
        return false;
    };
    if scheme.len() < 2 {
        return false;
    }
    if !scheme.chars().next().map_or(false, |c| c.is_ascii_alphabetic()) {
        return false;
    }
    if !scheme.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.')) {
        return false;
    }
    !rest.starts_with('\\')
}

#[cfg_attr(not(windows), allow(dead_code))]
fn push_env_path(out: &mut Vec<PathBuf>, env: &dyn Fn(&str) -> Option<String>, var: &str, parts: &[&str]) {
    if let Some(base) = env(var) {
        if !base.is_empty() {
            let mut p = PathBuf::from(base);
            for part in parts {
                p.push(part);
            }
            out.push(p);
        }
    }
}

/// Known Windows install locations for a canonical app target.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn known_install_paths(canonical: &str, env: &dyn Fn(&str) -> Option<String>) -> Vec<PathBuf> {
    let mut out = Vec::new();
    match canonical.to_ascii_lowercase().as_str() {
        "chrome" => {
            push_env_path(&mut out, env, "PROGRAMFILES", &["Google", "Chrome", "Application", "chrome.exe"]);
            push_env_path(&mut out, env, "PROGRAMFILES(X86)", &["Google", "Chrome", "Application", "chrome.exe"]);
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Google", "Chrome", "Application", "chrome.exe"]);
        }
        "msedge" => {
            push_env_path(&mut out, env, "PROGRAMFILES(X86)", &["Microsoft", "Edge", "Application", "msedge.exe"]);
            push_env_path(&mut out, env, "PROGRAMFILES", &["Microsoft", "Edge", "Application", "msedge.exe"]);
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Microsoft", "Edge", "Application", "msedge.exe"]);
        }
        "kakaotalk" => {
            push_env_path(&mut out, env, "PROGRAMFILES(X86)", &["Kakao", "KakaoTalk", "KakaoTalk.exe"]);
            push_env_path(&mut out, env, "PROGRAMFILES", &["Kakao", "KakaoTalk", "KakaoTalk.exe"]);
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Kakao", "KakaoTalk", "KakaoTalk.exe"]);
        }
        "discord" => {
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Discord", "Update.exe"]);
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Discord", "app-1", "Discord.exe"]);
        }
        "steam" => {
            push_env_path(&mut out, env, "PROGRAMFILES(X86)", &["Steam", "steam.exe"]);
            push_env_path(&mut out, env, "PROGRAMFILES", &["Steam", "steam.exe"]);
        }
        "spotify" => {
            push_env_path(&mut out, env, "APPDATA", &["Spotify", "Spotify.exe"]);
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Microsoft", "WindowsApps", "Spotify.exe"]);
        }
        "notion" => {
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Programs", "Notion", "Notion.exe"]);
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Notion", "Notion.exe"]);
        }
        "slack" => {
            push_env_path(&mut out, env, "LOCALAPPDATA", &["slack", "slack.exe"]);
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Programs", "Slack", "slack.exe"]);
        }
        "obsidian" => {
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Obsidian", "Obsidian.exe"]);
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Programs", "Obsidian", "Obsidian.exe"]);
        }
        "telegram" => {
            push_env_path(&mut out, env, "APPDATA", &["Telegram Desktop", "Telegram.exe"]);
        }
        "code" => {
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Programs", "Microsoft VS Code", "Code.exe"]);
            push_env_path(&mut out, env, "PROGRAMFILES", &["Microsoft VS Code", "Code.exe"]);
        }
        "wt" => {
            push_env_path(&mut out, env, "LOCALAPPDATA", &["Microsoft", "WindowsApps", "wt.exe"]);
        }
        "notepad" | "calc" | "mspaint" | "taskmgr" | "explorer" | "powershell" | "cmd" => {
            let exe = format!("{}.exe", canonical.to_ascii_lowercase());
            push_env_path(&mut out, env, "SystemRoot", &["System32", &exe]);
            push_env_path(&mut out, env, "WINDIR", &["System32", &exe]);
        }
        _ => {}
    }
    out
}

/// Bare executable names searched on PATH for a canonical target.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn path_executables(canonical: &str) -> Vec<String> {
    let lower = canonical.to_ascii_lowercase();
    match lower.as_str() {
        "notepad" | "calc" | "mspaint" | "taskmgr" | "explorer" | "powershell" | "cmd" | "wt" | "chrome"
        | "msedge" => vec![format!("{lower}.exe")],
        "code" => vec!["code.cmd".to_string(), "code.exe".to_string()],
        "discord" => vec![],
        "kakaotalk" => vec!["KakaoTalk.exe".to_string()],
        "steam" => vec!["steam.exe".to_string()],
        "spotify" => vec!["Spotify.exe".to_string()],
        "notion" => vec!["Notion.exe".to_string()],
        "slack" => vec!["slack.exe".to_string()],
        "obsidian" => vec!["Obsidian.exe".to_string()],
        "telegram" => vec!["Telegram.exe".to_string()],
        _ => {
            if lower.ends_with(".exe") {
                vec![lower]
            } else {
                vec![format!("{lower}.exe")]
            }
        }
    }
}

#[cfg(windows)]
mod win_launch {
    use super::*;

    fn spawn_detached(mut cmd: std::process::Command, kind: &str, target: &str) -> Result<Value, CmdError> {
        platform::hide_console(&mut cmd);
        cmd.stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        let child = cmd
            .spawn()
            .map_err(|e| CmdError::new("launch_failed", format!("앱을 실행하지 못했습니다 ({target}): {e}")))?;
        let pid = child.id();
        drop(child);
        Ok(json!({ "target": target, "pid": pid, "kind": kind }))
    }

    fn safe_arg(a: &str) -> bool {
        !a.contains('"') && !a.chars().any(|c| c.is_control())
    }

    /// Explorer-style open (`cmd /D /C start "" "<path|uri>"`) for .lnk/.url/folders/URI protocols.
    fn open_via_shell(path: &str, extra_args: &[String], kind: &str) -> Result<Value, CmdError> {
        if path.is_empty() || path.contains('"') || path.chars().any(|c| c.is_control()) {
            return Err(CmdError::invalid("실행 대상에 허용되지 않는 문자가 있습니다."));
        }
        let mut cmd = std::process::Command::new("cmd.exe");
        cmd.args(["/D", "/C", "start", "", path]);
        for a in extra_args.iter().filter(|a| safe_arg(a)) {
            cmd.arg(a);
        }
        spawn_detached(cmd, kind, path)
    }

    fn spawn_exe(path: &Path, extra_args: &[String]) -> Result<Value, CmdError> {
        let mut cmd = std::process::Command::new(path);
        cmd.args(extra_args);
        spawn_detached(cmd, "spawn", &path.to_string_lossy())
    }

    fn collect_shortcuts_in(dir: &Path, depth: usize, out: &mut Vec<(String, PathBuf)>) {
        if depth == 0 || out.len() >= 4000 {
            return;
        }
        let Ok(rd) = fs::read_dir(dir) else {
            return;
        };
        for entry in rd.flatten() {
            let p = entry.path();
            if p.is_dir() {
                collect_shortcuts_in(&p, depth - 1, out);
            } else if let Some(ext) = p.extension().and_then(|e| e.to_str()) {
                let ext = ext.to_ascii_lowercase();
                if matches!(ext.as_str(), "lnk" | "url" | "appref-ms") {
                    if let Some(stem) = p.file_stem().and_then(|s| s.to_str()) {
                        out.push((stem.to_string(), p));
                    }
                }
            }
        }
    }

    fn start_menu_shortcuts() -> Vec<(String, PathBuf)> {
        let mut roots = Vec::new();
        for var in ["APPDATA", "PROGRAMDATA"] {
            if let Ok(base) = std::env::var(var) {
                if !base.is_empty() {
                    roots.push(
                        PathBuf::from(base)
                            .join("Microsoft")
                            .join("Windows")
                            .join("Start Menu")
                            .join("Programs"),
                    );
                }
            }
        }
        let mut out = Vec::new();
        for root in &roots {
            collect_shortcuts_in(root, 4, &mut out);
        }
        out
    }

    pub fn launch(target_raw: &str, extra_args: &[String]) -> Result<Value, CmdError> {
        let mut tried: Vec<String> = Vec::new();

        // 1) Explicit existing path (exe / shortcut / folder / document)
        let expanded = expand_path(target_raw).unwrap_or_else(|_| PathBuf::from(target_raw));
        if expanded.exists() && (target_raw.contains(['/', '\\']) || target_raw.contains('.') || expanded.is_dir()) {
            let path = expanded.to_string_lossy().to_string();
            if path.to_ascii_lowercase().ends_with(".exe") {
                return spawn_exe(&expanded, extra_args);
            }
            return open_via_shell(&path, extra_args, "shell-start");
        }
        if target_raw.contains(['/', '\\']) || target_raw.starts_with("~/") {
            return Err(CmdError::new(
                "not_found",
                format!("실행할 경로를 찾지 못했습니다: {target_raw}"),
            ));
        }

        let env = |k: &str| std::env::var(k).ok();
        let canonical = resolve_app_alias(target_raw);
        let name = canonical.unwrap_or(target_raw);

        // 2) Protocol URI alias (ms-settings:, discord://, …)
        if is_protocol_uri(name) {
            return open_via_shell(name, extra_args, "uri");
        }

        let install_paths = known_install_paths(name, &env);
        if name.eq_ignore_ascii_case("discord") {
            // 3) Discord: per-user installs launch through `Update.exe --processStart Discord.exe`
            for p in &install_paths {
                if p.is_file() {
                    if p.file_name().map(|n| n.eq_ignore_ascii_case("Update.exe")).unwrap_or(false) {
                        let mut cmd = std::process::Command::new(p);
                        cmd.args(["--processStart", "Discord.exe"]);
                        return spawn_detached(cmd, "discord-updater", &p.to_string_lossy());
                    }
                    return spawn_or_shell(p, extra_args);
                }
            }
            tried.push("%LOCALAPPDATA%\\Discord\\Update.exe".to_string());
        } else {
            // 4) Known install locations
            for p in &install_paths {
                if p.is_file() {
                    return spawn_or_shell(p, extra_args);
                }
            }
            if !install_paths.is_empty() {
                tried.push(format!("알려진 설치 경로 {}곳", install_paths.len()));
            }
        }

        // 5) PATH lookup (notepad.exe, code.cmd, powershell.exe …)
        let exes = path_executables(name);
        if let Some(path_var) = std::env::var_os("PATH") {
            let dirs: Vec<PathBuf> = std::env::split_paths(&path_var).collect();
            for exe in &exes {
                for dir in &dirs {
                    let cand = dir.join(exe);
                    if cand.is_file() {
                        return spawn_or_shell(&cand, extra_args);
                    }
                }
            }
        }
        if !exes.is_empty() {
            tried.push(format!("PATH ({})", exes.join(", ")));
        }

        // 6) Start Menu shortcut partial match (case-insensitive)
        let shortcuts = start_menu_shortcuts();
        let names: Vec<String> = shortcuts.iter().map(|(n, _)| n.clone()).collect();
        let queries = shortcut_queries(target_raw, canonical);
        if let Some(idx) = pick_shortcut_name(&queries, &names) {
            let path = shortcuts[idx].1.to_string_lossy().to_string();
            return open_via_shell(&path, extra_args, "shortcut");
        }
        tried.push(format!("시작 메뉴 바로가기 {}개 검색", names.len()));

        // 7) Discord protocol URI as a last resort
        if name.eq_ignore_ascii_case("discord") {
            tried.push("discord:// 프로토콜".to_string());
            if let Ok(v) = open_via_shell("discord://", extra_args, "uri") {
                return Ok(v);
            }
        }

        Err(CmdError::new(
            "not_found",
            format!(
                "앱을 찾지 못했습니다: '{target_raw}' — 시도: {}. 전체 경로(.exe)나 시작 메뉴에 있는 이름으로 다시 요청해 주세요.",
                if tried.is_empty() {
                    "별칭·설치 경로 없음".to_string()
                } else {
                    tried.join(" / ")
                }
            ),
        ))
    }

    fn spawn_or_shell(path: &Path, extra_args: &[String]) -> Result<Value, CmdError> {
        if path.to_string_lossy().to_ascii_lowercase().ends_with(".exe") {
            spawn_exe(path, extra_args)
        } else {
            open_via_shell(&path.to_string_lossy(), extra_args, "shell-start")
        }
    }
}

pub fn app_launch(args: &Value) -> Result<Value, CmdError> {
    let target_raw = args
        .get("target")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| CmdError::invalid("target (실행 파일·경로·URL) 이 필요합니다."))?;
    let extra_args: Vec<String> = match args.get("args") {
        Some(Value::Array(arr)) => arr
            .iter()
            .filter_map(|v| v.as_str().map(str::to_string))
            .collect(),
        Some(Value::String(s)) if !s.trim().is_empty() => vec![s.clone()],
        _ => Vec::new(),
    };
    if target_raw.starts_with("http://") || target_raw.starts_with("https://") {
        let url = validate_url(target_raw)?;
        let mut a = json!({ "url": url });
        let _ = a.as_object_mut().map(|m| m.insert("kind".into(), json!("url")));
        url_open(&json!({ "url": target_raw }))?;
        return Ok(a);
    }

    #[cfg(windows)]
    {
        win_launch::launch(target_raw, &extra_args)
    }
    #[cfg(not(windows))]
    {
        let expanded = expand_path(target_raw).unwrap_or_else(|_| PathBuf::from(target_raw));
        let target = if expanded.exists() || target_raw.contains(['/', '\\']) {
            expanded.to_string_lossy().to_string()
        } else {
            target_raw.to_string()
        };
        let child = std::process::Command::new(&target)
            .args(&extra_args)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .spawn()
            .map_err(|e| CmdError::new("launch_failed", format!("앱을 실행하지 못했습니다: {e}")))?;
        let pid = child.id();
        drop(child);
        Ok(json!({ "target": target, "pid": pid, "kind": "spawn" }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "pc-remote-fs-{}-{}-{}",
            tag,
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn write_read_edit_list_move_delete_roundtrip() {
        let dir = temp_dir("roundtrip");
        let file = dir.join("note.txt");
        let w = fs_write(&json!({ "path": file, "content": "hello\nworld\nhello again\n" })).unwrap();
        assert_eq!(w["bytes"], 24);
        assert_eq!(w["size"], 24);
        assert_eq!(w["verified"], true);
        assert!(w["path"].as_str().unwrap().ends_with("note.txt"));
        let msg = w["message"].as_str().unwrap();
        assert!(msg.starts_with("저장 완료: "), "{msg}");
        assert!(msg.contains("24 bytes"), "{msg}");
        assert!(msg.contains("note.txt"), "{msg}");

        let r = fs_read(&json!({ "path": file })).unwrap();
        assert_eq!(r["total_lines"], 3);
        assert_eq!(r["content"], "hello\nworld\nhello again");
        assert_eq!(r["truncated"], false);

        let page = fs_read(&json!({ "path": file, "offset_line": 2, "max_lines": 1 })).unwrap();
        assert_eq!(page["content"], "world");
        assert_eq!(page["start_line"], 2);
        assert_eq!(page["end_line"], 2);
        assert_eq!(page["truncated"], true);

        // reading past EOF yields an empty slice with a sane line range
        let past = fs_read(&json!({ "path": file, "offset_line": 99, "max_lines": 10 })).unwrap();
        assert_eq!(past["content"], "");
        assert_eq!(past["start_line"], 99);
        assert_eq!(past["end_line"], 3);
        assert_eq!(past["truncated"], false);

        // multi-byte (Korean) lines are returned intact line by line
        fs_write(&json!({ "path": file, "content": "첫째 줄\n둘째 줄\n셋째 줄\n" })).unwrap();
        let ko = fs_read(&json!({ "path": file, "offset_line": 2, "max_lines": 2 })).unwrap();
        assert_eq!(ko["content"], "둘째 줄\n셋째 줄");
        assert_eq!(ko["end_line"], 3);
        assert_eq!(ko["truncated"], false);
        fs_write(&json!({ "path": file, "content": "hello\nworld\nhello again\n" })).unwrap();

        // ambiguous match rejected without replace_all
        let err = fs_edit(&json!({ "path": file, "old_text": "hello", "new_text": "bye" })).unwrap_err();
        assert_eq!(err.code, "ambiguous_match");
        // unique match works
        let edited = fs_edit(&json!({ "path": file, "old_text": "world", "new_text": "세계" })).unwrap();
        assert_eq!(edited["replacements"], 1);
        // replace_all replaces both
        let all = fs_edit(&json!({ "path": file, "old_text": "hello", "new_text": "hi", "replace_all": true })).unwrap();
        assert_eq!(all["replacements"], 2);
        let after = fs_read(&json!({ "path": file })).unwrap();
        assert_eq!(after["content"], "hi\n세계\nhi again");
        // missing old_text → not_found
        assert_eq!(
            fs_edit(&json!({ "path": file, "old_text": "nope", "new_text": "x" })).unwrap_err().code,
            "not_found"
        );

        let sub = dir.join("sub/deep");
        fs_mkdir(&json!({ "path": sub })).unwrap();
        let moved = fs_move(&json!({ "src": file, "dst": sub.join("moved.txt") })).unwrap();
        assert!(Path::new(moved["dst"].as_str().unwrap()).exists());

        let list = fs_list(&json!({ "path": dir, "depth": 3 })).unwrap();
        let names: Vec<String> = list["entries"]
            .as_array()
            .unwrap()
            .iter()
            .map(|e| e["name"].as_str().unwrap().to_string())
            .collect();
        assert!(names.contains(&"sub".to_string()));
        assert!(names.contains(&"moved.txt".to_string()));
        let moved_entry = list["entries"]
            .as_array()
            .unwrap()
            .iter()
            .find(|e| e["name"] == "moved.txt")
            .unwrap();
        assert_eq!(moved_entry["is_dir"], false);
        assert_eq!(moved_entry["size"], 19); // trailing newline kept by fs.write

        // non-recursive delete of non-empty dir fails, recursive works
        let err = fs_delete(&json!({ "path": dir })).unwrap_err();
        assert_eq!(err.code, "directory_not_empty");
        fs_delete(&json!({ "path": dir, "recursive": true })).unwrap();
        assert!(!dir.exists());
    }

    #[test]
    fn write_requires_parent_unless_create_dirs() {
        let dir = temp_dir("mkdir");
        let nested = dir.join("a/b/c.txt");
        let err = fs_write(&json!({ "path": nested, "content": "x" })).unwrap_err();
        assert_eq!(err.code, "not_found");
        fs_write(&json!({ "path": nested, "content": "x", "create_dirs": true })).unwrap();
        assert!(nested.exists());
        fs_delete(&json!({ "path": dir, "recursive": true })).unwrap();
    }

    #[test]
    fn mkdir_existing_directory_reports_already_exists() {
        let dir = temp_dir("mkdir-exists");
        // An existing folder (e.g. 바탕화면) is reported cleanly instead of failing.
        let r = fs_mkdir(&json!({ "path": dir })).unwrap();
        assert_eq!(r["ok"], true);
        assert_eq!(r["already_exists"], true);
        assert_eq!(r["created"], false);
        assert!(Path::new(r["path"].as_str().unwrap()).is_dir(), "{}", r["path"]);
        // A new folder is created.
        let fresh = fs_mkdir(&json!({ "path": dir.join("fresh/nested") })).unwrap();
        assert_eq!(fresh["ok"], true);
        assert_eq!(fresh["already_exists"], false);
        assert_eq!(fresh["created"], true);
        assert!(dir.join("fresh/nested").is_dir());
        // A regular file with the same name is still an error.
        let file = dir.join("a.txt");
        fs::write(&file, "x").unwrap();
        assert_eq!(fs_mkdir(&json!({ "path": file })).unwrap_err().code, "already_exists");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn rejects_binary_and_path_escapes() {
        let dir = temp_dir("binary");
        let bin = dir.join("x.bin");
        fs::write(&bin, [0u8, 1, 2, 3]).unwrap();
        assert_eq!(fs_read(&json!({ "path": bin })).unwrap_err().code, "binary_file");
        assert_eq!(fs_delete(&json!({ "path": "" })).unwrap_err().code, "invalid_value");
        assert_eq!(fs_read(&json!({})).unwrap_err().code, "invalid_value");
        assert_eq!(fs_list(&json!({ "path": bin })).unwrap_err().code, "not_a_directory");
        fs_delete(&json!({ "path": dir, "recursive": true })).unwrap();
    }

    #[test]
    fn expands_tilde_and_validates_urls() {
        if home_dir().is_some() {
            let p = expand_path("~").unwrap();
            assert_eq!(p, std::path::absolute(home_dir().unwrap()).unwrap());
            let p2 = expand_path("~/x.txt").unwrap();
            assert!(p2.ends_with("x.txt"));
        }
        assert!(expand_path("  ").is_err());
        assert_eq!(validate_url("https://example.com/a b").unwrap_err().code, "invalid_value");
        assert_eq!(validate_url("javascript:alert(1)").unwrap_err().code, "invalid_value");
        assert_eq!(validate_url(" https://example.com ").unwrap(), "https://example.com");
    }

    // ------------------------------------------------------------ v7.1.0 special folders

    #[test]
    fn special_folders_resolve_under_user_profile() {
        let profile = temp_dir("profile");
        let exists = |p: &Path| p.exists();
        // Desktop does not exist yet → default <profile>/Desktop
        assert_eq!(
            resolve_special_folder("바탕화면/hello.txt", &profile, &exists).unwrap(),
            profile.join("Desktop").join("hello.txt")
        );
        assert_eq!(
            resolve_special_folder("Desktop\\a.txt", &profile, &exists).unwrap(),
            profile.join("Desktop").join("a.txt")
        );
        assert_eq!(resolve_special_folder("바탕화면", &profile, &exists).unwrap(), profile.join("Desktop"));
        assert_eq!(resolve_special_folder("다운로드", &profile, &exists).unwrap(), profile.join("Downloads"));
        assert_eq!(
            resolve_special_folder("문서/notes.md", &profile, &exists).unwrap(),
            profile.join("Documents").join("notes.md")
        );
        assert_eq!(
            resolve_special_folder("사진/pic.png", &profile, &exists).unwrap(),
            profile.join("Pictures").join("pic.png")
        );
        assert_eq!(resolve_special_folder("음악", &profile, &exists).unwrap(), profile.join("Music"));
        assert_eq!(
            resolve_special_folder("동영상/a.mp4", &profile, &exists).unwrap(),
            profile.join("Videos").join("a.mp4")
        );
        assert_eq!(
            resolve_special_folder("~/test.txt", &profile, &exists).unwrap(),
            profile.join("test.txt")
        );
        assert_eq!(resolve_special_folder("홈", &profile, &exists).unwrap(), profile);

        // Neither %USERPROFILE%\Desktop nor 바탕 화면 exists, only a OneDrive\Desktop leftover → last-resort fallback.
        fs::create_dir_all(profile.join("OneDrive").join("Desktop")).unwrap();
        assert_eq!(
            resolve_special_folder("바탕화면/hello.txt", &profile, &exists).unwrap(),
            profile.join("OneDrive").join("Desktop").join("hello.txt")
        );

        // Ordinary relative / absolute paths are left alone
        assert!(resolve_special_folder("notes", &profile, &exists).is_none());
        assert!(resolve_special_folder("/tmp/x.txt", &profile, &exists).is_none());
        assert!(resolve_special_folder("C:\\Windows", &profile, &exists).is_none());

        // End-to-end: fs.write("바탕화면/hello.txt") now lands under <profile>/Desktop (not CWD)
        if home_dir().is_some() {
            let resolved = expand_path("바탕화면/hello.txt").unwrap();
            let home = std::path::absolute(home_dir().unwrap()).unwrap();
            assert!(resolved.starts_with(&home), "{} not under {}", resolved.display(), home.display());
            assert!(resolved.ends_with(Path::new("Desktop").join("hello.txt")) || resolved.to_string_lossy().contains("OneDrive"));
        }
        let _ = fs::remove_dir_all(&profile);
    }

    // ------------------------------------------------------------ v7.1.1 Windows known folders

    #[test]
    fn known_folder_heads_and_registry_names() {
        assert_eq!(known_folder_from_head("바탕 화면"), Some(KnownFolder::Desktop));
        assert_eq!(known_folder_from_head("바탕화면"), Some(KnownFolder::Desktop));
        assert_eq!(known_folder_from_head("데스크톱"), Some(KnownFolder::Desktop));
        assert_eq!(known_folder_from_head("데스크탑"), Some(KnownFolder::Desktop));
        assert_eq!(known_folder_from_head("Desktop"), Some(KnownFolder::Desktop));
        assert_eq!(known_folder_from_head("다운로드"), Some(KnownFolder::Downloads));
        assert_eq!(known_folder_from_head("downloads"), Some(KnownFolder::Downloads));
        assert_eq!(known_folder_from_head("문서"), Some(KnownFolder::Documents));
        assert_eq!(known_folder_from_head("내 문서"), Some(KnownFolder::Documents));
        assert_eq!(known_folder_from_head("사진"), Some(KnownFolder::Pictures));
        assert_eq!(known_folder_from_head("그림"), Some(KnownFolder::Pictures));
        assert_eq!(known_folder_from_head("음악"), Some(KnownFolder::Music));
        assert_eq!(known_folder_from_head("동영상"), Some(KnownFolder::Videos));
        assert_eq!(known_folder_from_head("비디오"), Some(KnownFolder::Videos));
        assert_eq!(known_folder_from_head("홈"), Some(KnownFolder::Home));
        assert_eq!(known_folder_from_head("~"), Some(KnownFolder::Home));
        assert_eq!(known_folder_from_head("notes"), None);
        assert_eq!(known_folder_from_head("C:"), None);

        assert_eq!(registry_value_name(KnownFolder::Desktop), Some("Desktop"));
        assert_eq!(
            registry_value_name(KnownFolder::Downloads),
            Some("{374DE290-123F-4565-9164-39C4925E467B}")
        );
        assert_eq!(registry_value_name(KnownFolder::Documents), Some("Personal"));
        assert_eq!(registry_value_name(KnownFolder::Pictures), Some("My Pictures"));
        assert_eq!(registry_value_name(KnownFolder::Music), Some("My Music"));
        assert_eq!(registry_value_name(KnownFolder::Videos), Some("My Video"));
        assert_eq!(registry_value_name(KnownFolder::Home), None);
    }

    #[test]
    fn expand_env_vars_handles_percent_vars_case_insensitively() {
        let env = |k: &str| match k.to_ascii_lowercase().as_str() {
            "userprofile" => Some(r"C:\Users\koharu".to_string()),
            _ => None,
        };
        assert_eq!(
            expand_env_vars(r"%USERPROFILE%\OneDrive\바탕 화면", &env),
            r"C:\Users\koharu\OneDrive\바탕 화면"
        );
        assert_eq!(
            expand_env_vars(r"%userprofile%\Desktop\hello.txt", &env),
            r"C:\Users\koharu\Desktop\hello.txt"
        );
        // Unknown variables and stray percent signs stay intact
        assert_eq!(expand_env_vars(r"%NOPE%\x", &env), r"%NOPE%\x");
        assert_eq!(expand_env_vars("50% done", &env), "50% done");
        assert_eq!(expand_env_vars("no vars", &env), "no vars");
    }

    #[test]
    fn windows_known_folder_trusts_os_then_registry_then_profile_fallback() {
        let profile = temp_dir("known");
        let env = |k: &str| match k.to_ascii_lowercase().as_str() {
            "userprofile" => Some(profile.to_string_lossy().to_string()),
            _ => None,
        };
        let exists = |p: &Path| p.exists();

        // 1) SHGetKnownFolderPath result wins, even with a space in 바탕 화면 and a ghost OneDrive dir present.
        fs::create_dir_all(profile.join("OneDrive").join("Desktop")).unwrap();
        fs::create_dir_all(profile.join("Desktop")).unwrap();
        let os_path = profile.join("OneDrive").join("바탕 화면");
        let os_str = os_path.to_string_lossy().to_string();
        assert_eq!(
            resolve_windows_known_folder(
                KnownFolder::Desktop,
                &profile,
                Some(&os_str),
                Some(r"%USERPROFILE%\Desktop"),
                &env,
                &exists
            ),
            os_path
        );

        // 2) Registry REG_EXPAND_SZ value (expanded) when the API returns nothing.
        assert_eq!(
            resolve_windows_known_folder(
                KnownFolder::Desktop,
                &profile,
                None,
                Some(r"%USERPROFILE%\Desktop"),
                &env,
                &exists
            ),
            PathBuf::from(format!("{}\\Desktop", profile.display()))
        );
        assert_eq!(
            resolve_windows_known_folder(
                KnownFolder::Desktop,
                &profile,
                None,
                Some(r"%USERPROFILE%\OneDrive\바탕 화면"),
                &env,
                &exists
            ),
            PathBuf::from(format!("{}\\OneDrive\\바탕 화면", profile.display()))
        );

        // 3) Fallback with a ghost OneDrive\Desktop on disk: %USERPROFILE%\Desktop wins.
        let ghost_profile = temp_dir("ghost");
        fs::create_dir_all(ghost_profile.join("OneDrive").join("Desktop")).unwrap();
        fs::create_dir_all(ghost_profile.join("Desktop")).unwrap();
        assert_eq!(
            resolve_windows_known_folder(KnownFolder::Desktop, &ghost_profile, None, None, &env, &exists),
            ghost_profile.join("Desktop")
        );
        // Only OneDrive leftovers exist (Desktop missing) → still resolves to the leftover, never panics.
        fs::remove_dir_all(ghost_profile.join("Desktop")).unwrap();
        assert_eq!(
            resolve_windows_known_folder(KnownFolder::Desktop, &ghost_profile, None, None, &env, &exists),
            ghost_profile.join("OneDrive").join("Desktop")
        );
        // Nothing exists → default %USERPROFILE%\Desktop (never OneDrive).
        let empty_profile = temp_dir("empty");
        assert_eq!(
            resolve_windows_known_folder(KnownFolder::Desktop, &empty_profile, None, None, &env, &exists),
            empty_profile.join("Desktop")
        );
        let _ = fs::remove_dir_all(&profile);
        let _ = fs::remove_dir_all(&ghost_profile);
        let _ = fs::remove_dir_all(&empty_profile);
    }

    #[test]
    fn fallback_prefers_userprofile_desktop_over_ghost_onedrive() {
        let profile = temp_dir("fallback");
        fs::create_dir_all(profile.join("OneDrive").join("Desktop")).unwrap();
        fs::create_dir_all(profile.join("Desktop")).unwrap();
        let exists = |p: &Path| p.exists();
        assert_eq!(
            resolve_special_folder("바탕화면/hello.txt", &profile, &exists).unwrap(),
            profile.join("Desktop").join("hello.txt")
        );
        assert_eq!(
            resolve_special_folder("바탕 화면/hello.txt", &profile, &exists).unwrap(),
            profile.join("Desktop").join("hello.txt")
        );
        // Korean localized Desktop folder at %USERPROFILE%\바탕 화면 is used when that is the one that exists.
        fs::remove_dir_all(profile.join("Desktop")).unwrap();
        fs::create_dir_all(profile.join("바탕 화면")).unwrap();
        assert_eq!(
            resolve_special_folder("바탕화면/hello.txt", &profile, &exists).unwrap(),
            profile.join("바탕 화면").join("hello.txt")
        );
        let _ = fs::remove_dir_all(&profile);
    }

    #[test]
    fn known_folder_api_lookup_overrides_fallback_for_spaced_desktop() {
        let profile = temp_dir("knownapi");
        fs::create_dir_all(profile.join("Desktop")).unwrap();
        let real_desktop = profile.join("OneDrive").join("바탕 화면");
        let lookup = |kind: KnownFolder| -> Option<PathBuf> {
            match kind {
                KnownFolder::Desktop => Some(real_desktop.clone()),
                _ => None,
            }
        };
        let exists = |p: &Path| p.exists();
        // "바탕 화면/hello.txt" (with a space!) resolves to the real desktop handed over by Windows,
        // ahead of the %USERPROFILE%\Desktop fallback.
        assert_eq!(
            resolve_special_folder_with("바탕 화면/hello.txt", &profile, &exists, &lookup).unwrap(),
            real_desktop.join("hello.txt")
        );
        assert_eq!(
            resolve_special_folder_with("바탕화면/hello.txt", &profile, &exists, &lookup).unwrap(),
            real_desktop.join("hello.txt")
        );
        // Explicit OneDrive path input still points inside <profile>\OneDrive.
        assert_eq!(
            resolve_special_folder_with(r"OneDrive\바탕 화면\hello.txt", &profile, &exists, &lookup).unwrap(),
            real_desktop.join("hello.txt")
        );
        let _ = fs::remove_dir_all(&profile);
    }

    // ------------------------------------------------------------ v7.1.0 app.launch aliases

    #[test]
    fn resolves_korean_and_english_app_aliases() {
        assert_eq!(resolve_app_alias("디스코드"), Some("discord"));
        assert_eq!(resolve_app_alias("디코"), Some("discord"));
        assert_eq!(resolve_app_alias("  Discord  "), Some("discord"));
        assert_eq!(resolve_app_alias("디스코드를"), Some("discord"));
        assert_eq!(resolve_app_alias("크롬"), Some("chrome"));
        assert_eq!(resolve_app_alias("카톡"), Some("kakaotalk"));
        assert_eq!(resolve_app_alias("메모장"), Some("notepad"));
        assert_eq!(resolve_app_alias("VS Code"), Some("code"));
        assert_eq!(resolve_app_alias("windows settings"), Some("ms-settings:"));
        assert_eq!(resolve_app_alias("작업 관리자"), Some("taskmgr"));
        assert_eq!(resolve_app_alias("스포티파이"), Some("spotify"));
        assert_eq!(resolve_app_alias("포토샵"), None);
        assert_eq!(resolve_app_alias("discord.exe"), Some("discord"));
    }

    #[test]
    fn picks_best_start_menu_shortcut() {
        let names: Vec<String> = ["Discord", "Discord PTB", "Google Chrome", "KakaoTalk", "메모장", "Visual Studio Code"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        assert_eq!(pick_shortcut_name(&["discord".into()], &names), Some(0));
        assert_eq!(pick_shortcut_name(&["chrome".into()], &names), Some(2));
        assert_eq!(pick_shortcut_name(&["카카오톡".into(), "kakaotalk".into()], &names), Some(3));
        assert_eq!(pick_shortcut_name(&["메모".into()], &names), Some(4));
        let q = shortcut_queries("vscode", Some("code"));
        assert_eq!(pick_shortcut_name(&q, &names), Some(5));
        assert_eq!(pick_shortcut_name(&["포토샵".into()], &names), None);
        // A 1-char query never matches
        assert_eq!(pick_shortcut_name(&["d".into()], &names), None);
    }

    #[test]
    fn known_app_paths_and_protocol_uris() {
        let env = |k: &str| match k {
            "LOCALAPPDATA" => Some("C:\\Users\\u\\AppData\\Local".to_string()),
            "PROGRAMFILES" => Some("C:\\PF".to_string()),
            "SystemRoot" => Some("C:\\Windows".to_string()),
            _ => None,
        };
        let discord = known_install_paths("discord", &env);
        assert!(discord[0].ends_with(Path::new("Discord").join("Update.exe")));
        let chrome = known_install_paths("chrome", &env);
        assert!(chrome.iter().any(|p| p.ends_with("chrome.exe")));
        let notepad = known_install_paths("notepad", &env);
        assert!(notepad.iter().any(|p| p.ends_with(Path::new("System32").join("notepad.exe"))));

        assert!(is_protocol_uri("ms-settings:"));
        assert!(is_protocol_uri("discord://"));
        assert!(is_protocol_uri("spotify:"));
        assert!(!is_protocol_uri("C:\\Windows"));
        assert!(!is_protocol_uri("notepad.exe"));
        assert!(!is_protocol_uri("a b:c"));
        assert!(!is_protocol_uri("1abc:foo"));
    }
}
