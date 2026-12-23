//! Staged media joins the transaction as identity plus a recoverable source, never as bytes.

use std::{
    collections::{BTreeMap, BTreeSet},
    path::Path,
};

use lomo_core::{
    LomoError, OperationId, RelativeWorkspacePath, Sha256Digest, StagedArtifactSource,
};
use lomo_media::{
    ArtifactId, ContentDigest, PromotePlan, StageLease, StageLedger, StageOwnerKind,
    stage_directory_of,
};
use lomo_store::{project_content_facts, select_pending_promotes};
use lomo_workspace::canonical_attachment_keys;

use crate::{
    error::{storage, validation},
    transaction::PlannedFile,
    workspace_io::WorkspaceIo,
};

/// Existing Markdown references remain valid source facts when their bytes are temporarily
/// unavailable or live in a separately granted media root. Only newly introduced paths require
/// a committed file or a staged promote in this transaction.
#[derive(Clone, Copy)]
pub enum AttachmentBaseline<'a> {
    NewMemo,
    ExistingMemo(&'a [String]),
}

pub fn shard_pending_attachments(
    content: &mut String,
    pending: &mut [PromotePlan],
    date: crate::calendar::CivilDate,
) -> Result<(), LomoError> {
    let selected = select_pending_promotes(content, pending)?;
    let selected_keys: BTreeSet<_> = selected
        .iter()
        .map(|plan| {
            (
                plan.final_relative_path.as_str(),
                plan.staged.digest.as_str(),
            )
        })
        .collect();
    let mut mappings = BTreeMap::new();
    for plan in pending {
        if !selected_keys.contains(&(
            plan.final_relative_path.as_str(),
            plan.staged.digest.as_str(),
        )) {
            continue;
        }
        let original = plan.final_relative_path.as_str();
        let target =
            lomo_media::sharded_media_path(&plan.staged.staging_path, original, date.year())?;
        if let Some(previous) = mappings.insert(original.to_owned(), target.as_str().to_owned())
            && previous != target.as_str()
        {
            return Err(validation(
                "ambiguous_staged_attachment",
                "multiple staged items claim the same attachment path",
            ));
        }
        plan.final_relative_path = target;
    }
    *content = lomo_workspace::remap_attachment_destinations(content, &mappings)?;
    Ok(())
}

pub fn plan_attachment_files(
    io: &WorkspaceIo<'_>,
    operation_id: &OperationId,
    content: &str,
    baseline: AttachmentBaseline<'_>,
    pending: &[PromotePlan],
) -> Result<Vec<PlannedFile>, LomoError> {
    for plan in pending {
        if plan.operation_id != operation_id.as_str() {
            return Err(validation(
                "promote_operation_id_mismatch",
                "pending promote operation_id must match the memo operation-id",
            ));
        }
    }
    let selected = select_pending_promotes(content, pending)?;
    let mut files = Vec::new();
    for plan in &selected {
        files.push(planned_attachment(plan)?);
    }
    require_referenced_attachments(io, content, baseline, &files)?;
    Ok(files)
}

/// Releases the pending-operation claim once the operation is committed. Unselected promotes
/// still carry the operation lease, so this runs over the whole request set, not just the files
/// that entered the plan.
pub fn discard_private_staging(plans: &[PromotePlan]) {
    for plan in plans {
        release_lease(
            &plan.staged.staging_path,
            plan.staged.digest.as_str(),
            StageOwnerKind::PendingOperation,
            &plan.operation_id,
        );
    }
}

/// Drops the pending-operation claim on every artifact source in a committed record. Recovery
/// reaches this through the frozen record, which carries source identity but no bytes.
pub fn release_committed_artifacts(operation_id: &OperationId, files: &[PlannedFile]) {
    for file in files {
        let PlannedFile::ArtifactWrite { source, .. } = file else {
            continue;
        };
        release_lease(
            Path::new(source.path()),
            source.digest().as_str(),
            StageOwnerKind::PendingOperation,
            operation_id.as_str(),
        );
    }
}

/// Releases a media lease, reclaiming staged bytes only when no holder remains.
/// An artifact the ledger never recorded is an orphan: unleased private stage bytes go away.
fn release_lease(staging_path: &Path, artifact: &str, kind: StageOwnerKind, owner_id: &str) {
    let Ok(stage_dir) = stage_directory_of(staging_path) else {
        return;
    };
    let Ok(mut ledger) = StageLedger::load(&stage_dir) else {
        // Fail closed: never delete bytes when the owner ledger cannot be read.
        return;
    };
    let Ok(artifact_id) = ArtifactId::parse(artifact) else {
        return;
    };
    let Ok(lease) = StageLease::new(artifact_id.clone(), kind, owner_id) else {
        return;
    };
    match ledger.release(&stage_dir, &lease) {
        Err(error) if error.code() == "media_stage_artifact_unknown" => {
            if !ledger.holds_leases(&artifact_id) && staging_path.is_file() {
                // behavior-contract: silent-result-ok: leftover unleased stage bytes are
                // orphans, not workspace authority; reclaim is best-effort.
                drop(std::fs::remove_file(staging_path));
            }
        }
        Ok(_) | Err(_) => {}
    }
}

