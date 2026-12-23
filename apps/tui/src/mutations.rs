//! Mutations are performed only by the shared application transaction API.
use crate::{
    effects::{Effect, MutationOutcome, RuntimeMessage},
    error::TuiError,
    media::{ImageClipboard, SystemClipboard},
    ops::{TuiRuntime, mint_operation_id},
};
use lomo_application::{
    CreateMemoRequest, DeleteMemoRequest, PinMemoRequest, PinPolicy, RestoreRevisionRequest,
    TrashAction, TrashMemoRequest,
    calendar::{DateFormat, journal_stamp},
};
use lomo_core::RelativeWorkspacePath;
use lomo_media::{
    ArtifactId, ContentDigest, MediaRelativePath, MediaSource, PromotePlan, StageLease,
    StageLedger, StageOwnerKind, stage_directory_of, stage_media,
};
use sha2::Digest;
use std::io::{self, Seek};

/// Revisions newest first, each with its local creation time and a one-line preview.
fn history_rows(
    runtime: &TuiRuntime,
    req: crate::model::Req,
    id: &lomo_workspace::MemoId,
) -> Result<RuntimeMessage, TuiError> {
    let page = runtime.session.list_history(id, None, 32)?;
    let time_zone = runtime.config().time_zone;
    let mut revisions = Vec::new();
    for item in page.items {
        // Snapshots written before timestamps were recorded carry no creation time.
        let stamp = if item.created_at_ms > 0 {
            let stamp = journal_stamp(item.created_at_ms, &time_zone, DateFormat::YyyyMmDdHyphen)?;
            format!(
                "{} {}",
                stamp.filename.trim_end_matches(".md"),
                stamp.time_token
            )
        } else {
            String::new()
        };
        revisions.push(crate::model::RevisionRow {
            record_id: item.record_id,
            revision: item.revision,
            stamp,
            preview: crate::menu::preview(&item.content),
        });
    }
    Ok(RuntimeMessage::History {
        req,
        id: id.clone(),
        revisions,
    })
}

/// Drops every trashed memo in one engine call: the session enumerates the trash lane and
/// commits bounded replay-safe child batches (`WorkspaceSession::empty_trash`), so there is no
/// per-memo mutation loop here. The pending token is polled inside the pass — a revoked sweep
/// reports its committed partial count instead of running to completion and discarding it (I3).
fn empty_trash(
    runtime: &TuiRuntime,
    req: crate::model::Req,
    token: &crate::model::CancelToken,
) -> Result<RuntimeMessage, TuiError> {
    let s = crate::i18n::UiStrings::detect();
    let result = runtime
        .session
        .empty_trash(
            &lomo_application::EmptyTrashRequest {
                operation_id: mint_operation_id()?,
            },
            &mut || token.is_cancelled(),
        )
        .map_err(|error| {
            TuiError::config(format!(
                "{} · {error}",
                s.text("Emptying the trash stopped", "清空回收站中断")
            ))
        })?;
    if result.cancelled {
        return Err(TuiError::config(format!(
            "{} {}",
            s.text(
                "Emptying the trash cancelled after",
                "清空回收站已取消，已删除"
            ),
            result.removed
        )));
    }
    Ok(RuntimeMessage::Mutated {
        req,
        outcome: MutationOutcome::TrashEmptied {
            removed: result.removed,
        },
    })
}

