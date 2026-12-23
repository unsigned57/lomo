//! Durable control helpers retained around layout head validation, history projection, and
//! Markdown trash snapshots after migrating `.lomo/{identity,state,history,purged}` into
//! `control.db`.

use lomo_core::{LomoError, RelativeWorkspacePath};
use lomo_workspace::{HistoryRevisionV2, LomoLayoutVersion};

use crate::workspace_io::WorkspaceIo;

pub fn validate_workspace_layout(io: &WorkspaceIo<'_>) -> Result<(), LomoError> {
    let path = RelativeWorkspacePath::parse(lomo_workspace::layout::relative::LAYOUT_HEAD)?;
    if let Some(snapshot) = io.read(&path)? {
        LomoLayoutVersion::decode_head(&snapshot.bytes)?;
    }
    Ok(())
}

pub fn history_projection(revision: HistoryRevisionV2) -> lomo_store::ScannedHistoryProjection {
    lomo_store::ScannedHistoryProjection {
        memo_id: revision.memo_id,
        record_id: revision.revision_id.as_str().to_owned(),
        revision: revision.generation,
        created_at_ms: revision.created_at_ms,
        content: revision.content,
        file_fingerprint: revision.content_digest,
    }
}

/// Freezes a trash snapshot from the canonical memo projection used by the same publication.
pub fn trash_snapshot(
    projection: &lomo_store::ScannedMemoProjection,
    time_part: &str,
    trashed_at_ms: i64,
) -> Result<lomo_workspace::TrashRecordV1, LomoError> {
    lomo_workspace::TrashRecordV1::try_new(lomo_workspace::TrashRecordCreate {
        memo_id: projection.memo_id.clone(),
        source_path: projection.source_path.clone(),
        time_part: time_part.to_owned(),
        source_fingerprint: projection.file_fingerprint.clone(),
        chronology_epoch_ms: projection.chronology_epoch_ms,
        trashed_at_ms,
        body: projection.body.clone(),
        tags: projection.tags.clone(),
        attachments: projection.attachment_paths.clone(),
        reminders: projection.reminders.clone(),
        has_todo: projection.has_todo,
        has_url: projection.has_url,
    })
}