fn validate_attachment_size(staged: &lomo_media::MediaStaged) -> Result<(), LomoError> {
    let limit = if matches!(
        staged.mime,
        lomo_media::MediaMime::VideoMp4 | lomo_media::MediaMime::VideoQuickTime
    ) {
        crate::resource::MAX_VIDEO_BYTES
    } else {
        crate::resource::MAX_FILE_BYTES
    };
    if staged.size > limit {
        return Err(crate::error::resource_limit(
            "promote_staged_too_large",
            "staged attachment exceeds the per-file budget",
        ));
    }
    Ok(())
}

fn planned_attachment(plan: &PromotePlan) -> Result<PlannedFile, LomoError> {
    let path = RelativeWorkspacePath::parse(plan.final_relative_path.as_str())?;
    validate_attachment_size(&plan.staged)?;
    let metadata = std::fs::metadata(&plan.staged.staging_path).map_err(|error| {
        storage(
            "promote_staged_missing",
            format!("staged media file is missing; body must not reference it: {error}"),
        )
    })?;
    if !metadata.is_file() {
        return Err(validation(
            "promote_staged_missing",
            "staged media path is not a regular file; body must not reference it",
        ));
    }
    // Re-hash the retained source by streaming: the plan must witness real bytes without
    // loading them into memory.
    let (digest, size) = ContentDigest::stream_from_path(&plan.staged.staging_path)?;
    if digest != plan.staged.digest || size != plan.staged.size {
        return Err(validation(
            "promote_staged_digest_mismatch",
            "staged media bytes do not match the frozen digest and size",
        ));
    }
    retain_stage_lease(plan)?;
    let source = StagedArtifactSource::new(
        plan.staged.staging_path.to_str().ok_or_else(|| {
            validation(
                "promote_staged_path_invalid",
                "staged media path is not valid UTF-8",
            )
        })?,
        plan.staged.size,
        Sha256Digest::parse(plan.staged.digest.as_str())?,
    )?;
    Ok(PlannedFile::ArtifactWrite { path, source })
}

/// Planning an artifact write claims the staged source for this operation, so the durable
/// record keeps the bytes recoverable across a crash between plan and commit.
fn retain_stage_lease(plan: &PromotePlan) -> Result<(), LomoError> {
    let stage_dir = stage_directory_of(&plan.staged.staging_path)?;
    let mut ledger = StageLedger::load(&stage_dir)?;
    let lease = StageLease::new(
        ArtifactId::of_digest(&plan.staged.digest),
        StageOwnerKind::PendingOperation,
        &plan.operation_id,
    )?;
    ledger.acquire(&plan.staged, lease)
}

fn require_referenced_attachments(
    io: &WorkspaceIo<'_>,
    content: &str,
    baseline: AttachmentBaseline<'_>,
    planned: &[PlannedFile],
) -> Result<(), LomoError> {
    let retained: BTreeSet<_> = match baseline {
        AttachmentBaseline::NewMemo => BTreeSet::new(),
        AttachmentBaseline::ExistingMemo(paths) => {
            canonical_attachment_keys(paths).into_iter().collect()
        }
    };
    let facts = project_content_facts(content)?;
    let references: BTreeSet<_> = canonical_attachment_keys(&facts.attachment_paths)
        .into_iter()
        .collect();
    for canonical in references.difference(&retained) {
        let path = RelativeWorkspacePath::parse(canonical)?;
        if planned.iter().any(|file| file.path() == &path) {
            continue;
        }
        if io.stat(&path)?.is_none() {
            return Err(validation(
                "attachment_file_missing_after_promote",
                "memo body references an attachment path that is not a committed file; refuse body/`attachment_ref`",
            ));
        }
    }
    Ok(())
}

/// Verified transfer facts. The delivery journal retains the source file until retirement.
pub struct ReceivedAttachment<'a> {
    pub reference: &'a str,
    pub name: &'a str,
    pub path: &'a Path,
    pub digest: &'a str,
    pub size: u64,
}

