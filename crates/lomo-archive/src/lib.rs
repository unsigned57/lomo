//! Streaming annual PAX tar volumes and their BLAKE3 manifests.

mod reader;
mod writer;

use std::io::{self, BufRead, Read, Write};
use std::path::{Path, PathBuf};

use lomo_core::{ErrorCategory, LomoError, RetryDisposition};
use lomo_workspace::{
    IMAGES_ROOT_NAME, MEDIA_ROOT_NAME, MediaClass, VOICE_ROOT_NAME, WorkspaceRelativePath,
    attachment_media_class,
};
use serde::{Deserialize, Serialize, de::DeserializeOwned};

pub use reader::{
    VerifiedArchiveFile, restore_received_files, restore_received_volumes_with_control,
    restore_volumes, restore_volumes_with_control,
};
pub use writer::{VolumeHandoff, VolumeWriter};

const FORMAT_V1: &[u8] = b"lomo-pax-volumes-v1\n";
const FORMAT: &[u8] = b"lomo-pax-volumes-v2\n";
const FORMAT_COMPRESSED: &[u8] = b"lomo-pax-volumes-v3\n";
const MANIFEST: &str = "manifest.ndjson";
const CONTROL_FILE: &str = "control.db";
const CONTROL_VOLUME: &str = "archive-control";
const MAX_METADATA_BYTES: u64 = 32 * 1024;
const TAR_END_BYTES: usize = 1024;
const ZSTD_WINDOW_LOG: u32 = 23;

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct ArchiveRecord {
    volumes: u64,
    entries: u64,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct EntryRecord {
    path: String,
    bytes: u64,
    blake3: String,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct VolumeRecord {
    name: String,
    entries: u64,
    tar_bytes: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    zstd_bytes: Option<u64>,
    #[serde(skip)]
    media_only: bool,
}

impl VolumeRecord {
    const fn data_suffix(&self) -> &'static str {
        if self.zstd_bytes.is_some() {
            "tar.zst"
        } else {
            "tar"
        }
    }

    fn stored_bytes(&self) -> u64 {
        self.zstd_bytes.unwrap_or(self.tar_bytes)
    }

    const fn suffixes(&self) -> [&'static str; 2] {
        [self.data_suffix(), "ndjson"]
    }
}

fn checked_path(raw: &str) -> Result<WorkspaceRelativePath, LomoError> {
    let path = WorkspaceRelativePath::parse(raw)?;
    if !includes(raw) || raw.split('/').any(invalid_windows_segment) {
        return Err(invalid("path is outside the portable archive lanes"));
    }
    Ok(path)
}

fn invalid_windows_segment(segment: &str) -> bool {
    if segment.ends_with([' ', '.']) || segment.contains([':', '*', '?', '"', '<', '>', '|']) {
        return true;
    }
    let stem = segment
        .split_once('.')
        .map_or(segment, |(stem, _)| stem)
        .to_ascii_uppercase();
    matches!(
        stem.as_str(),
        "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$"
    ) || ["COM", "LPT"].into_iter().any(|prefix| {
        stem.strip_prefix(prefix).is_some_and(|suffix| {
            matches!(
                suffix,
                "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³"
            )
        })
    })
}

/// Reports whether a subtree can contain portable entries.
#[must_use]
pub fn includes_directory(path: &str) -> bool {
    let mut parts = path.split('/');
    let Some(first) = parts.next() else {
        return false;
    };
    !first.is_empty()
        && (!first.starts_with('.') || first == ".trash")
        && parts.all(|part| !part.starts_with('.'))
}

/// Reports whether a workspace file belongs in a portable volume.
#[must_use]
pub fn includes(path: &str) -> bool {
    if !includes_directory(path) {
        return false;
    }
    is_text(path)
        || lomo_workspace::layout::is_year_media(path)
        || attachment_media_class(path) != MediaClass::File
        || path.split_once('/').is_some_and(|(root, _)| {
            matches!(root, IMAGES_ROOT_NAME | MEDIA_ROOT_NAME | VOICE_ROOT_NAME)
        })
}

fn is_text(path: &str) -> bool {
    Path::new(path)
        .extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("md"))
        || lomo_workspace::is_trash_record_path(path)
}

fn archive_path_cmp(left: &str, right: &str) -> std::cmp::Ordering {
    left.split('/').cmp(right.split('/'))
}

