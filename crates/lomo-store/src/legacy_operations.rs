//! Old operation journals are read only for retention at store open. There is
//! no legacy writer. All fields still need to decode before deletion is safe.

use std::fs;
use std::path::Path;
use std::time::{Duration, SystemTime};

use lomo_core::{ErrorCategory, LomoError};
use lomo_workspace::{LomoLayoutVersion, LomoRecordKind, WorkspaceLayout, read_record};
use serde::Deserialize;

use crate::error::storage;

const RETENTION: Duration = Duration::from_hours(30 * 24);

pub fn cleanup_expired_operations(root: &Path) -> Result<(), LomoError> {
    let folder = WorkspaceLayout::for_workspace_with_layout(root, LomoLayoutVersion::V1).operations;
    let list_failed = |e: std::io::Error| storage("operations_list_failed", &e.to_string());
    let entries = match fs::read_dir(folder) {
        Ok(entries) => entries,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(list_failed(e)),
    };
    let now = SystemTime::now();
    for entry in entries {
        let entry = entry.map_err(list_failed)?;
        let path = entry.path();
        if path.extension().is_none_or(|ext| ext != "rec") {
            continue;
        }
        let meta = entry
            .metadata()
            .map_err(|e| storage("operations_meta_failed", &e.to_string()))?;
        if !meta.is_file() {
            continue;
        }
        let modified = meta
            .modified()
            .map_err(|e| storage("operations_meta_failed", &e.to_string()))?;
        if now
            .duration_since(modified)
            .is_ok_and(|age| age >= RETENTION)
            && is_committed(&path)?
        {
            fs::remove_file(&path)
                .map_err(|e| storage("operations_cleanup_failed", &e.to_string()))?;
        }
    }
    Ok(())
}

// A damaged, mismatched or unrecognized record remains available for recovery.
fn is_committed(path: &Path) -> Result<bool, LomoError> {
    let record = match read_record(path) {
        Ok(record) => record.payload,
        Err(error) if error.category() == ErrorCategory::Storage => return Err(error),
        Err(_) => return Ok(false),
    };
    Ok(record.kind == LomoRecordKind::Operation
        && serde_json::from_str::<LegacyOperation>(&record.body_json).is_ok_and(|op| {
            matches!(op.status, OperationStatus::Committed)
                && !op.operation_id.is_empty()
                && op.operation_id == record.record_id
                && !op.memo_id.is_empty()
        }))
}

#[derive(Deserialize)]
struct LegacyOperation {
    operation_id: String,
    #[serde(rename = "command")]
    _command: MemoCommandKind,
    memo_id: String,
    #[serde(rename = "expected_revision")]
    _expected_revision: u64,
    #[serde(rename = "expected_fingerprint")]
    _expected_fingerprint: Option<String>,
    #[serde(rename = "content")]
    _content: Option<String>,
    #[serde(rename = "tags")]
    _tags: Vec<String>,
    #[serde(rename = "pin")]
    _pin: Option<bool>,
    #[serde(rename = "created_at_ms", default)]
    _created_at_ms: Option<i64>,
    status: OperationStatus,
    #[serde(rename = "content_revision_after")]
    _content_revision_after: Option<u64>,
    #[serde(rename = "file_fingerprint_after")]
    _file_fingerprint_after: Option<String>,
    #[serde(rename = "core_revision_after", default)]
    _core_revision_after: Option<u64>,
    #[serde(rename = "event_sequence_after", default)]
    _event_sequence_after: Option<u64>,
    #[serde(rename = "pending_promotes", default)]
    _pending_promotes: Vec<lomo_media::PromotePlan>,
    #[serde(rename = "batch_targets", default)]
    _batch_targets: Vec<BatchDeleteTarget>,
    #[serde(rename = "batch_deleted_files", default)]
    _batch_deleted_files: Vec<String>,
    #[serde(rename = "batch_reminder_sets", default)]
    _batch_reminder_sets: Vec<BatchDeleteReminderSet>,
    #[serde(rename = "trashed_at_ms", default)]
    _trashed_at_ms: Option<i64>,
}

/// CAS facts required to permanently delete one memo as part of a batch.
#[derive(Deserialize)]
struct BatchDeleteTarget {
    #[serde(rename = "memo_id")]
    _memo_id: String,
    #[serde(rename = "source_path")]
    _source_path: String,
    #[serde(rename = "expected_revision")]
    _expected_revision: u64,
    #[serde(rename = "expected_fingerprint")]
    _expected_fingerprint: String,
}

/// Reminder identities observed before a batch permanently deletes a memo.
#[derive(Deserialize)]
struct BatchDeleteReminderSet {
    #[serde(rename = "memo_id")]
    _memo_id: String,
    #[serde(rename = "reminder_ids")]
    _reminder_ids: Vec<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum MemoCommandKind {
    Create,
    Update,
    Delete,
    PermanentDelete,
    Restore,
    Pin,
    Unpin,
    HistoryRestore,
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum OperationStatus {
    IntentAppended,
    HistoryAppended,
    FilesCommitted,
    ProjectionCommitted,
    Committed,
}