impl crate::session::WorkspaceSession {
    /// Imports through the same mounted destinations and write transaction as an editor save.
    /// A receipt for another device requires the files themselves to have converged.
    ///
    /// # Errors
    /// Rejects changed payloads, ambiguous references, unavailable destinations and failed writes.
    pub fn create_received_memo<'a>(
        &self,
        operation_id: OperationId,
        content: &str,
        timestamp_ms: i64,
        attachments: impl IntoIterator<Item = ReceivedAttachment<'a>>,
    ) -> Result<crate::CreateMemoResult, LomoError> {
        let mut plans = BTreeMap::new();
        let create = (|| {
            let mut remaps = BTreeMap::new();
            for incoming in attachments {
                let plan = match plans.entry(incoming.digest) {
                    std::collections::btree_map::Entry::Occupied(existing) => existing.into_mut(),
                    std::collections::btree_map::Entry::Vacant(slot) => {
                        slot.insert(self.prepare_received_media(&operation_id, &incoming)?)
                    }
                };
                let destination = plan.final_relative_path.as_str();
                if let Some(previous) =
                    remaps.insert(incoming.reference.to_owned(), destination.to_owned())
                    && previous != destination
                {
                    return Err(validation(
                        "lan_attachment_source_reference_conflict",
                        "one Markdown reference cannot name different received files",
                    ));
                }
            }
            self.create_memo(crate::CreateMemoRequest {
                operation_id,
                relative_path: None,
                time_token: None,
                content: lomo_workspace::remap_attachment_destinations(content, &remaps)?,
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: plans.values().cloned().collect(),
                chronology_epoch_ms: Some(timestamp_ms),
                date_format: None,
                timestamp_format: None,
            })
        })();
        // A frozen transaction retains its own lease. A rejected request leaves no transfer claim.
        if !plans.is_empty() {
            let _held = self.write_behind.exclusive()?;
            for plan in plans.values() {
                release_lease(
                    &plan.staged.staging_path,
                    plan.staged.digest.as_str(),
                    StageOwnerKind::IncomingTransfer,
                    &plan.operation_id,
                );
            }
        }
        let created = create?;
        self.settle_workspace()?;
        Ok(created)
    }

    fn prepare_received_media(
        &self,
        operation: &OperationId,
        file: &ReceivedAttachment<'_>,
    ) -> Result<PromotePlan, LomoError> {
        let staged = lomo_media::stage_media(
            &self.config.media_stage_root,
            lomo_media::MediaSource::DirectPath {
                path: file.path.to_owned(),
            },
            file.name,
        )?;
        if staged.digest.as_str() != file.digest || staged.size != file.size {
            return Err(validation(
                "lan_attachment_media_digest_mismatch",
                "received media no longer matches the approved bytes",
            ));
        }
        let lease = StageLease::new(
            ArtifactId::of_digest(&staged.digest),
            StageOwnerKind::IncomingTransfer,
            operation.as_str(),
        )?;
        let record = self.record_media_stage_lease(&staged, lease)?;
        Ok(PromotePlan {
            operation_id: operation.as_str().to_owned(),
            final_relative_path: lomo_media::MediaRelativePath::parse(
                &record.suggested_final_relative_path,
            )?,
            staged: record.to_staged(),
        })
    }

    /// Acquires a draft lease after resolving its destination under the mounted capability.
    ///
    /// # Errors
    /// Rejects invalid stage ownership and unavailable or conflicting destination evidence.
    pub fn record_media_stage_lease(
        &self,
        staged: &lomo_media::MediaStaged,
        lease: StageLease,
    ) -> Result<lomo_media::StageRecord, LomoError> {
        let _held = self.write_behind.exclusive()?;
        let stage_dir = stage_directory_of(&staged.staging_path)?;
        if stage_dir != lomo_media::stage_directory(&self.config.media_stage_root) {
            return Err(validation(
                "foreign_media_stage",
                "staged artifact belongs to another session root",
            ));
        }
        validate_attachment_size(staged)?;
        let mut ledger = StageLedger::load(&stage_dir)?;
        if self.workspace_layout_mode()? == Some(lomo_workspace::WorkspaceLayoutMode::Sharded) {
            // The dated destination is chosen at commit, once the memo's calendar date is known.
            return ledger.record(None, staged, lease);
        }
        let mut staged = staged.clone();
        if let Some(name) = staged.suggested_final_relative_path.strip_prefix("media/") {
            let root = if staged.mime.as_str().starts_with("audio/") {
                lomo_workspace::VOICE_ROOT_NAME
            } else {
                lomo_workspace::IMAGES_ROOT_NAME
            };
            staged.suggested_final_relative_path = format!("{root}/{name}");
        }
        ledger.record_with_probe(&staged, lease, |candidate| {
            let path = RelativeWorkspacePath::parse(candidate.as_str())?;
            let Some(inspected) = self.io().inspect(&path)? else {
                return Ok(true);
            };
            if inspected.kind() != lomo_core::DocumentKind::File
                || inspected.evidence().length() != staged.size
            {
                return Ok(false);
            }
            let Some(metadata) = self.io().stat(&path)? else {
                return Ok(true);
            };
            Ok(metadata.kind() == lomo_core::DocumentKind::File
                && metadata.evidence().length() == staged.size
                && metadata
                    .evidence()
                    .verified_digest()
                    .is_some_and(|digest| digest.as_str() == staged.digest.as_str()))
        })
    }
}