/// Calendar year used for a portable archive path, if it has a dated component.
#[must_use]
pub fn archive_year(path: &str) -> Option<&str> {
    path.split('/').find_map(|part| {
        let year = part.get(..4)?;
        let tail = part.get(4..)?;
        (year.bytes().all(|byte| byte.is_ascii_digit())
            && (tail.is_empty() || tail.starts_with(['-', '_'])))
        .then_some(year)
    })
}

fn volume_name(path: &WorkspaceRelativePath) -> String {
    archive_year(path.as_str()).map_or_else(
        || "archive-undated".to_owned(),
        |year| format!("archive-{year}"),
    )
}

fn base_volume_name(name: &str) -> &str {
    name.strip_suffix("-text").unwrap_or(name)
}

fn text_volume_name(path: &WorkspaceRelativePath) -> String {
    format!("{}-text", volume_name(path))
}

fn is_volume_name(name: &str) -> bool {
    name.strip_prefix("archive-").is_some_and(|suffix| {
        suffix == "undated"
            || (suffix.len() == 4 && suffix.bytes().all(|byte| byte.is_ascii_digit()))
    })
}

fn volume_path(root: &Path, name: &str, suffix: &str) -> PathBuf {
    root.join(format!("{name}.{suffix}"))
}

fn read_line(input: &mut impl BufRead, line: &mut Vec<u8>) -> Result<bool, LomoError> {
    line.clear();
    let size = input
        .take(MAX_METADATA_BYTES + 1)
        .read_until(b'\n', line)
        .map_err(|error| io_error(&error))?;
    if size == 0 {
        return Ok(false);
    }
    if line.len() as u64 > MAX_METADATA_BYTES || !line.ends_with(b"\n") {
        return Err(invalid("archive metadata line is incomplete or too large"));
    }
    Ok(true)
}

fn read_record<T: DeserializeOwned>(line: &[u8]) -> Result<T, LomoError> {
    serde_json::from_slice(line).map_err(|error| invalid(&error.to_string()))
}

fn write_record(output: &mut impl Write, record: &impl Serialize) -> Result<(), LomoError> {
    serde_json::to_writer(&mut *output, record).map_err(|error| invalid(&error.to_string()))?;
    output.write_all(b"\n").map_err(|error| io_error(&error))
}

fn invalid(message: &str) -> LomoError {
    boundary(
        ErrorCategory::Validation,
        "archive_volume_invalid",
        RetryDisposition::Never,
        message,
    )
}

fn io_error(error: &io::Error) -> LomoError {
    boundary(
        ErrorCategory::Storage,
        "archive_volume_io_failed",
        RetryDisposition::AfterUserAction,
        &error.to_string(),
    )
}

fn boundary(
    category: ErrorCategory,
    code: &str,
    retry: RetryDisposition,
    detail: &str,
) -> LomoError {
    let detail = detail
        .get(..detail.floor_char_boundary(2048))
        .unwrap_or(detail);
    LomoError::from_platform_boundary(category, code, retry, None, None, detail)
        .unwrap_or_else(|invalid_boundary| invalid_boundary)
}

fn require_new(path: &Path) -> Result<(), LomoError> {
    match std::fs::symlink_metadata(path) {
        Ok(_) => Err(invalid("archive destination already exists")),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(io_error(&error)),
    }
}

fn parent_dir(path: &Path) -> &Path {
    path.parent()
        .filter(|parent| !parent.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."))
}

struct HashReader<R> {
    input: R,
    digest: blake3::Hasher,
    count: u64,
}

impl<R> HashReader<R> {
    fn new(input: R) -> Self {
        Self {
            input,
            digest: blake3::Hasher::new(),
            count: 0,
        }
    }

    fn record(&self, path: &WorkspaceRelativePath) -> EntryRecord {
        EntryRecord {
            path: path.as_str().to_owned(),
            bytes: self.count,
            blake3: self.digest.finalize().to_hex().to_string(),
        }
    }
}

impl<R: Read> Read for HashReader<R> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let count = self.input.read(buffer)?;
        let bytes = buffer
            .get(..count)
            .ok_or_else(|| io::Error::other("reader returned an invalid count"))?;
        self.digest.update(bytes);
        self.count += count as u64;
        Ok(count)
    }
}