/// # Errors
/// Application, media, clipboard and process failures.
pub fn execute(
    runtime: &TuiRuntime,
    effect: &Effect,
    token: &crate::model::CancelToken,
) -> Result<RuntimeMessage, TuiError> {
    let req = effect.req();
    // Every arm names the store outcome it just committed — the receipt is a
    // typed `Mutated`, so the status line says "Pinned", never a generic
    // "Saved" that could attach to any effect (I2).
    let outcome = match effect {
        Effect::ToggleTask { task, .. } => {
            runtime
                .session
                .toggle_task(mint_operation_id()?, task.target.clone())?;
            MutationOutcome::TaskToggled { done: !task.done }
        }
        Effect::Pin { id, pinned, .. } => {
            let pin = if *pinned {
                PinPolicy::Pinned { at_ms: None }
            } else {
                PinPolicy::Unpinned
            };
            runtime.session.pin_memo(PinMemoRequest::new(
                mint_operation_id()?,
                id.clone(),
                pin,
            )?)?;
            if *pinned {
                MutationOutcome::Pinned
            } else {
                MutationOutcome::Unpinned
            }
        }
        Effect::Delete { version, .. } => {
            runtime.session.delete_memo(DeleteMemoRequest {
                operation_id: mint_operation_id()?,
                version: version.clone(),
                trashed_at_ms: None,
            })?;
            MutationOutcome::Trashed
        }
        Effect::ChangeTrash {
            version, action, ..
        } => {
            runtime.session.apply_trash_action(&TrashMemoRequest {
                operation_id: mint_operation_id()?,
                version: version.clone(),
                action: *action,
            })?;
            match action {
                TrashAction::Restore => MutationOutcome::Restored,
                TrashAction::PermanentDelete => MutationOutcome::DeletedForever,
            }
        }
        Effect::History { req, id } => return history_rows(runtime, *req, id),
        Effect::EmptyTrash { req } => return empty_trash(runtime, *req, token),
        Effect::RestoreRevision {
            version,
            record_id,
            revision,
            ..
        } => {
            runtime.session.restore_revision(RestoreRevisionRequest {
                operation_id: mint_operation_id()?,
                version: version.clone(),
                record_id: record_id.clone(),
            })?;
            MutationOutcome::RevisionRestored {
                revision: *revision,
            }
        }
        Effect::ImportClipboard { .. } => {
            import_from_clipboard(runtime, &SystemClipboard)?;
            MutationOutcome::ClipboardImported
        }
        Effect::MediaSweep { .. }
        | Effect::Query(_)
        | Effect::Navigate { .. }
        | Effect::NavigateListPage { .. }
        | Effect::Bodies { .. }
        | Effect::ReadMemo { .. }
        | Effect::PersistDraft { .. }
        | Effect::CommitDraft { .. }
        | Effect::LoadImage { .. }
        | Effect::Edit { .. }
        | Effect::CommitEdit { .. }
        | Effect::CaptureEdited { .. }
        | Effect::Tags { .. }
        | Effect::Date { .. }
        | Effect::OpenAttachment { .. }
        | Effect::Reconcile { .. }
        | Effect::CheckLayout { .. }
        | Effect::Bootstrap { .. }
        | Effect::SetupConfirmed { .. }
        | Effect::ReloadConfig { .. }
        | Effect::SaveSetting { .. }
        | Effect::Refresh { .. }
        | Effect::Quit { .. } => {
            return Err(TuiError::config(
                "non-mutation effect sent to mutation executor",
            ));
        }
    };
    Ok(RuntimeMessage::Mutated { req, outcome })
}

