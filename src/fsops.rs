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

pub fn expand_path(raw: &str) -> Result<PathBuf, CmdError> {
    let trimmed = raw.trim().trim_matches('"');
    if trimmed.is_empty() {
        return Err(CmdError::invalid("path 가 비어 있습니다."));
    }
    let expanded = if trimmed == "~" {
        home_dir().ok_or_else(|| CmdError::new("io_error", "홈 디렉터리를 찾지 못했습니다."))?
    } else if let Some(rest) = trimmed.strip_prefix("~/").or_else(|| trimmed.strip_prefix("~\\")) {
        home_dir()
            .ok_or_else(|| CmdError::new("io_error", "홈 디렉터리를 찾지 못했습니다."))?
            .join(rest)
    } else {
        PathBuf::from(trimmed)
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
    Ok(json!({ "path": path.to_string_lossy(), "bytes": content.len() }))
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
    let existed = path.is_dir();
    if path.exists() && !existed {
        return Err(CmdError::new("already_exists", "같은 이름의 파일이 이미 있습니다."));
    }
    fs::create_dir_all(&path).map_err(|e| io_err("디렉터리를 만들지 못했습니다", e))?;
    Ok(json!({ "path": path.to_string_lossy(), "created": !existed }))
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
    let expanded = expand_path(target_raw).unwrap_or_else(|_| PathBuf::from(target_raw));
    let target = if expanded.exists() || target_raw.contains(['/', '\\']) {
        expanded.to_string_lossy().to_string()
    } else {
        target_raw.to_string()
    };
    let is_document_or_shortcut = target_raw
        .to_ascii_lowercase()
        .ends_with(".lnk")
        || Path::new(&target).is_dir()
        || !Path::new(&target).to_string_lossy().to_ascii_lowercase().ends_with(".exe");

    #[cfg(windows)]
    {
        if is_document_or_shortcut && Path::new(&target).exists() {
            // Explorer "start" handles .lnk, folders and document associations.
            let mut cmd = std::process::Command::new("cmd.exe");
            cmd.args(["/D", "/C", "start", "", &target]);
            cmd.args(&extra_args);
            platform::hide_console(&mut cmd);
            cmd.stdin(std::process::Stdio::null())
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null());
            cmd.spawn()
                .map_err(|e| CmdError::new("launch_failed", format!("앱을 실행하지 못했습니다: {e}")))?;
            return Ok(json!({ "target": target, "kind": "shell-start" }));
        }
        let mut cmd = std::process::Command::new(&target);
        cmd.args(&extra_args)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        let child = cmd
            .spawn()
            .map_err(|e| CmdError::new("launch_failed", format!("앱을 실행하지 못했습니다: {e}")))?;
        let pid = child.id();
        // Do not wait for GUI apps; just release the handle.
        drop(child);
        Ok(json!({ "target": target, "pid": pid, "kind": "spawn" }))
    }
    #[cfg(not(windows))]
    {
        let _ = is_document_or_shortcut;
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
}