/// Imports clipboard bytes as a new memo through staged media promotion.
/// # Errors
/// Clipboard backend, staging or transaction failures.
pub fn import_from_clipboard<C: ImageClipboard>(
    runtime: &TuiRuntime,
    clipboard: &C,
) -> Result<String, TuiError> {
    let png = clipboard.read_png().map_err(|error| match error {
        crate::media::ClipboardError::Unavailable { diagnostic }
        | crate::media::ClipboardError::Empty { diagnostic }
        | crate::media::ClipboardError::Corrupt { diagnostic } => {
            TuiError::Clipboard { diagnostic }
        }
    })?;
    import_clipboard_png(runtime, &png)
}
/// # Errors
/// PNG staging and durable memo publication failures.
pub fn import_clipboard_png(runtime: &TuiRuntime, png: &[u8]) -> Result<String, TuiError> {
    // Clipboard import is a one-shot draft: the minted operation owns the staged
    // artifact as a Draft lease from staging until the claim transfers to the
    // pending operation, so bytes stay ledger-owned between verify and commit.
    // The clipboard payload is already materialized — it stages from memory
    // (`MediaSource::Bytes`), never through a state-dir temp file (P-59).
    let media_root = &runtime.session_config.media_stage_root;
    let staged = stage_media(
        media_root,
        MediaSource::Bytes {
            bytes: png.to_vec(),
        },
        "pasted.png",
    )?;
    let stage_dir = stage_directory_of(&staged.staging_path)?;
    let operation_id = mint_operation_id()?;
    let mut ledger = StageLedger::load(&stage_dir)?;
    let draft = StageLease::new(
        ArtifactId::of_digest(&staged.digest),
        StageOwnerKind::Draft,
        operation_id.as_str(),
    )?;
    // The ledger resolves the destination against durable claims and real workspace
    // files; the returned record carries the collision-free committed path.
    let record = ledger.record(Some(&runtime.workspace), &staged, draft.clone())?;
    let relative = record.suggested_final_relative_path.clone();
    ledger.transfer(
        &stage_dir,
        &draft,
        StageLease::new(
            record.artifact_id.clone(),
            StageOwnerKind::PendingOperation,
            operation_id.as_str(),
        )?,
    )?;
    let plan = PromotePlan {
        operation_id: operation_id.as_str().to_owned(),
        staged: record.to_staged(),
        final_relative_path: MediaRelativePath::parse(&relative)?,
    };
    let created = runtime.session.create_memo(CreateMemoRequest {
        operation_id,
        relative_path: None,
        time_token: None,
        content: format!("![]({relative})"),
        expected_document_fingerprint: None,
        pinned: false,
        pending_promotes: vec![plan],
        chronology_epoch_ms: None,
        date_format: None,
        timestamp_format: None,
    })?;
    let memo = runtime
        .session
        .get_memo(&created.memo_id)?
        .ok_or_else(|| TuiError::io("clipboard memo is missing after publication"))?;
    let body = lomo_workspace::SourceBytes::try_from_str(&memo.body)?;
    let facts = lomo_workspace::project_markdown_facts(&body)?;
    let [relative] = facts.attachment_destinations() else {
        return Err(TuiError::io(
            "clipboard memo must have exactly one published attachment",
        ));
    };
    Ok(relative.projected())
}
/// Reads under the bound workspace capability and stages a private snapshot for
/// the external player. Returns the staged path for a managed spawn.
/// # Errors
/// A missing, escaped, extensionless or unreadable attachment.
pub fn stage_attachment(
    runtime: &TuiRuntime,
    path: &RelativeWorkspacePath,
) -> Result<std::path::PathBuf, TuiError> {
    // Directory resolution is the workspace law: a bare basename locates its
    // unique managed file, ambiguity errors, and the authored path stays the
    // player's extension source below.
    let resolved = lomo_application::attachment_lookup::resolve_attachment_path(
        &runtime.session_config,
        &runtime.executor,
        path,
    )?;
    let mut source = runtime.open_workspace_file(&resolved)?;
    let (digest, size) = ContentDigest::stream_from_reader(&mut source)?;
    let extension = std::path::Path::new(path.as_str())
        .extension()
        .and_then(|extension| extension.to_str())
        .ok_or_else(|| TuiError::config("attachment has no file extension"))?;
    let staged =
        runtime
            .paths
            .cache_dir
            .join(format!("attachment-{}.{}", digest.as_str(), extension));
    if staged.try_exists()? && ContentDigest::stream_from_path(&staged)? == (digest.clone(), size) {
        return Ok(staged);
    }
    source.rewind()?;
    crate::drafts::atomic_write_with(&staged, |out| {
        let mut hash = sha2::Sha256::default();
        let mut buffer = [0_u8; lomo_media::DIGEST_STREAM_CHUNK_BYTES];
        loop {
            use io::{Read, Write};
            let read = source.read(&mut buffer)?;
            if read == 0 {
                break;
            }
            let chunk = buffer
                .get(..read)
                .ok_or_else(|| TuiError::io("invalid attachment read length"))?;
            hash.update(chunk);
            out.write_all(chunk)?;
        }
        if lomo_core::hex_encode(&hash.finalize()) != digest.as_str() {
            return Err(TuiError::io("attachment changed while staging"));
        }
        Ok(())
    })?;
    Ok(staged)
}
