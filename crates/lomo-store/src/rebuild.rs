//! Rebuild state machine: read-only → temp DB → batched checkpoint → integrity → atomic replace.

use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::{Path, PathBuf};

use rusqlite::{
    Connection, OpenFlags, OptionalExtension, Transaction, TransactionBehavior, params,
};
use serde::{Deserialize, Serialize};

use crate::content_facts::{
    ProjectionDigest, body_preview, count_characters, count_words, fingerprint_content,
    project_content_facts, project_reminder_references,
};
use crate::error::{busy, conflict, corruption, from_sqlite, storage, validation};
use crate::lomo_format::{MemoCommandKind, WorkspaceLayout};
use crate::open::{SQLITE_DIR_NAME, create_schema_db, database_path};
use crate::purge::list_purged_memo_ids;
use crate::transaction::{WriteGate, memo_command_scopes};
use lomo_workspace::{
    TrashRecordV1, canonical_attachment_keys, decode_trash_record, trash_record_relative_path,
};

/// Sidecar basename for the previous live DB during crash-safe replace.
const LIVE_BAK_NAME: &str = "store.db.bak";

/// Rebuild progress checkpoint.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RebuildCheckpoint {
    pub phase: RebuildPhase,
    pub scanned: u64,
    pub total_hint: u64,
    /// Isolated corrupt `.lomo` records observed during this rebuild run.
    pub isolated: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RebuildPhase {
    Starting,
    Scanning,
    Indexing,
    Integrity,
    Compare,
    Replacing,
    Complete,
}

impl RebuildPhase {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Starting => "starting",
            Self::Scanning => "scanning",
            Self::Indexing => "indexing",
            Self::Integrity => "integrity",
            Self::Compare => "compare",
            Self::Replacing => "replacing",
            Self::Complete => "complete",
        }
    }

    fn parse(raw: &str) -> Result<Self, lomo_core::LomoError> {
        match raw {
            "starting" => Ok(Self::Starting),
            "scanning" => Ok(Self::Scanning),
            "indexing" => Ok(Self::Indexing),
            "integrity" => Ok(Self::Integrity),
            "compare" => Ok(Self::Compare),
            "replacing" => Ok(Self::Replacing),
            "complete" => Ok(Self::Complete),
            _ => Err(validation(
                "invalid_rebuild_phase",
                "unknown rebuild checkpoint phase",
            )),
        }
    }
}

/// Result of a completed rebuild (includes cutover compare evidence).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RebuildResult {
    pub memos_indexed: u64,
    /// Workspace memo file count scanned during compare (`memos/` + `trash/`).
    pub file_count: u64,
    /// Attachment ref count projected after index (must match workspace-derived count).
    pub attachment_count: u64,
    /// Aggregate digest of workspace memo file fingerprints (sorted `memo_id` + fingerprint).
    pub workspace_digest: String,
    /// Aggregate digest of store projection fingerprints (sorted `memo_id` + fingerprint).
    pub store_digest: String,
    pub corrupt_lomo_isolated: u64,
    pub high_water_revision: u64,
    /// `false` when live projection fingerprints already matched workspace facts, so SQLite was
    /// not replaced and the high-water clock was not advanced.
    pub rewritten: bool,
}

/// One memo projection already parsed by the Rust workspace owner through a SAF scan.
///
/// `chronology_epoch_ms` is required source chronology resolved before this store boundary.
/// `body` is an in-memory indexing input only. The projection persists bounded preview/search
/// facts, never a Markdown file mirror.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ScannedMemoProjection {
    pub memo_id: String,
    pub source_path: String,
    #[serde(default)]
    pub time_part: String,
    pub file_fingerprint: String,
    pub chronology_epoch_ms: i64,
    pub body: String,
    pub tags: Vec<String>,
    /// Attachment destinations as scanned — workspace facts already carry the canonical
    /// projection, but this boundary also accepts durable/FFI spellings. Only destinations
    /// that name a workspace file (`canonical_attachment_path` returns `Some`) produce
    /// `attachment_ref` rows and evidence counts.
    pub attachment_paths: Vec<String>,
    pub has_todo: bool,
    pub has_url: bool,
    pub reminders: Vec<lomo_workspace::ReminderReference>,
}

/// One durable trash-record projection decoded by the Rust workspace owner.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct ScannedTrashProjection {
    pub memo: ScannedMemoProjection,
    pub trashed_at_ms: i64,
}

impl ScannedTrashProjection {
    /// Projects one decoded durable trash record into the recoverable snapshot the
    /// projection owns.
    ///
    /// The record's declared `attachments` list is payload, never evidence: attachment
    /// protection (`attachment_ref` rows and the sweep keep-set) derives from the
    /// recoverable body — the only independently verifiable source. A body the render
    /// owner cannot project fails closed instead of silently keeping an empty keep-set.
    ///
    /// # Errors
    /// Fails when the recoverable body cannot be projected for attachment extraction.
    pub fn from_record(record: &TrashRecordV1) -> Result<Self, lomo_core::LomoError> {
        let attachment_paths = project_content_facts(&record.body)?.attachment_paths;
        Ok(Self {
            memo: ScannedMemoProjection {
                memo_id: record.memo_id.clone(),
                source_path: record.source_path.clone(),
                time_part: record.time_part.clone(),
                file_fingerprint: record.source_fingerprint.clone(),
                chronology_epoch_ms: record.chronology_epoch_ms,
                body: record.body.clone(),
                tags: record.tags.clone(),
                attachment_paths,
                has_todo: record.has_todo,
                has_url: record.has_url,
                reminders: record.reminders.clone(),
            },
            trashed_at_ms: record.trashed_at_ms,
        })
    }

    /// Canonical digest over every record-decided projection fact.
    ///
    /// The digest covers the claimed source path and fingerprint, chronology, the
    /// recoverable body, the declared tag set, the attachment keys extracted from that
    /// body, the todo/url flags, the ordered reminder facts, and the trash timestamp —
    /// every field a `memo`/`memo_trash`/`attachment_ref`/`memo_tag` row commits. It is
    /// a pure function of the durable record, so a rewrite that preserves the claimed
    /// fingerprint but changes any recoverable fact still flips the digest and forces
    /// the reconcile gate to decline certification.
    ///
    /// Attachment evidence is re-derived from the body rather than the caller-supplied
    /// `attachment_paths` field so every producer — record decode, commit-time
    /// attestation, or rebuild — computes the same value from the same bytes.
    ///
    /// # Errors
    /// Fails closed when the body cannot render for attachment extraction.
    pub fn attestation_digest(&self) -> Result<String, lomo_core::LomoError> {
        let mut tags = self.memo.tags.clone();
        tags.sort();
        tags.dedup();
        let mut attachment_keys =
            canonical_attachment_keys(&project_content_facts(&self.memo.body)?.attachment_paths);
        attachment_keys.sort();
        let payload = (
            self.memo.memo_id.as_str(),
            self.memo.source_path.as_str(),
            self.memo.time_part.as_str(),
            self.memo.file_fingerprint.as_str(),
            self.memo.chronology_epoch_ms,
            self.memo.body.as_str(),
            tags,
            attachment_keys,
            self.memo.has_todo,
            self.memo.has_url,
            self.memo.reminders.as_slice(),
            self.trashed_at_ms,
        );
        let json = serde_json::to_string(&payload)
            .map_err(|error| corruption("trash_attestation_digest_failed", &error.to_string()))?;
        Ok(fingerprint_content(&json))
    }
}

/// The predicted committed row image a workspace scan certifies the projection against.
///
/// `memo_rows` carries `(memo_id, file_fingerprint, is_trashed)` — lifecycle membership
/// is a row-deciding factor, so it is part of the certification vector — and
/// `trash_attestations` carries `(memo_id, trashed_at_ms, record_digest)` for every
/// durable record's committed `memo_trash` row. `attachment_count` is the predicted
/// `attachment_ref` row count.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ScannedRowImage {
    pub memo_rows: Vec<(String, String, bool)>,
    pub trash_attestations: Vec<(String, i64, String)>,
    pub attachment_count: u64,
}

/// One durable history snapshot decoded and verified by the Rust workspace scan.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ScannedHistoryProjection {
    pub memo_id: String,
    pub record_id: String,
    pub revision: u64,
    pub created_at_ms: i64,
    pub content: String,
    pub file_fingerprint: String,
}

/// One verified workspace listing row persisted with a projection commit.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ScannedListingRow {
    pub path: String,
    pub digest: String,
}

/// Path-scoped facts admitted for an incremental projection update.
///
/// The application layer supplies only facts whose provenance is proven scoped to changed
/// workspace paths; every set is applied atomically against the live projection and the derived
/// aggregates (`stats`, lifecycle bits, listing digest) are recomputed inside the same commit.
#[derive(Debug, Clone, Default)]
pub struct ScannedIncrementalFacts {
    /// Listing rows to upsert (verified path + content digest).
    pub listing_upserts: Vec<ScannedListingRow>,
    /// Listing paths whose files disappeared.
    pub listing_removes: Vec<String>,
    /// Memo identities whose whole projection is removed before upserts run.
    pub memo_removes: Vec<String>,
    /// Rescanned active-document memos to index or update.
    pub memo_upserts: Vec<ScannedMemoProjection>,
    /// Trashed memos whose durable trash records changed.
    pub trash_upserts: Vec<ScannedTrashProjection>,
    /// Trash-claim identities a live document still attests: either re-emitted by
    /// a rescanned document this pass (`memo_upserts`), or owning a committed
    /// document-derived row that survives this apply. A committed row outside
    /// this set is the record's own earlier claim — retired before its merge so
    /// `current` can never act as attestation for it. The post-apply check uses
    /// the set to certify each merged row's canonical fingerprint.
    pub doc_attested_ids: BTreeSet<String>,
    /// Per-memo history replacements: the complete durable revision set for each owner.
    pub history_replaces: Vec<ScannedMemoHistoryReplace>,
    /// Pin facts to upsert.
    pub pin_upserts: Vec<ScannedPinProjection>,
    /// Memo identities whose pin rows are removed.
    pub pin_removes: Vec<String>,
    /// Purged tombstone identities to upsert or remove.
    pub purged_upserts: Vec<String>,
    pub purged_removes: Vec<String>,
}

impl ScannedIncrementalFacts {
    /// True when no fact set carries a change.
    #[must_use]
    pub const fn is_empty(&self) -> bool {
        self.listing_upserts.is_empty()
            && self.listing_removes.is_empty()
            && self.memo_removes.is_empty()
            && self.memo_upserts.is_empty()
            && self.trash_upserts.is_empty()
            && self.history_replaces.is_empty()
            && self.pin_upserts.is_empty()
            && self.pin_removes.is_empty()
            && self.purged_upserts.is_empty()
            && self.purged_removes.is_empty()
    }

    fn affected_memos(&self) -> BTreeSet<&str> {
        self.memo_removes
            .iter()
            .chain(&self.pin_removes)
            .chain(&self.purged_upserts)
            .chain(&self.purged_removes)
            .map(String::as_str)
            .chain(self.memo_upserts.iter().map(|memo| memo.memo_id.as_str()))
            .chain(
                self.trash_upserts
                    .iter()
                    .map(|trash| trash.memo.memo_id.as_str()),
            )
            .chain(
                self.history_replaces
                    .iter()
                    .map(|history| history.memo_id.as_str()),
            )
            .chain(self.pin_upserts.iter().map(|pin| pin.memo_id.as_str()))
            .collect()
    }
}

/// Complete durable revision set replacing one memo's history rows.
#[derive(Debug, Clone)]
pub struct ScannedMemoHistoryReplace {
    pub memo_id: String,
    pub revisions: Vec<ScannedHistoryProjection>,
}

/// One durable pin fact decoded from the workspace `.lomo` state facts.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct ScannedPinProjection {
    pub memo_id: String,
    pub pinned_at_ms: i64,
}

/// SAF mutation kind after the Android platform action has been verified.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum SafProjectionMutationKind {
    Create,
    Update,
    HistoryRestore,
    Delete,
    Restore,
    PermanentDelete,
    /// One atomic permanent delete covering a bounded target set. Unlike per-target loops, the
    /// whole batch validates and applies inside a single projection transaction and owns one
    /// durable operation receipt.
    PermanentDeleteMany,
    Pin,
    Unpin,
}

/// Facts supplied by the Rust workspace scan for a projection-only SAF commit.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SafProjectionMutation {
    pub operation_id: String,
    pub kind: SafProjectionMutationKind,
    pub memo_id: String,
    pub expected_revision: u64,
    pub expected_fingerprint: Option<String>,
    pub projection: Option<ScannedMemoProjection>,
    pub trashed_at_ms: Option<i64>,
    /// Verified per-target facts for [`SafProjectionMutationKind::PermanentDeleteMany`]; empty for
    /// every other kind. `memo_id`/`expected_revision`/`expected_fingerprint` mirror the first
    /// target so the committed receipt keeps a single primary subject.
    #[serde(default)]
    pub batch_targets: Vec<SafPermanentDeleteTarget>,
}

/// Commit facts returned after a verified SAF projection mutation.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SafProjectionCommitResult {
    pub operation_id: String,
    pub memo_id: String,
    pub core_revision: u64,
    pub event_sequence: u64,
    pub content_revision: u64,
    pub file_fingerprint: String,
    pub scopes: Vec<lomo_core::InvalidationScope>,
    pub idempotent_replay: bool,
    /// Per-target reminder facts for [`SafProjectionMutationKind::PermanentDeleteMany`]. The facts
    /// are part of the frozen mutation, so every replay path reconstructs them without re-reading
    /// the deleted projection rows.
    #[serde(default)]
    pub deleted_memos: Vec<SafPermanentDeleteMemoResult>,
}

/// Verified platform facts for one permanent-delete target.
///
/// `result_fingerprint` is the post-delete source document fingerprint used to refresh sibling
/// memo rows from the same document in the same projection transaction.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SafPermanentDeleteTarget {
    pub memo_id: String,
    pub source_path: String,
    pub expected_revision: u64,
    pub expected_fingerprint: String,
    pub result_fingerprint: String,
    /// Reminder opaque identities captured from the projection before the row is deleted. The
    /// commit re-verifies them against `reminders_json`, then the receipt echoes them so the
    /// platform scheduler can cancel alarms without a second read.
    #[serde(default)]
    pub reminder_ids: Vec<String>,
}

/// One memo's reminder identities captured before its durable row is removed.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SafPermanentDeleteMemoResult {
    pub memo_id: String,
    pub reminder_ids: Vec<String>,
}

/// Commits a verified SAF mutation into the app-private projection only.
///
/// This boundary deliberately has no workspace path and cannot write user Markdown, trash files,
/// history records, media, or `.lomo` state. User bytes must already have been committed by the
/// platform executor and represented by `projection` facts from a fresh Rust-owned scan.
///
/// # Errors
/// Commits a SAF projection mutation using an already-open store connection.
pub fn commit_saf_projection_mutation_on_connection(
    connection: &Connection,
    mutation: &SafProjectionMutation,
) -> Result<SafProjectionCommitResult, lomo_core::LomoError> {
    let history = legacy_history_projection(mutation)?;
    let mutation_json = serde_json::to_string(mutation)
        .map_err(|error| corruption("saf_mutation_digest_failed", &error.to_string()))?;
    commit_projection_publication(
        connection,
        mutation,
        history.as_ref(),
        &fingerprint_content(&mutation_json),
    )
}

pub fn commit_document_publication_on_connection(
    connection: &Connection,
    publication: &crate::DocumentPublication,
) -> Result<SafProjectionCommitResult, lomo_core::LomoError> {
    publication.validate()?;
    let json = serde_json::to_string(publication)
        .map_err(|error| corruption("publication_digest_failed", &error.to_string()))?;
    commit_projection_publication(
        connection,
        &publication.mutation,
        publication.history.as_ref(),
        &fingerprint_content(&json),
    )
}

fn legacy_history_projection(
    mutation: &SafProjectionMutation,
) -> Result<Option<ScannedHistoryProjection>, lomo_core::LomoError> {
    if !matches!(
        mutation.kind,
        SafProjectionMutationKind::Create
            | SafProjectionMutationKind::Update
            | SafProjectionMutationKind::HistoryRestore
    ) {
        return Ok(None);
    }
    let Some(projection) = &mutation.projection else {
        return Ok(None);
    };
    let revision = mutation
        .expected_revision
        .checked_add(1)
        .ok_or_else(|| validation("revision_overflow", "content revision overflow"))?;
    Ok(Some(ScannedHistoryProjection {
        memo_id: mutation.memo_id.clone(),
        record_id: format!("{}-r{revision}", mutation.memo_id),
        revision,
        created_at_ms: projection.chronology_epoch_ms,
        content: projection.body.clone(),
        file_fingerprint: projection.file_fingerprint.clone(),
    }))
}

fn find_publication_receipt(
    connection: &Connection,
    mutation: &SafProjectionMutation,
    mutation_digest: &str,
) -> Result<Option<SafProjectionCommitResult>, lomo_core::LomoError> {
    let prior = connection
        .query_row(
            "SELECT mutation_digest,memo_id,core_revision,event_sequence,content_revision,file_fingerprint \
             FROM saf_mutation_operation WHERE operation_id = ?1",
            params![&mutation.operation_id],
            |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, i64>(2)?,
                    row.get::<_, i64>(3)?,
                    row.get::<_, i64>(4)?,
                    row.get::<_, String>(5)?,
                ))
            },
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?;
    if let Some((digest, memo_id, core_revision, event_sequence, content_revision, fingerprint)) =
        prior
    {
        if digest != mutation_digest {
            return Err(validation(
                "saf_operation_conflict",
                "SAF operation id is already bound to a different mutation",
            ));
        }
        return Ok(Some(SafProjectionCommitResult {
            operation_id: mutation.operation_id.clone(),
            memo_id,
            core_revision: stored_revision(core_revision)?,
            event_sequence: stored_revision(event_sequence)?,
            content_revision: stored_revision(content_revision)?,
            file_fingerprint: fingerprint,
            scopes: saf_projection_scopes(mutation.kind),
            idempotent_replay: true,
            deleted_memos: batch_deleted_facts(mutation),
        }));
    }
    Ok(None)
}

/// Reports whether the committed-operation index already holds this operation id.
///
/// This is the durable terminal witness once the intent journal's bounded retired
/// window has evicted the operation's receipt: a committed id must expire instead of
/// re-entering planning as a fresh command.
pub fn operation_is_witnessed(
    connection: &Connection,
    operation_id: &str,
) -> Result<bool, lomo_core::LomoError> {
    connection
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM saf_mutation_operation WHERE operation_id = ?1)",
            params![operation_id],
            |row| row.get::<_, bool>(0),
        )
        .map_err(|error| from_sqlite(&error))
}

/// Rebuilds per-target reminder facts from the frozen batch mutation.
fn batch_deleted_facts(mutation: &SafProjectionMutation) -> Vec<SafPermanentDeleteMemoResult> {
    if mutation.kind != SafProjectionMutationKind::PermanentDeleteMany {
        return Vec::new();
    }
    mutation
        .batch_targets
        .iter()
        .map(|target| SafPermanentDeleteMemoResult {
            memo_id: target.memo_id.clone(),
            reminder_ids: target.reminder_ids.clone(),
        })
        .collect()
}

#[expect(
    clippy::too_many_lines,
    reason = "the SAF mutation matrix is one atomic transaction boundary"
)]
fn commit_projection_publication(
    connection: &Connection,
    mutation: &SafProjectionMutation,
    history: Option<&ScannedHistoryProjection>,
    mutation_digest: &str,
) -> Result<SafProjectionCommitResult, lomo_core::LomoError> {
    if mutation.operation_id.trim().is_empty() || mutation.operation_id.len() > 256 {
        return Err(validation(
            "invalid_saf_operation_id",
            "SAF projection operation id must be non-empty and bounded",
        ));
    }
    if mutation.memo_id.trim().is_empty() || mutation.memo_id.len() > 512 {
        return Err(validation(
            "invalid_memo_id",
            "SAF projection memo id must be non-empty and bounded",
        ));
    }
    if mutation.kind != SafProjectionMutationKind::PermanentDeleteMany
        && !mutation.batch_targets.is_empty()
    {
        return Err(validation(
            "unexpected_batch_targets",
            "batch targets are only valid for a permanent-delete batch",
        ));
    }
    match mutation.kind {
        SafProjectionMutationKind::Delete => {
            if mutation
                .trashed_at_ms
                .is_none_or(|timestamp| timestamp <= 0)
            {
                return Err(validation(
                    "invalid_trash_timestamp",
                    "SAF delete requires a positive durable trash timestamp",
                ));
            }
        }
        SafProjectionMutationKind::Create
        | SafProjectionMutationKind::Update
        | SafProjectionMutationKind::HistoryRestore
        | SafProjectionMutationKind::Restore
        | SafProjectionMutationKind::PermanentDelete
        | SafProjectionMutationKind::PermanentDeleteMany
        | SafProjectionMutationKind::Pin
        | SafProjectionMutationKind::Unpin => {
            if mutation.trashed_at_ms.is_some() {
                return Err(validation(
                    "unexpected_trash_timestamp",
                    "only SAF delete may publish a trash timestamp",
                ));
            }
        }
    }
    let transaction = connection
        .unchecked_transaction()
        .map_err(|error| from_sqlite(&error))?;
    if let Some(receipt) = find_publication_receipt(&transaction, mutation, mutation_digest)? {
        return Ok(receipt);
    }
    let current = transaction
        .query_row(
            "SELECT content_revision, file_fingerprint, source_path FROM memo WHERE memo_id = ?1",
            params![&mutation.memo_id],
            |row| {
                Ok((
                    row.get::<_, i64>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                ))
            },
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?;

    let mut deleted_memos: Vec<SafPermanentDeleteMemoResult> = Vec::new();
    let (content_revision, file_fingerprint) = match mutation.kind {
        SafProjectionMutationKind::Create => {
            let projection = mutation.projection.as_ref().ok_or_else(|| {
                validation(
                    "saf_projection_facts_missing",
                    "create/update SAF projection commit requires scanned facts",
                )
            })?;
            if projection.memo_id != mutation.memo_id {
                return Err(validation(
                    "saf_projection_memo_id_mismatch",
                    "scanned projection memo id does not match mutation",
                ));
            }
            let pending_owner: Option<Option<String>> = if current.is_some() {
                Some(
                    transaction
                        .query_row(
                            "SELECT pending_operation_id FROM memo WHERE memo_id = ?1",
                            params![&mutation.memo_id],
                            |row| row.get::<_, Option<String>>(0),
                        )
                        .map_err(|error| from_sqlite(&error))?,
                )
            } else {
                None
            };
            let pending_completion = match (&current, pending_owner) {
                (Some((_, _, source_path)), Some(owner))
                    if owner.as_deref() == Some(mutation.operation_id.as_str()) =>
                {
                    if source_path != &projection.source_path {
                        return Err(validation(
                            "saf_projection_source_path_mismatch",
                            "committed create facts do not match the begun source path",
                        ));
                    }
                    true
                }
                (Some(_), _) => {
                    return Err(validation(
                        "saf_projection_create_conflict",
                        "SAF projection create target already exists",
                    ));
                }
                (None, _) => false,
            };
            if mutation.expected_revision != 0 {
                return Err(validation(
                    "saf_projection_create_conflict",
                    "SAF projection create requires expected revision zero",
                ));
            }
            validate_scanned_projection(projection)?;
            let revision = mutation
                .expected_revision
                .checked_add(1)
                .ok_or_else(|| validation("revision_overflow", "content revision overflow"))?;
            upsert_saf_projection(&transaction, projection, revision)?;
            transaction
                .execute(
                    "UPDATE memo SET file_fingerprint=?1 WHERE source_path=?2",
                    params![&projection.file_fingerprint, &projection.source_path],
                )
                .map_err(|error| from_sqlite(&error))?;
            if pending_completion {
                transaction
                    .execute(
                        "UPDATE memo SET pending_operation_id = NULL WHERE memo_id = ?1",
                        params![&mutation.memo_id],
                    )
                    .map_err(|error| from_sqlite(&error))?;
            }
            (revision, projection.file_fingerprint.clone())
        }
        SafProjectionMutationKind::Update | SafProjectionMutationKind::HistoryRestore => {
            let projection = mutation.projection.as_ref().ok_or_else(|| {
                validation(
                    "saf_projection_facts_missing",
                    "create/update SAF projection commit requires scanned facts",
                )
            })?;
            if projection.memo_id != mutation.memo_id {
                return Err(validation(
                    "saf_projection_memo_id_mismatch",
                    "scanned projection memo id does not match mutation",
                ));
            }
            let (revision, fingerprint, _source_path) = current.as_ref().ok_or_else(|| {
                validation("memo_not_found", "SAF projection update target is absent")
            })?;
            let expected_revision = i64::try_from(mutation.expected_revision)
                .map_err(|_error| validation("revision_overflow", "revision overflow"))?;
            if *revision != expected_revision
                || mutation.expected_fingerprint.as_deref() != Some(fingerprint)
            {
                return Err(conflict(
                    "stale_snapshot",
                    "SAF projection update snapshot is stale",
                ));
            }
            validate_scanned_projection(projection)?;
            let next_revision = mutation
                .expected_revision
                .checked_add(1)
                .ok_or_else(|| validation("revision_overflow", "content revision overflow"))?;
            upsert_saf_projection(&transaction, projection, next_revision)?;
            transaction
                .execute(
                    "UPDATE memo SET file_fingerprint=?1 WHERE source_path=?2",
                    params![&projection.file_fingerprint, &projection.source_path],
                )
                .map_err(|error| from_sqlite(&error))?;
            (next_revision, projection.file_fingerprint.clone())
        }
        SafProjectionMutationKind::Delete => {
            let projection = mutation.projection.as_ref().ok_or_else(|| {
                validation(
                    "saf_projection_facts_missing",
                    "delete SAF projection commit requires the verified result fingerprint",
                )
            })?;
            if projection.memo_id != mutation.memo_id {
                return Err(validation(
                    "saf_projection_memo_id_mismatch",
                    "scanned projection memo id does not match mutation",
                ));
            }
            validate_scanned_projection(projection)?;
            let (revision, fingerprint, source_path) = current.ok_or_else(|| {
                validation("memo_not_found", "SAF projection delete target is absent")
            })?;
            let expected_revision = i64::try_from(mutation.expected_revision)
                .map_err(|_error| validation("revision_overflow", "revision overflow"))?;
            if revision != expected_revision
                || mutation.expected_fingerprint.as_deref() != Some(fingerprint.as_str())
            {
                return Err(conflict(
                    "stale_snapshot",
                    "SAF projection delete snapshot is stale",
                ));
            }
            if projection.source_path != source_path {
                return Err(validation(
                    "saf_projection_source_path_mismatch",
                    "delete projection source path does not match the current memo",
                ));
            }
            // The purge tombstone is the trash lane's suppression authority. The trash
            // record this commit already wrote to durable state is suppressed by the
            // standing tombstone, so no scan of the same facts can project a `memo_trash`
            // row — the committed image is the row's retirement, not a second tombstone.
            let tombstoned: bool = transaction
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM purged_memo WHERE memo_id=?1)",
                    params![&mutation.memo_id],
                    |row| row.get(0),
                )
                .map_err(|error| from_sqlite(&error))?;
            if tombstoned {
                delete_memo_row(&transaction, &mutation.memo_id)?;
            } else {
                transaction
                    .execute(
                        "UPDATE memo SET file_fingerprint=?1 WHERE source_path=?2",
                        params![&projection.file_fingerprint, &source_path],
                    )
                    .map_err(|error| from_sqlite(&error))?;
                let trashed_at_ms = mutation.trashed_at_ms.ok_or_else(|| {
                    validation(
                        "invalid_trash_timestamp",
                        "SAF delete requires a durable trash timestamp",
                    )
                })?;
                // Attest exactly the record this transaction wrote: the mutation
                // projection carries the same recoverable facts the session encoded,
                // so this digest is the one a later scan re-derives from the record.
                let record_digest = ScannedTrashProjection {
                    memo: projection.clone(),
                    trashed_at_ms,
                }
                .attestation_digest()?;
                transaction
                    .execute(
                        "INSERT OR REPLACE INTO memo_trash(memo_id, trashed_at_ms, record_digest) VALUES(?1, ?2, ?3)",
                        params![&mutation.memo_id, trashed_at_ms, record_digest],
                    )
                    .map_err(|error| from_sqlite(&error))?;
                transaction
                    .execute(
                        "UPDATE memo SET is_trashed=1 WHERE memo_id=?1",
                        params![&mutation.memo_id],
                    )
                    .map_err(|error| from_sqlite(&error))?;
            }
            (
                u64::try_from(revision)
                    .map_err(|_error| validation("revision_overflow", "negative revision"))?,
                projection.file_fingerprint.clone(),
            )
        }
        SafProjectionMutationKind::Restore => {
            let projection = mutation.projection.as_ref().ok_or_else(|| {
                validation(
                    "saf_projection_facts_missing",
                    "restore SAF projection commit requires verified active memo facts",
                )
            })?;
            if projection.memo_id != mutation.memo_id {
                return Err(validation(
                    "saf_projection_memo_id_mismatch",
                    "restore projection memo id does not match mutation",
                ));
            }
            validate_scanned_projection(projection)?;
            let (revision, fingerprint, source_path) = current.ok_or_else(|| {
                validation("memo_not_found", "SAF projection restore target is absent")
            })?;
            let expected_revision = i64::try_from(mutation.expected_revision)
                .map_err(|_error| validation("revision_overflow", "revision overflow"))?;
            if revision != expected_revision
                || mutation.expected_fingerprint.as_deref() != Some(fingerprint.as_str())
            {
                return Err(conflict(
                    "stale_snapshot",
                    "SAF projection restore snapshot is stale",
                ));
            }
            if projection.source_path != source_path {
                return Err(validation(
                    "saf_projection_source_path_mismatch",
                    "restore projection source path does not match the current memo",
                ));
            }
            let trashed: bool = transaction
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM memo_trash WHERE memo_id=?1)",
                    params![&mutation.memo_id],
                    |row| row.get(0),
                )
                .map_err(|error| from_sqlite(&error))?;
            if !trashed {
                return Err(validation(
                    "memo_not_trashed",
                    "SAF restore requires a memo currently projected in trash",
                ));
            }
            let next_revision = mutation
                .expected_revision
                .checked_add(1)
                .ok_or_else(|| validation("revision_overflow", "content revision overflow"))?;
            upsert_saf_projection(&transaction, projection, next_revision)?;
            transaction
                .execute(
                    "UPDATE memo SET file_fingerprint=?1 WHERE source_path=?2",
                    params![&projection.file_fingerprint, &projection.source_path],
                )
                .map_err(|error| from_sqlite(&error))?;
            transaction
                .execute(
                    "DELETE FROM memo_trash WHERE memo_id=?1",
                    params![&mutation.memo_id],
                )
                .map_err(|error| from_sqlite(&error))?;
            transaction
                .execute(
                    "UPDATE memo SET is_trashed=0 WHERE memo_id=?1",
                    params![&mutation.memo_id],
                )
                .map_err(|error| from_sqlite(&error))?;
            (next_revision, projection.file_fingerprint.clone())
        }
        SafProjectionMutationKind::PermanentDelete => {
            let projection = mutation.projection.as_ref().ok_or_else(|| {
                validation(
                    "saf_projection_facts_missing",
                    "permanent delete requires the verified result source fingerprint",
                )
            })?;
            if projection.memo_id != mutation.memo_id {
                return Err(validation(
                    "saf_projection_memo_id_mismatch",
                    "permanent delete projection memo id does not match mutation",
                ));
            }
            validate_scanned_projection(projection)?;
            let (revision, fingerprint, source_path) = current.ok_or_else(|| {
                validation(
                    "memo_not_found",
                    "SAF projection permanent delete target is absent",
                )
            })?;
            let expected_revision = i64::try_from(mutation.expected_revision)
                .map_err(|_error| validation("revision_overflow", "revision overflow"))?;
            if revision != expected_revision
                || mutation.expected_fingerprint.as_deref() != Some(fingerprint.as_str())
            {
                return Err(conflict(
                    "stale_snapshot",
                    "SAF projection permanent delete snapshot is stale",
                ));
            }
            if projection.source_path != source_path {
                return Err(validation(
                    "saf_projection_source_path_mismatch",
                    "permanent delete source path does not match the current memo",
                ));
            }
            let trashed: bool = transaction
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM memo_trash WHERE memo_id=?1)",
                    params![&mutation.memo_id],
                    |row| row.get(0),
                )
                .map_err(|error| from_sqlite(&error))?;
            if !trashed {
                return Err(validation(
                    "memo_not_trashed",
                    "permanent delete requires a memo currently projected in trash",
                ));
            }
            transaction
                .execute(
                    "UPDATE memo SET file_fingerprint=?1 WHERE source_path=?2",
                    params![&projection.file_fingerprint, &source_path],
                )
                .map_err(|error| from_sqlite(&error))?;
            transaction
                .execute(
                    "DELETE FROM memo WHERE memo_id=?1",
                    params![&mutation.memo_id],
                )
                .map_err(|error| from_sqlite(&error))?;
            // `revision_index`/`history_attachment_ref` are file-owned rows: the durable
            // history records survive the purge, so they stay exactly as a cold rescan
            // leaves them.
            // The purge tombstone file committed alongside this mutation is the durable
            // suppression fact; project it now so `purged_memo` and `.lomo/purged/` never
            // diverge between commit and the next reconcile.
            transaction
                .execute(
                    "INSERT OR REPLACE INTO purged_memo(memo_id) VALUES(?1)",
                    params![&mutation.memo_id],
                )
                .map_err(|error| from_sqlite(&error))?;
            (
                u64::try_from(revision)
                    .map_err(|_error| validation("revision_overflow", "negative revision"))?,
                projection.file_fingerprint.clone(),
            )
        }
        SafProjectionMutationKind::PermanentDeleteMany => {
            if mutation.projection.is_some() {
                return Err(validation(
                    "unexpected_projection_facts",
                    "permanent delete batch carries per-target facts, not one projection",
                ));
            }
            let targets = &mutation.batch_targets;
            if targets.is_empty() {
                return Err(validation(
                    "empty_permanent_delete_batch",
                    "permanent delete batch must contain at least one target",
                ));
            }
            if targets.len() > MAX_PERMANENT_DELETE_BATCH_TARGETS {
                return Err(validation(
                    "permanent_delete_batch_too_large",
                    "permanent delete batch exceeds the bounded target limit",
                ));
            }
            if targets
                .first()
                .is_some_and(|first| first.memo_id != mutation.memo_id)
            {
                return Err(validation(
                    "saf_batch_subject_mismatch",
                    "batch memo identity must mirror its first target",
                ));
            }
            validate_permanent_delete_targets(targets)?;
            // Every target row is validated before any delete: a stale baseline fails the whole
            // batch without touching the projection.
            for target in targets {
                let row = transaction
                    .query_row(
                        "SELECT content_revision, file_fingerprint, source_path, reminders_json FROM memo WHERE memo_id=?1",
                        params![&target.memo_id],
                        |row| {
                            Ok((
                                row.get::<_, i64>(0)?,
                                row.get::<_, String>(1)?,
                                row.get::<_, String>(2)?,
                                row.get::<_, String>(3)?,
                            ))
                        },
                    )
                    .optional()
                    .map_err(|error| from_sqlite(&error))?
                    .ok_or_else(|| {
                        validation(
                            "memo_not_found",
                            "permanent delete batch target is absent",
                        )
                    })?;
                let expected_revision = i64::try_from(target.expected_revision)
                    .map_err(|_error| validation("revision_overflow", "revision overflow"))?;
                if row.0 != expected_revision || row.1 != target.expected_fingerprint {
                    return Err(conflict(
                        "stale_snapshot",
                        "permanent delete batch snapshot is stale",
                    ));
                }
                if row.2 != target.source_path {
                    return Err(validation(
                        "saf_projection_source_path_mismatch",
                        "permanent delete source path does not match the current memo",
                    ));
                }
                let trashed: bool = transaction
                    .query_row(
                        "SELECT EXISTS(SELECT 1 FROM memo_trash WHERE memo_id=?1)",
                        params![&target.memo_id],
                        |row| row.get(0),
                    )
                    .map_err(|error| from_sqlite(&error))?;
                if !trashed {
                    return Err(validation(
                        "memo_not_trashed",
                        "permanent delete requires a memo currently projected in trash",
                    ));
                }
                let projected_reminders: Vec<lomo_workspace::ReminderReference> =
                    serde_json::from_str(&row.3).map_err(|error| {
                        corruption(
                            "invalid_reminder_projection",
                            &format!("cannot decode reminder projection: {error}"),
                        )
                    })?;
                let projected_ids: BTreeSet<&str> = projected_reminders
                    .iter()
                    .map(|reminder| reminder.opaque_id.as_str())
                    .collect();
                let supplied_ids: BTreeSet<&str> =
                    target.reminder_ids.iter().map(String::as_str).collect();
                if projected_ids != supplied_ids {
                    return Err(conflict(
                        "stale_snapshot",
                        "permanent delete reminder facts disagree with the projection",
                    ));
                }
            }
            delete_saf_projection_rows(&transaction, targets)?;
            let mut last_revision = 0_u64;
            let mut last_fingerprint = String::new();
            for target in targets {
                last_revision = target.expected_revision;
                last_fingerprint.clone_from(&target.result_fingerprint);
                deleted_memos.push(SafPermanentDeleteMemoResult {
                    memo_id: target.memo_id.clone(),
                    reminder_ids: target.reminder_ids.clone(),
                });
            }
            (last_revision, last_fingerprint)
        }
        SafProjectionMutationKind::Pin | SafProjectionMutationKind::Unpin => {
            let (revision, fingerprint, _source_path) = current.ok_or_else(|| {
                validation("memo_not_found", "SAF projection pin target is absent")
            })?;
            let expected_revision = i64::try_from(mutation.expected_revision)
                .map_err(|_error| validation("revision_overflow", "revision overflow"))?;
            if revision != expected_revision
                || mutation.expected_fingerprint.as_deref() != Some(fingerprint.as_str())
            {
                return Err(conflict(
                    "stale_snapshot",
                    "SAF projection pin snapshot is stale",
                ));
            }
            if matches!(mutation.kind, SafProjectionMutationKind::Pin) {
                transaction
                    .execute(
                        "INSERT OR REPLACE INTO memo_pin(memo_id, pinned_at_ms) VALUES(?1, ?2)",
                        params![&mutation.memo_id, current_time_ms()?],
                    )
                    .map_err(|error| from_sqlite(&error))?;
                transaction
                    .execute(
                        "UPDATE memo SET is_pinned=1 WHERE memo_id=?1",
                        params![&mutation.memo_id],
                    )
                    .map_err(|error| from_sqlite(&error))?;
            } else {
                transaction
                    .execute(
                        "DELETE FROM memo_pin WHERE memo_id = ?1",
                        params![&mutation.memo_id],
                    )
                    .map_err(|error| from_sqlite(&error))?;
                transaction
                    .execute(
                        "UPDATE memo SET is_pinned=0 WHERE memo_id=?1",
                        params![&mutation.memo_id],
                    )
                    .map_err(|error| from_sqlite(&error))?;
            }
            (
                u64::try_from(revision)
                    .map_err(|_error| validation("revision_overflow", "negative revision"))?,
                fingerprint,
            )
        }
    };
    if let Some(history) = history {
        // Same indexer the rebuild path runs: the durable revision lands with
        // its materialized attachment references so media protection never
        // waits for the next full scan.
        index_scanned_history_revision(&transaction, history)?;
    }

    let core_revision = crate::read_meta_u64(&transaction, "high_water_revision")?
        .checked_add(1)
        .ok_or_else(|| validation("revision_overflow", "core revision overflow"))?;
    let event_sequence = crate::read_meta_u64(&transaction, "event_sequence")?
        .checked_add(1)
        .ok_or_else(|| validation("event_sequence_overflow", "event sequence overflow"))?;
    crate::write_meta_u64(&transaction, "high_water_revision", core_revision)?;
    crate::write_meta_u64(&transaction, "event_sequence", event_sequence)?;
    transaction
        .execute(
            "INSERT INTO saf_mutation_operation( \
             operation_id,mutation_digest,memo_id,core_revision,event_sequence,content_revision,file_fingerprint \
             ) VALUES(?1,?2,?3,?4,?5,?6,?7)",
            params![
                &mutation.operation_id,
                mutation_digest,
                &mutation.memo_id,
                persisted_revision(core_revision)?,
                persisted_revision(event_sequence)?,
                persisted_revision(content_revision)?,
                &file_fingerprint,
            ],
        )
        .map_err(|error| from_sqlite(&error))?;
    transaction.commit().map_err(|error| from_sqlite(&error))?;
    Ok(SafProjectionCommitResult {
        operation_id: mutation.operation_id.clone(),
        memo_id: mutation.memo_id.clone(),
        core_revision,
        event_sequence,
        content_revision,
        file_fingerprint,
        scopes: saf_projection_scopes(mutation.kind),
        idempotent_replay: false,
        deleted_memos,
    })
}

pub fn acknowledge_rebuilt_publication(
    connection: &Connection,
    publication: &crate::DocumentPublication,
    clock: crate::ProjectionClock,
    evidence: crate::RebuiltPublicationEvidence<'_>,
) -> Result<SafProjectionCommitResult, lomo_core::LomoError> {
    publication.validate()?;
    let json = serde_json::to_string(publication)
        .map_err(|error| corruption("publication_digest_failed", &error.to_string()))?;
    let digest = fingerprint_content(&json);
    let transaction = connection
        .unchecked_transaction()
        .map_err(|error| from_sqlite(&error))?;
    if let Some(receipt) = find_publication_receipt(&transaction, &publication.mutation, &digest)? {
        return Ok(receipt);
    }
    if clock.core_revision == 0
        || clock.event_sequence == 0
        || clock.core_revision > crate::read_meta_u64(&transaction, "high_water_revision")?
        || clock.event_sequence > crate::read_meta_u64(&transaction, "event_sequence")?
    {
        return Err(corruption(
            "recovery_clock_mismatch",
            "rebuild must retain the frozen operation publication clock",
        ));
    }
    let (content_revision, file_fingerprint) =
        verify_rebuilt_publication(&transaction, publication, evidence)?;
    let mutation = &publication.mutation;
    transaction.execute(
        "INSERT INTO saf_mutation_operation(operation_id,mutation_digest,memo_id,core_revision,event_sequence,content_revision,file_fingerprint) VALUES(?1,?2,?3,?4,?5,?6,?7)",
        params![&mutation.operation_id, &digest, &mutation.memo_id, persisted_revision(clock.core_revision)?,
            persisted_revision(clock.event_sequence)?, persisted_revision(content_revision)?, &file_fingerprint],
    ).map_err(|error| from_sqlite(&error))?;
    transaction.commit().map_err(|error| from_sqlite(&error))?;
    Ok(SafProjectionCommitResult {
        operation_id: mutation.operation_id.clone(),
        memo_id: mutation.memo_id.clone(),
        core_revision: clock.core_revision,
        event_sequence: clock.event_sequence,
        content_revision,
        file_fingerprint,
        scopes: saf_projection_scopes(mutation.kind),
        idempotent_replay: true,
        deleted_memos: batch_deleted_facts(mutation),
    })
}

fn publication_fingerprint(
    publication: &crate::DocumentPublication,
) -> Result<&str, lomo_core::LomoError> {
    publication
        .mutation
        .projection
        .as_ref()
        .map(|memo| memo.file_fingerprint.as_str())
        .or(publication.mutation.expected_fingerprint.as_deref())
        .ok_or_else(|| {
            corruption(
                "recovery_facts_missing",
                "publication has no source fingerprint",
            )
        })
}
fn verify_recovery_history(
    connection: &Connection,
    publication: &crate::DocumentPublication,
) -> Result<(), lomo_core::LomoError> {
    if let Some(history) = &publication.history {
        let found: bool = connection.query_row(
            "SELECT EXISTS(SELECT 1 FROM revision_index WHERE memo_id=?1 AND history_record_id=?2 AND revision=?3 AND created_at_ms=?4 AND lomo_read_body(content)=?5 AND file_fingerprint=?6)",
            params![&history.memo_id, &history.record_id, persisted_revision(history.revision)?, history.created_at_ms, &history.content, &history.file_fingerprint],
            |row| row.get(0),
        ).map_err(|error| from_sqlite(&error))?;
        if !found {
            return Err(corruption(
                "recovery_history_mismatch",
                "rebuilt history differs from the committed immutable object",
            ));
        }
    }
    Ok(())
}
fn verify_rebuilt_publication(
    connection: &Connection,
    publication: &crate::DocumentPublication,
    evidence: crate::RebuiltPublicationEvidence<'_>,
) -> Result<(u64, String), lomo_core::LomoError> {
    match evidence {
        crate::RebuiltPublicationEvidence::Current => verify_current_publication(
            connection,
            publication,
            publication_fingerprint(publication)?,
        ),
        crate::RebuiltPublicationEvidence::EditChain {
            terminal_memo,
            document_fingerprint,
        } => {
            terminal_memo.validate()?;
            let earlier = &publication.mutation;
            let terminal = &terminal_memo.mutation;
            let earlier_source = earlier.projection.as_ref().ok_or_else(|| {
                corruption("recovery_facts_missing", "edit has no source projection")
            })?;
            let terminal_source = terminal.projection.as_ref().ok_or_else(|| {
                corruption(
                    "recovery_facts_missing",
                    "terminal edit has no source projection",
                )
            })?;
            if earlier.kind != SafProjectionMutationKind::Update
                || terminal.kind != SafProjectionMutationKind::Update
                || earlier.memo_id != terminal.memo_id
                || earlier_source.source_path != terminal_source.source_path
                || earlier.expected_revision > terminal.expected_revision
            {
                return Err(corruption(
                    "recovery_projection_mismatch",
                    "edit chain does not attest this earlier publication",
                ));
            }
            verify_current_publication(connection, terminal_memo, document_fingerprint)?;
            verify_recovery_history(connection, publication)?;
            let revision = earlier
                .expected_revision
                .checked_add(1)
                .ok_or_else(|| validation("revision_overflow", "recovery revision overflow"))?;
            Ok((revision, publication_fingerprint(publication)?.to_owned()))
        }
    }
}

fn verify_current_publication(
    connection: &Connection,
    publication: &crate::DocumentPublication,
    desired_fingerprint: &str,
) -> Result<(u64, String), lomo_core::LomoError> {
    let mutation = &publication.mutation;
    let current = crate::query::get_projected_memo(connection, &mutation.memo_id)?;
    if mutation.kind == SafProjectionMutationKind::PermanentDelete && current.is_none() {
        return Ok((mutation.expected_revision, desired_fingerprint.to_owned()));
    }
    if mutation.kind == SafProjectionMutationKind::PermanentDeleteMany {
        for target in &mutation.batch_targets {
            if crate::query::get_projected_memo(connection, &target.memo_id)?.is_some() {
                return Err(corruption(
                    "recovery_projection_mismatch",
                    "rebuilt projection still contains a permanently deleted memo",
                ));
            }
        }
        let last = mutation.batch_targets.last().ok_or_else(|| {
            corruption(
                "invalid_operation_plan",
                "permanent delete batch has no targets",
            )
        })?;
        return Ok((last.expected_revision, last.result_fingerprint.clone()));
    }
    let current = current.ok_or_else(|| {
        corruption(
            "recovery_memo_missing",
            "rebuild did not produce the committed memo",
        )
    })?;
    let expected_revision = match mutation.kind {
        SafProjectionMutationKind::Create
        | SafProjectionMutationKind::Update
        | SafProjectionMutationKind::HistoryRestore
        | SafProjectionMutationKind::Restore => mutation
            .expected_revision
            .checked_add(1)
            .ok_or_else(|| validation("revision_overflow", "recovery content revision overflow"))?,
        SafProjectionMutationKind::Delete
        | SafProjectionMutationKind::Pin
        | SafProjectionMutationKind::Unpin
        | SafProjectionMutationKind::PermanentDelete
        | SafProjectionMutationKind::PermanentDeleteMany => mutation.expected_revision,
    };
    let lifecycle_matches = match mutation.kind {
        SafProjectionMutationKind::Delete => current.summary.is_trashed,
        SafProjectionMutationKind::Pin => current.summary.is_pinned && !current.summary.is_trashed,
        SafProjectionMutationKind::Unpin => {
            !current.summary.is_pinned && !current.summary.is_trashed
        }
        SafProjectionMutationKind::PermanentDelete
        | SafProjectionMutationKind::PermanentDeleteMany => false,
        SafProjectionMutationKind::Create
        | SafProjectionMutationKind::Update
        | SafProjectionMutationKind::HistoryRestore
        | SafProjectionMutationKind::Restore => !current.summary.is_trashed,
    };
    if !lifecycle_matches
        || current.summary.content_revision != expected_revision
        || current.summary.file_fingerprint != desired_fingerprint
    {
        return Err(corruption(
            "recovery_projection_mismatch",
            "rebuilt memo differs from the frozen publication",
        ));
    }
    if let Some(projection) = &mutation.projection
        && (current.body != projection.body
            || current.summary.source_path != projection.source_path)
    {
        return Err(corruption(
            "recovery_projection_mismatch",
            "rebuilt memo body or path differs from the frozen publication",
        ));
    }
    verify_recovery_history(connection, publication)?;
    Ok((expected_revision, desired_fingerprint.to_owned()))
}

/// Upper bound on targets in one permanent-delete batch. Session chunking stays far below this;
/// the bound exists so a hostile or corrupt frozen plan cannot fan out unbounded work.
const MAX_PERMANENT_DELETE_BATCH_TARGETS: usize = 4_096;
/// Upper bound on one reminder identity string.
const MAX_REMINDER_ID_LEN: usize = 512;

fn validate_permanent_delete_targets(
    targets: &[SafPermanentDeleteTarget],
) -> Result<(), lomo_core::LomoError> {
    if targets.is_empty() {
        return Err(validation(
            "empty_permanent_delete_batch",
            "permanent delete batch must contain at least one target",
        ));
    }
    if targets.len() > MAX_PERMANENT_DELETE_BATCH_TARGETS {
        return Err(validation(
            "permanent_delete_batch_too_large",
            "permanent delete batch exceeds the bounded target limit",
        ));
    }
    let mut seen = BTreeSet::new();
    let mut source_results = BTreeMap::new();
    for target in targets {
        if target.memo_id.trim().is_empty() || target.memo_id.len() > 512 {
            return Err(validation(
                "invalid_memo_id",
                "permanent delete memo identity must be non-empty and bounded",
            ));
        }
        if !seen.insert(&target.memo_id) {
            return Err(validation(
                "duplicate_permanent_delete_target",
                "permanent delete batch contains a duplicate memo identity",
            ));
        }
        if target.source_path.trim().is_empty() || target.source_path.len() > 4_096 {
            return Err(validation(
                "invalid_source_path",
                "permanent delete source path must be non-empty and bounded",
            ));
        }
        if target.expected_fingerprint.is_empty() || target.result_fingerprint.is_empty() {
            return Err(validation(
                "invalid_source_fingerprint",
                "permanent delete source fingerprints must be non-empty",
            ));
        }
        let mut reminder_ids = BTreeSet::new();
        for id in &target.reminder_ids {
            if id.trim().is_empty() || id.len() > MAX_REMINDER_ID_LEN || !reminder_ids.insert(id) {
                return Err(validation(
                    "invalid_reminder_facts",
                    "permanent delete reminder identities must be unique and bounded",
                ));
            }
        }
        if let Some(previous) =
            source_results.insert(&target.source_path, &target.result_fingerprint)
            && previous != &target.result_fingerprint
        {
            return Err(conflict(
                "saf_batch_source_fingerprint_conflict",
                "targets from one source document must share the final fingerprint",
            ));
        }
    }
    Ok(())
}

/// Removes every memo-owned projection row for a permanent-delete batch and projects the
/// tombstone each target's durable `.lomo/purged/` record carries in the same commit.
///
/// `history_attachment_ref`/`revision_index` are file-owned rows — the durable history
/// records survive the purge, so the projection keeps them exactly as a cold rescan would.
fn delete_saf_projection_rows(
    transaction: &Transaction<'_>,
    targets: &[SafPermanentDeleteTarget],
) -> Result<(), lomo_core::LomoError> {
    for target in targets {
        transaction
            .execute(
                "UPDATE memo SET file_fingerprint=?1 WHERE source_path=?2",
                params![&target.result_fingerprint, &target.source_path],
            )
            .map_err(|error| from_sqlite(&error))?;
        for table in [
            "memo",
            "memo_trash",
            "memo_pin",
            "memo_tag",
            "attachment_ref",
        ] {
            let sql = format!("DELETE FROM {table} WHERE memo_id=?1");
            transaction
                .execute(&sql, params![&target.memo_id])
                .map_err(|error| from_sqlite(&error))?;
        }
        transaction
            .execute(
                "INSERT OR REPLACE INTO purged_memo(memo_id) VALUES(?1)",
                params![&target.memo_id],
            )
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

/// Begin facts for a SAF memo create whose workspace bytes are not yet durable.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SafMemoCreateBegin {
    pub operation_id: String,
    /// Filename stem of the target day document (product filename format).
    pub date_key: String,
    /// Header time part of the appended memo block.
    pub time_part: String,
    pub chronology_epoch_ms: i64,
    pub source_path: String,
    pub body: String,
}

/// One projection publication emitted by begin/rollback, shaped for invalidation buses.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SafMemoPublication {
    pub core_revision: u64,
    pub event_sequence: u64,
    pub scopes: Vec<lomo_core::InvalidationScope>,
}

/// Result of a begun SAF memo create: the identity every later step must agree on.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SafMemoCreateBeginResult {
    pub memo_id: String,
    pub core_revision: u64,
    pub event_sequence: u64,
    pub scopes: Vec<lomo_core::InvalidationScope>,
    pub idempotent_replay: bool,
}

/// Publishes a pending create projection before durable platform I/O.
///
/// The durable memo identity is minted here as an opaque CSPRNG `MemoId` (`m_` + hex). Date key
/// and time part remain document-layout facts, never the persistent ID. The pending row is
/// ordinary queryable projection state carrying `pending_operation_id`; the commit upgrades it in
/// place and rollback removes it. Crash between begin and commit is recovered by the open-time
/// sweep (or the next rebuild), never by durable half-state.
/// Publishes a pending SAF create using an already-open projection connection.
pub fn begin_saf_memo_create_on_connection(
    connection: &Connection,
    begin: &SafMemoCreateBegin,
) -> Result<SafMemoCreateBeginResult, lomo_core::LomoError> {
    validate_saf_memo_begin(begin)?;

    let transaction = connection
        .unchecked_transaction()
        .map_err(|error| from_sqlite(&error))?;

    if let Some(memo_id) = transaction
        .query_row(
            "SELECT memo_id FROM memo WHERE pending_operation_id = ?1",
            params![&begin.operation_id],
            |row| row.get::<_, String>(0),
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?
    {
        let stored: String = transaction
            .query_row(
                "SELECT COALESCE(lomo_read_body(body), '') FROM memo WHERE memo_id = ?1",
                params![&memo_id],
                |row| row.get::<_, String>(0),
            )
            .map_err(|error| from_sqlite(&error))?;
        let pending = stored;
        if pending != begin.body {
            return Err(conflict(
                "saf_operation_conflict",
                "SAF operation id is already bound to a different begin body",
            ));
        }
        let (core_revision, event_sequence) = current_counters(&transaction)?;
        return Ok(SafMemoCreateBeginResult {
            memo_id,
            core_revision,
            event_sequence,
            scopes: saf_projection_scopes(SafProjectionMutationKind::Create),
            idempotent_replay: true,
        });
    }

    let memo_id = allocate_saf_create_identity(&transaction)?;
    insert_pending_memo_row(&transaction, begin, &memo_id)?;

    let (core_revision, event_sequence) = bump_counters(&transaction)?;
    transaction.commit().map_err(|error| from_sqlite(&error))?;
    Ok(SafMemoCreateBeginResult {
        memo_id,
        core_revision,
        event_sequence,
        scopes: saf_projection_scopes(SafProjectionMutationKind::Create),
        idempotent_replay: false,
    })
}

/// Validates begin facts at the furthest boundary before any projection state is touched.
fn validate_saf_memo_begin(begin: &SafMemoCreateBegin) -> Result<(), lomo_core::LomoError> {
    if begin.operation_id.trim().is_empty() || begin.operation_id.len() > 256 {
        return Err(validation(
            "invalid_saf_operation_id",
            "SAF projection operation id must be non-empty and bounded",
        ));
    }
    // Date/time shape belongs to the document layout, not to the durable MemoId.
    lomo_workspace::MemoIdentity::try_new(&begin.date_key, &begin.time_part, 0)?;
    if begin.chronology_epoch_ms <= 0 {
        return Err(validation(
            "invalid_memo_chronology",
            "SAF memo begin chronology must be a positive epoch millisecond",
        ));
    }
    lomo_workspace::WorkspaceRelativePath::parse(&begin.source_path)?;
    Ok(())
}

fn project_body_facts(body: &str) -> Result<(String, bool), lomo_core::LomoError> {
    let facts = project_content_facts(body)?;
    let image_urls_json = serde_json::to_string(&facts.image_urls)
        .map_err(|error| validation("invalid_image_urls_projection", &error.to_string()))?;
    Ok((image_urls_json, facts.has_open_todo))
}

fn insert_pending_memo_row(
    transaction: &Transaction<'_>,
    begin: &SafMemoCreateBegin,
    memo_id: &str,
) -> Result<(), lomo_core::LomoError> {
    let facts = project_content_facts(&begin.body)?;
    let image_urls_json = serde_json::to_string(&facts.image_urls)
        .map_err(|error| validation("invalid_image_urls_projection", &error.to_string()))?;
    let preview = body_preview(&begin.body);
    let word_count = count_words(&begin.body);
    let char_count = count_characters(&begin.body);
    let fingerprint = fingerprint_content(&begin.body);
    transaction
        .execute(
            "INSERT INTO memo( \
             memo_id,source_path,time_part,file_fingerprint,has_todo,has_open_todo,has_url,has_attachment, \
             created_at_ms,updated_at_ms,body_preview,body,word_count,char_count, \
             reminders_json,image_urls_json,content_revision,pending_operation_id,review_hash \
             ) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?9,?10,lomo_stage_body(?11),?12,?13,'[]',?14,1,?15,?16)",
            params![
                memo_id,
                &begin.source_path,
                &begin.time_part,
                &fingerprint,
                i64::from(facts.has_todo),
                i64::from(facts.has_open_todo),
                i64::from(facts.has_url),
                i64::from(!facts.attachment_paths.is_empty()),
                begin.chronology_epoch_ms,
                &preview,
                &begin.body,
                word_count,
                char_count,
                &image_urls_json,
                &begin.operation_id,
                crate::search::collector::memo_review_hash(memo_id),
            ],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

/// Removes a pending SAF create using an already-open projection connection.
pub fn rollback_saf_memo_create_on_connection(
    connection: &Connection,
    operation_id: &str,
    memo_id: &str,
) -> Result<Option<SafMemoPublication>, lomo_core::LomoError> {
    if operation_id.trim().is_empty() || operation_id.len() > 256 {
        return Err(validation(
            "invalid_saf_operation_id",
            "SAF projection operation id must be non-empty and bounded",
        ));
    }
    if memo_id.trim().is_empty() || memo_id.len() > 512 {
        return Err(validation(
            "invalid_memo_id",
            "SAF projection memo id must be non-empty and bounded",
        ));
    }
    let transaction = connection
        .unchecked_transaction()
        .map_err(|error| from_sqlite(&error))?;
    let removed = transaction
        .execute(
            "DELETE FROM memo WHERE memo_id = ?1 AND pending_operation_id = ?2",
            params![memo_id, operation_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    if removed == 0 {
        return Ok(None);
    }

    let (core_revision, event_sequence) = bump_counters(&transaction)?;
    transaction.commit().map_err(|error| from_sqlite(&error))?;
    Ok(Some(SafMemoPublication {
        core_revision,
        event_sequence,
        scopes: saf_projection_scopes(SafProjectionMutationKind::Create),
    }))
}

/// Mints an opaque CSPRNG `MemoId`. Historical date-time-ordinal IDs remain valid when already stored.
fn allocate_saf_create_identity(
    transaction: &Transaction<'_>,
) -> Result<String, lomo_core::LomoError> {
    for _ in 0..8 {
        let candidate = mint_opaque_memo_id()?;
        let exists = transaction
            .query_row(
                "SELECT 1 FROM memo WHERE memo_id = ?1",
                params![&candidate],
                |row| row.get::<_, i64>(0),
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        if exists.is_none() {
            return Ok(candidate);
        }
    }
    Err(conflict(
        "saf_projection_create_conflict",
        "CSPRNG memo identity collided repeatedly in the projection",
    ))
}

fn mint_opaque_memo_id() -> Result<String, lomo_core::LomoError> {
    let mut bytes = [0_u8; 16];
    getrandom::fill(&mut bytes).map_err(|error| {
        let diagnostic = format!("system CSPRNG getrandom failed: {error}");
        storage("csprng_read_failed", &diagnostic)
    })?;
    let hex = lomo_core::hex_encode(&bytes);
    lomo_workspace::MemoId::parse(&format!("m_{hex}")).map(|id| id.as_str().to_owned())
}

fn current_counters(transaction: &Transaction<'_>) -> Result<(u64, u64), lomo_core::LomoError> {
    Ok((
        crate::read_meta_u64(transaction, "high_water_revision")?,
        crate::read_meta_u64(transaction, "event_sequence")?,
    ))
}

fn bump_counters(transaction: &Transaction<'_>) -> Result<(u64, u64), lomo_core::LomoError> {
    let (current_revision, current_sequence) = current_counters(transaction)?;
    let core_revision = current_revision
        .checked_add(1)
        .ok_or_else(|| validation("revision_overflow", "core revision overflow"))?;
    let event_sequence = current_sequence
        .checked_add(1)
        .ok_or_else(|| validation("event_sequence_overflow", "event sequence overflow"))?;
    crate::write_meta_u64(transaction, "high_water_revision", core_revision)?;
    crate::write_meta_u64(transaction, "event_sequence", event_sequence)?;
    Ok((core_revision, event_sequence))
}

fn saf_projection_scopes(kind: SafProjectionMutationKind) -> Vec<lomo_core::InvalidationScope> {
    memo_command_scopes(match kind {
        SafProjectionMutationKind::Create => MemoCommandKind::Create,
        SafProjectionMutationKind::Update => MemoCommandKind::Update,
        SafProjectionMutationKind::HistoryRestore => MemoCommandKind::HistoryRestore,
        SafProjectionMutationKind::Delete => MemoCommandKind::Delete,
        SafProjectionMutationKind::Restore => MemoCommandKind::Restore,
        SafProjectionMutationKind::PermanentDelete
        | SafProjectionMutationKind::PermanentDeleteMany => MemoCommandKind::PermanentDelete,
        SafProjectionMutationKind::Pin => MemoCommandKind::Pin,
        SafProjectionMutationKind::Unpin => MemoCommandKind::Unpin,
    })
}

fn stored_revision(value: i64) -> Result<u64, lomo_core::LomoError> {
    u64::try_from(value)
        .map_err(|_error| corruption("invalid_saf_operation_result", "negative revision"))
}

fn persisted_revision(value: u64) -> Result<i64, lomo_core::LomoError> {
    i64::try_from(value)
        .map_err(|_error| validation("revision_overflow", "revision exceeds SQLite"))
}

fn upsert_saf_projection(
    connection: &Connection,
    projection: &ScannedMemoProjection,
    revision: u64,
) -> Result<(), lomo_core::LomoError> {
    connection
        .execute(
            "UPDATE memo SET file_fingerprint=?1 WHERE source_path=?2",
            params![&projection.file_fingerprint, &projection.source_path],
        )
        .map_err(|error| from_sqlite(&error))?;
    let existing: Option<i64> = connection
        .query_row(
            "SELECT rowid FROM memo WHERE memo_id = ?1",
            params![&projection.memo_id],
            |row| row.get(0),
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?;
    let preview = body_preview(&projection.body);
    let word_count = count_words(&projection.body);
    let char_count = count_characters(&projection.body);
    let revision_i64 = i64::try_from(revision)
        .map_err(|_error| validation("revision_overflow", "content revision overflow"))?;
    let reminders_json = serde_json::to_string(&projection.reminders)
        .map_err(|error| validation("invalid_reminder_projection", &error.to_string()))?;
    let (image_urls_json, has_open_todo) = project_body_facts(&projection.body)?;
    if existing.is_some() {
        connection
            .execute(
                "UPDATE memo SET source_path=?1,time_part=?2,file_fingerprint=?3,has_todo=?4,has_open_todo=?5,has_url=?6,has_attachment=?7,updated_at_ms=?8,body_preview=?9,body=lomo_stage_body(?10),word_count=?11,char_count=?12,content_revision=?13,reminders_json=?14,image_urls_json=?15,is_trashed=0 WHERE memo_id=?16",
                params![
                    &projection.source_path,
                    &projection.time_part,
                    &projection.file_fingerprint,
                    i64::from(projection.has_todo),
                    i64::from(has_open_todo),
                    i64::from(projection.has_url),
                    i64::from(!projection.attachment_paths.is_empty()),
                    projection.chronology_epoch_ms,
                    preview,
                    &projection.body,
                    word_count,
                    char_count,
                    revision_i64,
                    reminders_json,
                    image_urls_json,
                    &projection.memo_id,
                ],
            )
            .map_err(|error| from_sqlite(&error))?;
    } else {
        connection
            .execute(
                "INSERT INTO memo(memo_id,source_path,time_part,file_fingerprint,has_todo,has_open_todo,has_url,has_attachment,created_at_ms,updated_at_ms,body_preview,body,word_count,char_count,content_revision,reminders_json,image_urls_json,is_pinned,is_trashed,review_hash) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?9,?10,lomo_stage_body(?11),?12,?13,?14,?15,?16,0,0,?17)",
                params![
                    &projection.memo_id,
                    &projection.source_path,
                    &projection.time_part,
                    &projection.file_fingerprint,
                    i64::from(projection.has_todo),
                    i64::from(has_open_todo),
                    i64::from(projection.has_url),
                    i64::from(!projection.attachment_paths.is_empty()),
                    projection.chronology_epoch_ms,
                    preview,
                    &projection.body,
                    word_count,
                    char_count,
                    revision_i64,
                    reminders_json,
                    image_urls_json,
                    crate::search::collector::memo_review_hash(&projection.memo_id),
                ],
            )
            .map_err(|error| from_sqlite(&error))?;
    }
    connection
        .execute(
            "DELETE FROM memo_tag WHERE memo_id = ?1",
            params![&projection.memo_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    for tag in &projection.tags {
        rehydrate_tag(connection, &projection.memo_id, tag)?;
    }
    connection
        .execute(
            "DELETE FROM attachment_ref WHERE memo_id = ?1",
            params![&projection.memo_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    // Sweep protection keys attachment rows by the canonical workspace path; spellings that
    // resolve to one file (`media/./x`, `media//x`) share one key. Destinations that cannot
    // name a workspace file (external objects, root escapes) carry no key and get no row.
    for key in canonical_attachment_keys(&projection.attachment_paths) {
        connection
            .execute(
                "INSERT OR IGNORE INTO attachment_ref(memo_id, relative_path) VALUES(?1, ?2)",
                params![&projection.memo_id, &key],
            )
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn current_time_ms() -> Result<i64, lomo_core::LomoError> {
    let duration = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|error| storage("system_clock_before_epoch", &error.to_string()))?;
    i64::try_from(duration.as_millis())
        .map_err(|_error| validation("timestamp_overflow", "system time exceeds i64 epoch millis"))
}

const MAX_SAF_PROJECTION_PAGE_SIZE: usize = 256;

/// Incremental SAF projection rebuild. Pages are indexed into a temporary database and become
/// visible only after [`Self::finish`] atomically replaces the live projection.
pub struct SafProjectionRebuild {
    projection_root: PathBuf,
    live_db: PathBuf,
    temp_db: PathBuf,
    live_bak: PathBuf,
    connection: Option<Connection>,
    base_high_water_revision: u64,
    high_water_revision: u64,
    event_sequence: u64,
}

struct ScannedProjectionEvidence {
    fingerprint: String,
    /// The committed `is_trashed` bit — lifecycle membership is part of the row image
    /// the finish-time compare certifies, never a detail the evidence can drop.
    trashed: bool,
    attachment_count: u64,
    /// `(trashed_at_ms, record_digest)` committed into `memo_trash` for this identity.
    trash_attestation: Option<(i64, String)>,
}

fn write_workspace_evidence(
    connection: &Connection,
    memo_id: &str,
    evidence: ScannedProjectionEvidence,
) -> Result<(), lomo_core::LomoError> {
    let (trashed_at_ms, record_digest) = evidence.trash_attestation.unzip();
    let attachment_count = i64::try_from(evidence.attachment_count).map_err(|_overflow| {
        validation("attachment_count_overflow", "attachment count exceeds i64")
    })?;
    connection
        .execute(
            "INSERT INTO rebuild_workspace_evidence VALUES(?1,?2,?3,?4,?5,?6)
             ON CONFLICT(memo_id) DO UPDATE SET
                fingerprint=excluded.fingerprint, trashed=excluded.trashed,
                attachment_count=excluded.attachment_count,
                trashed_at_ms=excluded.trashed_at_ms,
                trash_record_digest=excluded.trash_record_digest",
            params![
                memo_id,
                evidence.fingerprint,
                evidence.trashed,
                attachment_count,
                trashed_at_ms,
                record_digest
            ],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

impl SafProjectionRebuild {
    /// Starts a new rebuild, replacing any abandoned temporary rebuild artifact.
    ///
    /// # Errors
    ///
    /// Returns storage/SQLite errors when the temporary projection cannot be created.
    pub fn begin(projection_root: &Path) -> Result<Self, lomo_core::LomoError> {
        let sqlite_dir = projection_root.join(SQLITE_DIR_NAME);
        fs::create_dir_all(&sqlite_dir).map_err(|error| {
            storage(
                "sqlite_dir_create_failed",
                &format!("cannot create SAF projection sqlite directory: {error}"),
            )
        })?;
        let live_db = database_path(projection_root);
        let temp_db = sqlite_dir.join("store.saf.rebuild.db");
        let live_bak = sqlite_dir.join(LIVE_BAK_NAME);
        let (base_high_water_revision, high_water_revision, event_sequence) =
            projection_rebuild_counters(&live_db)?;
        remove_file_if_exists(&temp_db, "stale SAF projection rebuild")?;
        remove_wal_shm(&temp_db);
        let connection = crate::open::create_bulk_projection_db(&temp_db)?;
        // The whole rebuild is one build transaction: `BEGIN IMMEDIATE` claims the write lock
        // once, each `append_*` page runs under a savepoint so a failed page rolls back without
        // touching earlier pages, and `finish` issues the single COMMIT — there is no per-page
        // fsync. Dropping the connection mid-build rolls everything back; the live database is
        // untouched until `finish_atomic_replace` promotes the committed temp file.
        connection
            .execute_batch(
                "PRAGMA temp_store = FILE;
                 BEGIN IMMEDIATE;
                 CREATE TEMP TABLE rebuild_workspace_evidence (
                     memo_id TEXT PRIMARY KEY,
                     fingerprint TEXT NOT NULL,
                     trashed INTEGER NOT NULL,
                     attachment_count INTEGER NOT NULL,
                     trashed_at_ms INTEGER,
                     trash_record_digest TEXT
                 ) WITHOUT ROWID;
                 CREATE TEMP TABLE rebuild_pin_attestation (
                     memo_id TEXT PRIMARY KEY,
                     pinned_at_ms INTEGER
                 ) WITHOUT ROWID;",
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(Self {
            projection_root: projection_root.to_path_buf(),
            live_db,
            temp_db,
            live_bak,
            connection: Some(connection),
            base_high_water_revision,
            high_water_revision,
            event_sequence,
        })
    }

    /// Appends one bounded scan page under a savepoint inside the build transaction.
    ///
    /// A failed page rolls back to the savepoint, leaving every earlier page untouched; the
    /// single COMMIT lands in [`Self::finish`].
    ///
    /// # Errors
    ///
    /// Returns validation for oversized/duplicate pages or malformed memo facts, and storage errors
    /// when the page cannot be applied.
    pub fn append_page(
        &mut self,
        memos: &[ScannedMemoProjection],
    ) -> Result<(), lomo_core::LomoError> {
        if memos.len() > MAX_SAF_PROJECTION_PAGE_SIZE {
            return Err(validation(
                "saf_projection_page_too_large",
                "SAF projection rebuild page exceeds 256 memos",
            ));
        }
        let connection = self.connection.as_mut().ok_or_else(|| {
            validation(
                "saf_projection_rebuild_closed",
                "SAF projection rebuild is already finished or aborted",
            )
        })?;
        let page = connection
            .savepoint()
            .map_err(|error| from_sqlite(&error))?;
        crate::content_db::with_batch(&page, || {
            let mut page_ids = BTreeSet::new();
            for memo in memos {
                validate_scanned_projection(memo)?;
                if !page_ids.insert(memo.memo_id.as_str()) {
                    return Err(validation(
                        "duplicate_saf_projection_memo",
                        "SAF projection page contains a duplicate memo identity",
                    ));
                }
                let exists: i64 = page
                    .query_row(
                        "SELECT COUNT(*) FROM memo WHERE memo_id=?1",
                        params![&memo.memo_id],
                        |row| row.get(0),
                    )
                    .map_err(|error| from_sqlite(&error))?;
                if exists != 0 {
                    return Err(validation(
                        "duplicate_saf_projection_memo",
                        "SAF projection rebuild received a duplicate memo identity",
                    ));
                }
                index_scanned_memo(&page, memo)?;
                write_workspace_evidence(
                    &page,
                    &memo.memo_id,
                    ScannedProjectionEvidence {
                        fingerprint: memo.file_fingerprint.clone(),
                        trashed: memo.source_path.starts_with("trash/"),
                        attachment_count: u64::try_from(
                            canonical_attachment_keys(&memo.attachment_paths).len(),
                        )
                        .map_err(|_error| {
                            validation("attachment_count_overflow", "attachment count exceeds u64")
                        })?,
                        trash_attestation: None,
                    },
                )?;
            }
            Ok(())
        })?;
        page.commit().map_err(|error| from_sqlite(&error))
    }

    /// Appends durable trash-record facts after active document pages.
    ///
    /// One active projection and one trash record for the same identity are expected: the trash
    /// snapshot owns recoverable body/semantic facts, while the current active document (or one of
    /// its siblings) owns the canonical source fingerprint.
    ///
    /// # Errors
    ///
    /// Returns validation for oversized/duplicate/malformed trash pages, inconsistent source
    /// identity, or storage errors while atomically merging the page.
    pub fn append_trash_page(
        &mut self,
        trash_memos: &[ScannedTrashProjection],
    ) -> Result<(), lomo_core::LomoError> {
        if trash_memos.len() > MAX_SAF_PROJECTION_PAGE_SIZE {
            return Err(validation(
                "saf_projection_page_too_large",
                "SAF trash projection rebuild page exceeds 256 memos",
            ));
        }
        let connection = self.connection.as_mut().ok_or_else(|| {
            validation(
                "saf_projection_rebuild_closed",
                "SAF projection rebuild is already finished or aborted",
            )
        })?;
        let page = connection
            .savepoint()
            .map_err(|error| from_sqlite(&error))?;
        crate::content_db::with_batch(&page, || {
            let mut page_ids = BTreeSet::new();
            for trash in trash_memos {
                validate_scanned_projection(&trash.memo)?;
                if trash.trashed_at_ms <= 0 {
                    return Err(validation(
                        "invalid_trash_timestamp",
                        "SAF trash timestamp must be a positive epoch millisecond",
                    ));
                }
                if !page_ids.insert(trash.memo.memo_id.as_str()) {
                    return Err(validation(
                        "duplicate_saf_trash_memo",
                        "SAF trash page contains a duplicate memo identity",
                    ));
                }
                let (memo_id, evidence) = merge_trash_projection(&page, trash)?;
                write_workspace_evidence(&page, &memo_id, evidence)?;
            }
            Ok(())
        })?;
        page.commit().map_err(|error| from_sqlite(&error))
    }

    /// Appends verified durable history snapshots to the pending projection.
    ///
    /// # Errors
    ///
    /// Returns validation for malformed/duplicate snapshots or storage failures.
    pub fn append_history_page(
        &mut self,
        revisions: &[ScannedHistoryProjection],
    ) -> Result<(), lomo_core::LomoError> {
        if revisions.len() > MAX_SAF_PROJECTION_PAGE_SIZE {
            return Err(validation(
                "saf_projection_page_too_large",
                "SAF history projection rebuild page exceeds 256 revisions",
            ));
        }
        let connection = self.connection.as_mut().ok_or_else(|| {
            validation(
                "saf_projection_rebuild_closed",
                "SAF projection rebuild is already finished or aborted",
            )
        })?;
        let page = connection
            .savepoint()
            .map_err(|error| from_sqlite(&error))?;
        crate::content_db::with_batch(&page, || {
            let mut page_ids = BTreeSet::new();
            for revision in revisions {
                if revision.memo_id.trim().is_empty()
                    || revision.record_id.is_empty()
                    || revision.revision == 0
                    || revision.created_at_ms <= 0
                    || revision.file_fingerprint.trim().is_empty()
                {
                    return Err(validation(
                        "invalid_history_projection",
                        "history projection requires memo, revision, time, and fingerprint",
                    ));
                }
                if !page_ids.insert((revision.memo_id.as_str(), revision.record_id.as_str())) {
                    return Err(validation(
                        "duplicate_saf_history_revision",
                        "SAF history page contains a duplicate revision",
                    ));
                }
                index_scanned_history_revision(&page, revision)?;
            }
            Ok(())
        })?;
        page.commit().map_err(|error| from_sqlite(&error))
    }

    /// Appends durable purge tombstone identities decoded by the workspace scan.
    ///
    /// # Errors
    /// Returns validation for oversized pages or storage failures.
    pub fn append_purged_page(&mut self, memo_ids: &[String]) -> Result<(), lomo_core::LomoError> {
        if memo_ids.len() > MAX_SAF_PROJECTION_PAGE_SIZE {
            return Err(validation(
                "saf_projection_page_too_large",
                "SAF purged projection rebuild page exceeds 256 identities",
            ));
        }
        let connection = self.connection.as_mut().ok_or_else(|| {
            validation(
                "saf_projection_rebuild_closed",
                "SAF projection rebuild is already finished or aborted",
            )
        })?;
        let page = connection
            .savepoint()
            .map_err(|error| from_sqlite(&error))?;
        let mut page_ids = BTreeSet::new();
        for memo_id in memo_ids {
            if memo_id.trim().is_empty() || !page_ids.insert(memo_id.as_str()) {
                return Err(validation(
                    "invalid_purged_memo_identity",
                    "purged page requires distinct non-empty memo ids",
                ));
            }
            page.execute(
                "INSERT INTO purged_memo(memo_id) VALUES(?1)",
                params![memo_id],
            )
            .map_err(|error| from_sqlite(&error))?;
        }
        page.commit().map_err(|error| from_sqlite(&error))
    }

    /// Appends verified workspace listing rows admitted with this projection commit.
    ///
    /// # Errors
    /// Returns validation for oversized pages or storage failures.
    pub fn append_listing_page(
        &mut self,
        rows: &[ScannedListingRow],
    ) -> Result<(), lomo_core::LomoError> {
        if rows.len() > MAX_SAF_PROJECTION_PAGE_SIZE {
            return Err(validation(
                "saf_projection_page_too_large",
                "SAF listing projection rebuild page exceeds 256 rows",
            ));
        }
        let connection = self.connection.as_mut().ok_or_else(|| {
            validation(
                "saf_projection_rebuild_closed",
                "SAF projection rebuild is already finished or aborted",
            )
        })?;
        let page = connection
            .savepoint()
            .map_err(|error| from_sqlite(&error))?;
        let mut page_paths = BTreeSet::new();
        for row in rows {
            if row.path.trim().is_empty()
                || row.digest.trim().is_empty()
                || !page_paths.insert(row.path.as_str())
            {
                return Err(validation(
                    "invalid_listing_row",
                    "listing page requires distinct non-empty verified paths and digests",
                ));
            }
            page.execute(
                "INSERT INTO file_listing(path, digest) VALUES(?1, ?2)",
                params![&row.path, &row.digest],
            )
            .map_err(|error| from_sqlite(&error))?;
        }
        page.commit().map_err(|error| from_sqlite(&error))
    }

    /// Reads the staged listing in canonical order to realign a content-identical live store.
    ///
    /// # Errors
    /// Returns a closed-build error or propagates SQLite failures.
    pub fn listing_snapshot(&self) -> Result<Vec<ScannedListingRow>, lomo_core::LomoError> {
        let connection = self.connection.as_ref().ok_or_else(|| {
            validation(
                "saf_projection_rebuild_closed",
                "projection build is closed",
            )
        })?;
        let mut listing = Vec::new();
        visit_workspace_listing(connection, None, |path, digest| {
            listing.push(ScannedListingRow { path, digest });
            Ok(())
        })?;
        Ok(listing)
    }

    /// Stages a durable pin verdict, including explicitly unpinned identities.
    ///
    /// # Errors
    /// Returns validation for invalid facts or a closed build, or propagates SQLite failures.
    pub fn attest_pin(
        &self,
        memo_id: &str,
        pinned_at_ms: Option<i64>,
    ) -> Result<(), lomo_core::LomoError> {
        let connection = self.connection.as_ref().ok_or_else(|| {
            validation(
                "saf_projection_rebuild_closed",
                "projection build is closed",
            )
        })?;
        if memo_id.trim().is_empty() {
            return Err(validation(
                "invalid_memo_id",
                "pin attestation requires a memo id",
            ));
        }
        if pinned_at_ms.is_some_and(|time| time <= 0) {
            return Err(validation(
                "invalid_pin_timestamp",
                "pin time must be positive",
            ));
        }
        connection
            .execute(
                "INSERT INTO rebuild_pin_attestation VALUES(?1,?2)",
                params![memo_id, pinned_at_ms],
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(())
    }

    /// Projects the admitted pin verdicts for the memos indexed by this scan.
    ///
    /// # Errors
    /// Returns a closed-build error or propagates SQLite failures.
    pub fn project_attested_pins(&self) -> Result<(), lomo_core::LomoError> {
        let connection = self.connection.as_ref().ok_or_else(|| {
            validation(
                "saf_projection_rebuild_closed",
                "projection build is closed",
            )
        })?;
        connection
            .execute_batch(
                "INSERT INTO memo_pin(memo_id,pinned_at_ms)
             SELECT state.memo_id,state.pinned_at_ms FROM rebuild_pin_attestation state
             JOIN memo ON memo.memo_id=state.memo_id WHERE state.pinned_at_ms IS NOT NULL;
             UPDATE memo SET is_pinned=1 WHERE memo_id IN (SELECT memo_id FROM memo_pin);",
            )
            .map_err(|error| from_sqlite(&error))
    }

    /// Compares the admitted workspace facts and staged history to a live store.
    ///
    /// # Errors
    /// Returns validation or storage errors when either projection cannot be certified.
    pub fn reconcile_live(
        &self,
        live: &crate::Store,
    ) -> Result<Option<RebuildResult>, lomo_core::LomoError> {
        let connection = self.connection.as_ref().ok_or_else(|| {
            validation(
                "saf_projection_rebuild_closed",
                "projection build is closed",
            )
        })?;
        let live_connection = &live.opened.connection;
        let revision = live.high_water_revision();
        if revision == 0 || has_empty_time_part(live_connection)? {
            return Ok(None);
        }
        let Some(evidence) = projection_matches_staged_rows(connection, live_connection)? else {
            return Ok(None);
        };
        if !projection_matches_pins(live_connection, connection)?
            || !projection_matches_history(live_connection, connection)?
            || !projection_query_matches(
                live_connection,
                connection,
                "SELECT memo_id FROM purged_memo ORDER BY memo_id",
                |row| row.get::<_, String>(0),
            )?
        {
            return Ok(None);
        }
        let memos_indexed = evidence.file_count;
        Ok(Some(rebuild_result_from_evidence(
            evidence,
            memos_indexed,
            revision,
            false,
        )))
    }

    /// Verifies and atomically publishes the completed projection.
    ///
    /// # Errors
    ///
    /// Returns corruption/storage errors when input evidence diverges, integrity fails, or the
    /// verified temporary database cannot replace the live projection.
    pub fn finish(mut self) -> Result<RebuildResult, lomo_core::LomoError> {
        require_projection_base_revision(&self.live_db, self.base_high_water_revision)?;
        let connection = self.connection.take().ok_or_else(|| {
            validation(
                "saf_projection_rebuild_closed",
                "SAF projection rebuild is already finished or aborted",
            )
        })?;
        copy_saf_private_state(&self.live_db, &connection)?;
        crate::open::finish_bulk_projection_schema(&connection)?;

        crate::write_meta_u64(&connection, "high_water_revision", self.high_water_revision)?;
        crate::write_meta_u64(&connection, "event_sequence", self.event_sequence)?;
        // The committed `file_listing` baseline and its digest meta land in the same build
        // commit — a crash can never promote listing rows without the digest that certifies
        // them, and no separate post-promote write is needed on the live store.
        persist_listing_digest(&connection)?;
        let evidence =
            projection_matches_staged_rows(&connection, &connection)?.ok_or_else(|| {
                corruption(
                    "rebuild_compare_failed",
                    "SAF page facts and rebuilt projection diverge",
                )
            })?;
        ensure_quick_check(&connection, "SAF projection temp")?;
        let memos_indexed = evidence.file_count;
        // Single COMMIT for the whole rebuild — the certified row image lands on disk as one
        // durable unit before the temp file is promoted over the live projection.
        connection
            .execute_batch("COMMIT")
            .map_err(|error| from_sqlite(&error))?;
        drop(connection);
        finish_atomic_replace(&self.live_db, &self.temp_db, &self.live_bak)?;
        Ok(RebuildResult {
            memos_indexed,
            file_count: evidence.file_count,
            attachment_count: evidence.attachment_count,
            workspace_digest: evidence.workspace_digest,
            store_digest: evidence.store_digest,
            corrupt_lomo_isolated: 0,
            high_water_revision: self.high_water_revision,
            rewritten: true,
        })
    }

    /// Aborts the temporary rebuild without modifying the live projection.
    ///
    /// # Errors
    ///
    /// Returns storage errors when the temporary artifact cannot be removed.
    pub fn abort(mut self) -> Result<(), lomo_core::LomoError> {
        drop(self.connection.take());
        remove_wal_shm(&self.temp_db);
        remove_file_if_exists(&self.temp_db, "aborted SAF projection rebuild")
    }

    #[must_use]
    pub fn projection_root(&self) -> &Path {
        &self.projection_root
    }
}

/// Changes between a complete observation and the last committed workspace listing.
#[derive(Debug, Default)]
pub struct WorkspaceListingDelta {
    /// Whether previously committed listing rows were present.
    pub has_baseline: bool,
    pub upserts: Vec<ScannedListingRow>,
    pub removed: Vec<String>,
}

fn visit_workspace_listing(
    connection: &Connection,
    directory: Option<&str>,
    mut visit: impl FnMut(String, String) -> Result<(), lomo_core::LomoError>,
) -> Result<(), lomo_core::LomoError> {
    let (sql, bounds) = match directory {
        None => (
            "SELECT path,digest FROM file_listing ORDER BY path",
            Vec::new(),
        ),
        Some("") => (
            "SELECT path,digest FROM file_listing WHERE instr(path, '/') = 0 ORDER BY path",
            Vec::new(),
        ),
        Some(directory) => (
            "SELECT path,digest FROM file_listing WHERE path >= ?1 AND path < ?2 ORDER BY path",
            vec![format!("{directory}/"), format!("{directory}0")],
        ),
    };
    let mut statement = connection
        .prepare(sql)
        .map_err(|error| from_sqlite(&error))?;
    let rows = statement
        .query_map(rusqlite::params_from_iter(bounds), |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })
        .map_err(|error| from_sqlite(&error))?;
    for row in rows {
        let (path, digest) = row.map_err(|error| from_sqlite(&error))?;
        if directory.is_none_or(|key| crate::listing_watermark::partition_key(&path) == key) {
            visit(path, digest)?;
        }
    }
    Ok(())
}

pub fn diff_workspace_listing<'a>(
    connection: &Connection,
    current: impl IntoIterator<Item = (&'a str, &'a str)>,
) -> Result<WorkspaceListingDelta, lomo_core::LomoError> {
    let digest = crate::read_meta_optional(connection, "workspace_listing_digest")?;
    if digest.is_none_or(|value| !value.starts_with(crate::listing_watermark::DIGEST_PREFIX)) {
        return diff_listing_rows(connection, None, current);
    }
    let watermarks = crate::listing_watermark::load(connection)?;
    if watermarks.is_empty() {
        return diff_listing_rows(connection, None, current);
    }
    crate::listing_watermark::diff(connection, current, watermarks)
}

pub fn diff_listing_rows<'a>(
    connection: &Connection,
    directory: Option<&str>,
    current: impl IntoIterator<Item = (&'a str, &'a str)>,
) -> Result<WorkspaceListingDelta, lomo_core::LomoError> {
    let mut incoming = current.into_iter().peekable();
    let mut delta = WorkspaceListingDelta::default();
    let mut previous = None;
    let mut admit = |path: &'a str, digest: &'a str, same: bool| {
        if previous.is_some_and(|last: &str| last >= path) {
            return Err(validation(
                "invalid_workspace_listing_order",
                "complete workspace listing paths must be strictly increasing",
            ));
        }
        previous = Some(path);
        if !same {
            delta.upserts.push(ScannedListingRow {
                path: path.to_owned(),
                digest: digest.to_owned(),
            });
        }
        Ok(())
    };
    visit_workspace_listing(connection, directory, |path, digest| {
        delta.has_baseline = true;
        while let Some(&(observed_path, observed_digest)) = incoming.peek() {
            match observed_path.cmp(path.as_str()) {
                std::cmp::Ordering::Less => {
                    let _consumed = incoming.next();
                    admit(observed_path, observed_digest, false)?;
                }
                std::cmp::Ordering::Equal => {
                    let _consumed = incoming.next();
                    return admit(observed_path, observed_digest, observed_digest == digest);
                }
                std::cmp::Ordering::Greater => break,
            }
        }
        delta.removed.push(path);
        Ok(())
    })?;
    for (path, digest) in incoming {
        admit(path, digest, false)?;
    }
    Ok(delta)
}

/// Recomputes the listing digest inside the transaction that owns its rows.
fn persist_listing_digest(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    use crate::listing_watermark::{DirectoryFacts, partition_key, persist, persist_digest};

    let mut watermarks = BTreeMap::<String, DirectoryFacts>::new();
    visit_workspace_listing(connection, None, |path, fingerprint| {
        watermarks
            .entry(partition_key(&path).to_owned())
            .or_default()
            .record(&path, &fingerprint);
        Ok(())
    })?;
    persist(connection, watermarks)?;
    persist_digest(connection)
}

fn refresh_listing_digest(
    connection: &Connection,
    facts: &ScannedIncrementalFacts,
) -> Result<(), lomo_core::LomoError> {
    use crate::listing_watermark::{
        DIGEST_PREFIX, DirectoryFacts, partition_key, persist_digest, upsert,
    };

    let affected: BTreeSet<_> = facts
        .listing_removes
        .iter()
        .map(String::as_str)
        .chain(facts.listing_upserts.iter().map(|row| row.path.as_str()))
        .map(partition_key)
        .collect();
    let digest = crate::read_meta_optional(connection, "workspace_listing_digest")?;
    if digest
        .as_deref()
        .is_some_and(|digest| !digest.starts_with(DIGEST_PREFIX))
    {
        return persist_listing_digest(connection);
    }
    if affected.is_empty() {
        return Ok(());
    }
    if digest.is_none() {
        return persist_listing_digest(connection);
    }
    for directory in affected {
        let mut facts = DirectoryFacts::default();
        visit_workspace_listing(connection, Some(directory), |path, token| {
            facts.record(&path, &token);
            Ok(())
        })?;
        upsert(connection, directory, facts)?;
    }
    persist_digest(connection)
}

fn merge_trash_projection(
    transaction: &Connection,
    trash: &ScannedTrashProjection,
) -> Result<(String, ScannedProjectionEvidence), lomo_core::LomoError> {
    let already_trashed: i64 = transaction
        .query_row(
            "SELECT COUNT(*) FROM memo_trash WHERE memo_id=?1",
            params![&trash.memo.memo_id],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))?;
    if already_trashed != 0 {
        return Err(validation(
            "duplicate_saf_trash_memo",
            "SAF projection rebuild received a duplicate trash record",
        ));
    }
    let current = transaction
        .query_row(
            "SELECT content_revision,source_path,file_fingerprint FROM memo WHERE memo_id=?1",
            params![&trash.memo.memo_id],
            |row| {
                Ok((
                    row.get::<_, i64>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                ))
            },
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?;
    // A surviving memo row for the same identity is itself the live-document attestation:
    // it is either a row this commit inserted from a fresh document read, or a committed
    // document-derived row — a removed document retires every lifecycle row before this
    // merge runs, and the incremental caller retires any record-echo row before
    // re-claiming the identity, so reaching here with `current` present proves the
    // source document still emits the identity.
    let canonical_fingerprint = if let Some((_revision, source_path, fingerprint)) = &current {
        if source_path != &trash.memo.source_path {
            return Err(validation(
                "saf_trash_source_path_mismatch",
                "active memo and trash record disagree on the source document",
            ));
        }
        fingerprint.clone()
    } else {
        // No row of this memo survives — the document may still be attested by sibling rows
        // sharing the source path; once the source document is gone no row can anchor the
        // fingerprint, so the durable trash record's stored fingerprint is the only truth
        // left, exactly as a cold scan derives it.
        crate::query::sibling_document_fingerprint(
            transaction,
            &trash.memo.source_path,
            &trash.memo.memo_id,
        )?
        .unwrap_or_else(|| trash.memo.file_fingerprint.clone())
    };
    let mut merged = trash.memo.clone();
    merged.file_fingerprint.clone_from(&canonical_fingerprint);
    if let Some((revision, _, _)) = current {
        let revision = u64::try_from(revision).map_err(|_error| {
            corruption(
                "invalid_content_revision",
                "SAF trash target has a negative content revision",
            )
        })?;
        upsert_saf_projection(transaction, &merged, revision)?;
    } else {
        index_scanned_memo(transaction, &merged)?;
    }
    let record_digest = trash.attestation_digest()?;
    transaction
        .execute(
            "INSERT INTO memo_trash(memo_id,trashed_at_ms,record_digest) VALUES(?1,?2,?3)",
            params![&merged.memo_id, trash.trashed_at_ms, &record_digest],
        )
        .map_err(|error| from_sqlite(&error))?;
    transaction
        .execute(
            "UPDATE memo SET is_trashed=1 WHERE memo_id=?1",
            params![&merged.memo_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    let attachment_count = u64::try_from(canonical_attachment_keys(&merged.attachment_paths).len())
        .map_err(|_error| {
            validation("attachment_count_overflow", "attachment count exceeds u64")
        })?;
    Ok((
        merged.memo_id,
        ScannedProjectionEvidence {
            fingerprint: canonical_fingerprint,
            trashed: true,
            attachment_count,
            trash_attestation: Some((trash.trashed_at_ms, record_digest)),
        },
    ))
}

/// Upserts a durable trash fact: an existing `memo_trash` row is replaced rather than rejected,
/// which makes the merge idempotent for path-scoped re-application.
fn upsert_trash_projection(
    transaction: &Transaction<'_>,
    trash: &ScannedTrashProjection,
) -> Result<(), lomo_core::LomoError> {
    transaction
        .execute(
            "DELETE FROM memo_trash WHERE memo_id=?1",
            params![&trash.memo.memo_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    merge_trash_projection(transaction, trash).map(|_| ())
}

/// Indexes one verified durable history revision and its derived attachment references.
///
/// `history_attachment_ref` rows are parsed from the revision body at index time so media
/// protection reads projected rows instead of re-parsing retained bodies on every observation.
fn index_scanned_history_revision(
    connection: &Connection,
    revision: &ScannedHistoryProjection,
) -> Result<(), lomo_core::LomoError> {
    connection
        .execute(
            "INSERT OR REPLACE INTO revision_index( \
             memo_id,revision,history_record_id,created_at_ms,content,file_fingerprint \
             ) VALUES(?1,?2,?3,?4,lomo_stage_body(?5),?6)",
            params![
                &revision.memo_id,
                persisted_revision(revision.revision)?,
                &revision.record_id,
                revision.created_at_ms,
                &revision.content,
                &revision.file_fingerprint,
            ],
        )
        .map_err(|error| from_sqlite(&error))?;
    connection
        .execute(
            "UPDATE memo SET content_revision = MAX(content_revision, ?1) WHERE memo_id = ?2",
            params![persisted_revision(revision.revision)?, &revision.memo_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    connection
        .execute(
            "DELETE FROM history_attachment_ref WHERE memo_id=?1 AND revision=?2",
            params![&revision.memo_id, persisted_revision(revision.revision)?],
        )
        .map_err(|error| from_sqlite(&error))?;
    for key in
        canonical_attachment_keys(&project_content_facts(&revision.content)?.attachment_paths)
    {
        connection
            .execute(
                "INSERT OR IGNORE INTO history_attachment_ref(memo_id,revision,relative_path) \
                 VALUES(?1,?2,?3)",
                params![
                    &revision.memo_id,
                    persisted_revision(revision.revision)?,
                    key
                ],
            )
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

/// Removes one memo projection row and every memo-owned derived row (tags, FTS,
/// lifecycle membership, attachment refs).
///
/// `memo_tag`, `attachment_ref`, `memo_pin` and `memo_trash` cascade through foreign keys;
/// the database trigger removes the full-text index entry. Durable history (`revision_index`,
/// `history_attachment_ref`) is file-owned, not row-owned: `.lomo/history` records outlive a
/// memo's projection row, so scan-driven removal keeps them — a fresh rebuild re-indexes the
/// same records — and `history_replaces` owns history edits explicitly.
fn delete_memo_row(connection: &Connection, memo_id: &str) -> Result<(), lomo_core::LomoError> {
    connection
        .execute("DELETE FROM memo WHERE memo_id=?1", params![memo_id])
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

/// Content digest over the rows an incremental apply can change: memo projections, lifecycle
/// membership, pin facts, purge tombstones and durable history. A scoped apply whose gathered
/// facts prove content-identical leaves this digest untouched, which is exactly the evidence
/// `rewritten` reports.
fn projection_state_digest(
    connection: &Connection,
    affected: &str,
) -> Result<String, lomo_core::LomoError> {
    let mut digest = ProjectionDigest::default();
    for (table, columns) in [
        ("memo", "memo_id, file_fingerprint, time_part"),
        ("memo_pin", "memo_id, pinned_at_ms"),
        ("memo_trash", "memo_id, trashed_at_ms, record_digest"),
        ("purged_memo", "memo_id"),
        ("revision_index", "memo_id, history_record_id, revision"),
    ] {
        let sql = format!(
            "SELECT {columns} FROM {table}
             WHERE memo_id IN (SELECT value FROM json_each(?1)) ORDER BY {columns}"
        );
        let mut statement = connection
            .prepare(&sql)
            .map_err(|error| from_sqlite(&error))?;
        let mut rows = statement
            .query(params![affected])
            .map_err(|error| from_sqlite(&error))?;
        while let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? {
            let mut key = format!("{table}:");
            for index in 0..row.as_ref().column_count() {
                let value = row.get_ref(index).map_err(|error| from_sqlite(&error))?;
                if index > 0 {
                    key.push('|');
                }
                match value {
                    rusqlite::types::ValueRef::Text(text) => {
                        key.push_str(std::str::from_utf8(text).map_err(|error| {
                            corruption("invalid_projection_fact_utf8", &error.to_string())
                        })?);
                    }
                    rusqlite::types::ValueRef::Integer(number) => {
                        key.push_str(&number.to_string());
                    }
                    rusqlite::types::ValueRef::Null
                    | rusqlite::types::ValueRef::Real(_)
                    | rusqlite::types::ValueRef::Blob(_) => {
                        return Err(corruption(
                            "digest_fact_coerce",
                            "unexpected projection fact type",
                        ));
                    }
                }
            }
            digest.update(table, &key);
        }
    }
    Ok(digest.finish())
}

/// Replaces one memo's durable history projection rows with the caller's complete set.
fn apply_history_replace(
    transaction: &Transaction<'_>,
    replace: &ScannedMemoHistoryReplace,
) -> Result<(), lomo_core::LomoError> {
    transaction
        .execute(
            "DELETE FROM revision_index WHERE memo_id=?1",
            params![&replace.memo_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    transaction
        .execute(
            "DELETE FROM history_attachment_ref WHERE memo_id=?1",
            params![&replace.memo_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    let mut seen = BTreeSet::new();
    for revision in &replace.revisions {
        if revision.memo_id != replace.memo_id || !seen.insert(revision.record_id.as_str()) {
            return Err(validation(
                "invalid_history_projection",
                "incremental history facts must belong to one owner and stay distinct",
            ));
        }
        index_scanned_history_revision(transaction, revision)?;
    }
    Ok(())
}

/// Inserts one purge tombstone and removes any memo row that exists only through trash
/// membership — a fresh scan filters the tombstoned memo's trash record before it ever
/// projects, so the incremental apply must suppress the same resurrection.
fn apply_purged_id(
    transaction: &Transaction<'_>,
    memo_id: &str,
) -> Result<(), lomo_core::LomoError> {
    transaction
        .execute(
            "INSERT OR REPLACE INTO purged_memo(memo_id) VALUES(?1)",
            params![memo_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    transaction
        .execute(
            "DELETE FROM memo WHERE memo_id=?1 AND EXISTS(\
                SELECT 1 FROM memo_trash WHERE memo_trash.memo_id=memo.memo_id)",
            params![memo_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

/// Applies path-scoped scanned facts to the live projection in one transaction.
///
/// The caller — the workspace application layer — supplies only facts whose provenance is proven
/// scoped to changed paths. Aggregate state (`stats`, lifecycle bits, `content_revision`,
/// `file_listing` snapshot and its digest meta) is recomputed inside the same commit so the live
/// projection stays indistinguishable from a fresh full rebuild of the same durable facts.
///
/// Returns the committed publication clock when the projection content actually changed; a
/// content-identical fact set (e.g. a document re-parsed after only its listing token drifted)
/// returns `None` and leaves the high-water clock alone, exactly like a reconcile that skipped
/// the rewrite. The returned clock is the authoritative post-commit value — the owning `Store`
/// re-anchors its cached counters to it, as on every other commit boundary.
///
/// # Errors
/// Returns validation for malformed facts and storage errors; nothing commits on failure.
pub fn apply_scanned_incremental(
    connection: &Connection,
    facts: &ScannedIncrementalFacts,
) -> Result<Option<crate::ProjectionClock>, lomo_core::LomoError> {
    if facts.is_empty() {
        let digest = crate::read_meta_optional(connection, "workspace_listing_digest")?;
        if digest.is_some_and(|value| !value.starts_with(crate::listing_watermark::DIGEST_PREFIX)) {
            let transaction = connection
                .unchecked_transaction()
                .map_err(|error| from_sqlite(&error))?;
            persist_listing_digest(&transaction)?;
            transaction.commit().map_err(|error| from_sqlite(&error))?;
        }
        return Ok(None);
    }
    let transaction = connection
        .unchecked_transaction()
        .map_err(|error| from_sqlite(&error))?;
    let affected = serde_json::to_string(&facts.affected_memos())
        .map_err(|error| validation("invalid_projection_fact_batch", &error.to_string()))?;
    let before = projection_state_digest(&transaction, &affected)?;

    apply_incremental_rows(&transaction, facts)?;
    refresh_incremental_lifecycle(&transaction, &affected)?;
    refresh_incremental_revisions(&transaction, facts)?;
    verify_incremental_trash(&transaction, facts)?;
    refresh_listing_digest(&transaction, facts)?;

    let after = projection_state_digest(&transaction, &affected)?;
    // A scoped commit that moved projection content is still a projection revision: the
    // high-water clock and event sequence advance exactly as a full rewrite advances them.
    let clock = if before == after {
        None
    } else {
        let (core_revision, event_sequence) = bump_counters(&transaction)?;
        Some(crate::ProjectionClock {
            core_revision,
            event_sequence,
        })
    };

    transaction.commit().map_err(|error| from_sqlite(&error))?;
    Ok(clock)
}

fn apply_incremental_rows(
    transaction: &Transaction<'_>,
    facts: &ScannedIncrementalFacts,
) -> Result<(), lomo_core::LomoError> {
    for memo_id in &facts.memo_removes {
        delete_memo_row(transaction, memo_id)?;
    }

    // Suppression lands before any claim — the gather phases prove the tombstone
    // set first for the same reason: a row a tombstoned record committed must be
    // gone before the merges re-derive siblings, or an echo row could anchor a
    // claim no scan would produce.
    for memo_id in &facts.purged_removes {
        transaction
            .execute("DELETE FROM purged_memo WHERE memo_id=?1", params![memo_id])
            .map_err(|error| from_sqlite(&error))?;
    }
    for memo_id in &facts.purged_upserts {
        apply_purged_id(transaction, memo_id)?;
    }

    for memo in &facts.memo_upserts {
        upsert_saf_projection(transaction, memo, 1)?;
    }

    for trash in &facts.trash_upserts {
        if trash.trashed_at_ms <= 0 {
            return Err(validation(
                "invalid_trash_timestamp",
                "trash timestamp must be a positive epoch millisecond",
            ));
        }
        upsert_trash_projection(transaction, trash)?;
    }

    for replace in &facts.history_replaces {
        apply_history_replace(transaction, replace)?;
    }

    for memo_id in &facts.pin_removes {
        transaction
            .execute("DELETE FROM memo_pin WHERE memo_id=?1", params![memo_id])
            .map_err(|error| from_sqlite(&error))?;
    }
    for pin in &facts.pin_upserts {
        if pin.memo_id.trim().is_empty() || pin.pinned_at_ms <= 0 {
            return Err(validation(
                "invalid_pin_projection",
                "pin projection requires a memo id and positive timestamp",
            ));
        }
        transaction
            .execute(
                "INSERT OR REPLACE INTO memo_pin(memo_id, pinned_at_ms) VALUES(?1, ?2)",
                params![&pin.memo_id, pin.pinned_at_ms],
            )
            .map_err(|error| from_sqlite(&error))?;
    }

    for path in &facts.listing_removes {
        transaction
            .execute("DELETE FROM file_listing WHERE path=?1", params![path])
            .map_err(|error| from_sqlite(&error))?;
    }
    for row in &facts.listing_upserts {
        if row.path.trim().is_empty() || row.digest.trim().is_empty() {
            return Err(validation(
                "invalid_listing_row",
                "listing rows require verified paths and digests",
            ));
        }
        transaction
            .execute(
                "INSERT OR REPLACE INTO file_listing(path, digest) VALUES(?1, ?2)",
                params![&row.path, &row.digest],
            )
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn refresh_incremental_revisions(
    transaction: &Transaction<'_>,
    facts: &ScannedIncrementalFacts,
) -> Result<(), lomo_core::LomoError> {
    let mut revision_affected: BTreeSet<&str> = BTreeSet::new();
    for memo in &facts.memo_upserts {
        revision_affected.insert(memo.memo_id.as_str());
    }
    for trash in &facts.trash_upserts {
        revision_affected.insert(trash.memo.memo_id.as_str());
    }
    for replace in &facts.history_replaces {
        revision_affected.insert(replace.memo_id.as_str());
    }
    if !revision_affected.is_empty() {
        let affected_json = serde_json::to_string(&revision_affected)
            .map_err(|error| validation("invalid_revision_batch", &error.to_string()))?;
        transaction
            .execute(
                "UPDATE memo SET content_revision = MAX(1, COALESCE((\
                     SELECT MAX(revision) FROM revision_index \
                     WHERE revision_index.memo_id = memo.memo_id\
                 ), 0)) \
                 WHERE memo_id IN (SELECT value FROM json_each(?1)) \
                   AND content_revision != MAX(1, COALESCE((\
                     SELECT MAX(revision) FROM revision_index \
                     WHERE revision_index.memo_id = memo.memo_id\
                 ), 0))",
                params![affected_json],
            )
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn verify_incremental_trash(
    transaction: &Transaction<'_>,
    facts: &ScannedIncrementalFacts,
) -> Result<(), lomo_core::LomoError> {
    // Post-apply self-certification: a merged trash row may only ever commit what a
    // cold scan of the same durable facts produces. The row must sit at the record's
    // claimed source path — the merge writes the claim, never a stale lane position —
    // and a row no live document attests must carry the fingerprint the sibling-or-
    // claim rule derives from this transaction's final row set, not an earlier claim
    // it happened to inherit. Document-attested rows are the attestation itself, so
    // only their lane position is checked.
    for trash in &facts.trash_upserts {
        let merged_row = transaction
            .query_row(
                "SELECT source_path,file_fingerprint FROM memo WHERE memo_id=?1",
                params![&trash.memo.memo_id],
                |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)),
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        let Some((source_path, file_fingerprint)) = merged_row else {
            return Err(corruption(
                "incremental_merge_diverged",
                "applied trash fact committed no memo row",
            ));
        };
        if source_path != trash.memo.source_path {
            return Err(corruption(
                "incremental_merge_diverged",
                "merged trash row sits off the record's claimed source path",
            ));
        }
        if !facts.doc_attested_ids.contains(&trash.memo.memo_id) {
            let expected = crate::query::sibling_document_fingerprint(
                transaction,
                &trash.memo.source_path,
                &trash.memo.memo_id,
            )?
            .unwrap_or_else(|| trash.memo.file_fingerprint.clone());
            if file_fingerprint != expected {
                return Err(corruption(
                    "incremental_merge_diverged",
                    "merged trash row anchored a fingerprint the merge rules cannot derive",
                ));
            }
        }
    }
    Ok(())
}

fn refresh_incremental_lifecycle(
    connection: &Connection,
    affected: &str,
) -> Result<(), lomo_core::LomoError> {
    // Capture derived values before updating so unchanged rows skip changelog/stat triggers.
    connection
        .execute(
            "WITH lifecycle AS MATERIALIZED (
                 SELECT memo_id,
                        EXISTS(SELECT 1 FROM memo_pin p WHERE p.memo_id = m.memo_id) AS pinned,
                        source_path GLOB 'trash/*'
                          OR EXISTS(SELECT 1 FROM memo_trash t WHERE t.memo_id = m.memo_id) AS trashed
                 FROM memo m WHERE memo_id IN (SELECT value FROM json_each(?1))
             )
             UPDATE memo SET is_pinned = pinned, is_trashed = trashed
             FROM lifecycle WHERE memo.memo_id = lifecycle.memo_id
               AND (is_pinned, is_trashed) IS NOT (pinned, trashed)",
            params![affected],
        )
        .map_err(|error| from_sqlite(&error))?;
    connection
        .execute(
            "DELETE FROM tag WHERE NOT EXISTS (SELECT 1 FROM memo_tag mt WHERE mt.tag_id = tag.id)",
            [],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

/// Atomically replaces an app-private query projection from bounded SAF scan facts.
///
/// # Errors
///
/// Returns validation for malformed scan facts, storage/SQLite failures, or corruption when the
/// rebuilt projection does not match the supplied memo fingerprints and attachment count.
pub fn rebuild_scanned_projection(
    projection_root: &Path,
    memos: &[ScannedMemoProjection],
) -> Result<RebuildResult, lomo_core::LomoError> {
    let mut rebuild = SafProjectionRebuild::begin(projection_root)?;
    for page in memos.chunks(MAX_SAF_PROJECTION_PAGE_SIZE) {
        rebuild.append_page(page)?;
    }
    rebuild.finish()
}

fn projection_rebuild_counters(live_db: &Path) -> Result<(u64, u64, u64), lomo_core::LomoError> {
    let (current_revision, current_sequence) = if live_db.exists() {
        let connection = Connection::open_with_flags(live_db, OpenFlags::SQLITE_OPEN_READ_ONLY)
            .map_err(|error| from_sqlite(&error))?;
        (
            crate::read_meta_u64(&connection, "high_water_revision")?,
            crate::read_meta_u64(&connection, "event_sequence")?,
        )
    } else {
        (0, 0)
    };
    let next_revision = current_revision
        .checked_add(1)
        .ok_or_else(|| validation("revision_overflow", "core revision overflow"))?;
    let next_sequence = current_sequence
        .checked_add(1)
        .ok_or_else(|| validation("event_sequence_overflow", "event sequence overflow"))?;
    Ok((current_revision, next_revision, next_sequence))
}

fn require_projection_base_revision(
    live_db: &Path,
    expected_revision: u64,
) -> Result<(), lomo_core::LomoError> {
    let current_revision = if live_db.exists() {
        let connection = Connection::open_with_flags(live_db, OpenFlags::SQLITE_OPEN_READ_ONLY)
            .map_err(|error| from_sqlite(&error))?;
        crate::read_meta_u64(&connection, "high_water_revision")?
    } else {
        0
    };
    if current_revision != expected_revision {
        return Err(conflict(
            "stale_saf_projection_rebuild",
            "SAF projection changed after refresh began; stale staging cannot replace live data",
        ));
    }
    Ok(())
}

/// Runs or resumes rebuild. Never deletes `.lomo/` because `SQLite` is damaged.
///
/// # Errors
///
/// Storage/corruption errors. Mutations remain rejected via `WriteGate::RebuildingReadOnly`
/// for the caller while this runs.
#[expect(
    clippy::too_many_lines,
    reason = "rebuild state machine is one coherent phase sequence"
)]
pub fn run_rebuild(
    workspace_root: &Path,
    batch_size: usize,
) -> Result<RebuildResult, lomo_core::LomoError> {
    if batch_size == 0 {
        return Err(validation(
            "invalid_rebuild_batch_size",
            "rebuild batch_size must be >= 1",
        ));
    }

    let paths = WorkspaceLayout::for_workspace(workspace_root);
    paths.ensure_layout()?;

    // Durable facts stay put even when SQLite is corrupt — we only touch rebuildable files.
    let live_db = database_path(workspace_root);
    let sqlite_dir = workspace_root.join(SQLITE_DIR_NAME);
    let temp_db = sqlite_dir.join("store.rebuild.db");
    let live_bak = sqlite_dir.join(LIVE_BAK_NAME);
    let checkpoint_path = sqlite_dir.join("rebuild.checkpoint.json");

    let mut checkpoint = load_or_init_checkpoint(&checkpoint_path)?;

    // Phase: create temp DB if starting or resuming before replace.
    if matches!(
        checkpoint.phase,
        RebuildPhase::Starting | RebuildPhase::Scanning | RebuildPhase::Indexing
    ) {
        if checkpoint.phase == RebuildPhase::Starting {
            // Fresh rebuild: drop any leftover temp/bak from a previous interrupted run.
            drop(fs::remove_file(&temp_db));
            drop(fs::remove_file(&live_bak));
            let _conn = create_schema_db(&temp_db)?;
            checkpoint.phase = RebuildPhase::Scanning;
            checkpoint.scanned = 0;
            checkpoint.isolated = 0;
            save_checkpoint(&checkpoint_path, &checkpoint)?;
        }

        // If temp is gone mid-indexing, progress is not durable — restart scan from zero.
        if matches!(
            checkpoint.phase,
            RebuildPhase::Scanning | RebuildPhase::Indexing
        ) && !temp_db.exists()
        {
            let _conn = create_schema_db(&temp_db)?;
            checkpoint.scanned = 0;
            save_checkpoint(&checkpoint_path, &checkpoint)?;
        }

        let mut conn = create_or_open_temp(&temp_db, &checkpoint)?;
        let memo_files = list_memo_files(workspace_root)?;
        let trash_records = list_trash_records(workspace_root)?;
        let memo_file_count = u64::try_from(memo_files.len()).map_err(|_error| {
            validation(
                "rebuild_file_count_overflow",
                "memo file count does not fit the rebuild progress width",
            )
        })?;
        let trash_record_count = u64::try_from(trash_records.len()).map_err(|_error| {
            validation(
                "rebuild_trash_count_overflow",
                "trash record count does not fit the rebuild progress width",
            )
        })?;
        checkpoint.total_hint =
            memo_file_count
                .checked_add(trash_record_count)
                .ok_or_else(|| {
                    validation(
                        "rebuild_progress_overflow",
                        "rebuild progress total exceeds the supported width",
                    )
                })?;
        checkpoint.phase = RebuildPhase::Indexing;
        save_checkpoint(&checkpoint_path, &checkpoint)?;

        // `scanned` counts memo files and committed trash records on one cursor: a checkpoint
        // taken mid-trash-phase is already past the memo segment, so the memo cursor clamps to
        // the segment length and resumes as an empty pending range. Overshoot past the
        // memo+trash total is still rejected by the trash-phase bound below.
        let start = usize::try_from(checkpoint.scanned.min(memo_file_count)).map_err(|_error| {
            validation(
                "rebuild_checkpoint_invalid",
                "rebuild checkpoint scanned count does not fit this platform",
            )
        })?;
        // One `BEGIN IMMEDIATE` transaction per `batch_size` files: the checkpoint boundary is
        // the commit boundary, so `scanned` always names exactly the rows durably committed in
        // the temp DB. A crash mid-batch rolls the whole batch back and resumes at the last
        // committed boundary — never at a half-written page.
        let mut indexed = start;
        let pending = memo_files.get(start..).ok_or_else(|| {
            validation(
                "rebuild_checkpoint_invalid",
                "rebuild checkpoint scanned count exceeds memo file count",
            )
        })?;
        for chunk in pending.chunks(batch_size) {
            {
                let page = conn
                    .transaction_with_behavior(TransactionBehavior::Immediate)
                    .map_err(|error| from_sqlite(&error))?;
                crate::content_db::with_batch(&page, || {
                    for memo_path in chunk {
                        index_memo_file(&page, memo_path)?;
                    }
                    Ok(())
                })?;
                page.commit().map_err(|error| from_sqlite(&error))?;
            }
            indexed += chunk.len();
            checkpoint.scanned = u64::try_from(indexed).map_err(|_error| {
                validation(
                    "rebuild_progress_overflow",
                    "rebuild memo progress does not fit the supported width",
                )
            })?;
            save_checkpoint(&checkpoint_path, &checkpoint)?;
        }

        // Direct and SAF soft deletes share the same checksummed workspace record.  Index these
        // records after ordinary files so a marker remains authoritative even when a stale
        // physical `trash/{id}.md` optimization is still present.
        let record_start_u64 = checkpoint.scanned.saturating_sub(memo_file_count);
        let record_start = usize::try_from(record_start_u64).map_err(|_error| {
            validation(
                "rebuild_checkpoint_invalid",
                "rebuild checkpoint trash progress does not fit this platform",
            )
        })?;
        if record_start > trash_records.len() {
            return Err(validation(
                "rebuild_checkpoint_invalid",
                "rebuild checkpoint trash progress exceeds trash record count",
            ));
        }
        let mut indexed_records = record_start;
        let pending_records = trash_records.get(record_start..).ok_or_else(|| {
            validation(
                "rebuild_checkpoint_invalid",
                "rebuild checkpoint trash progress exceeds trash record count",
            )
        })?;
        for chunk in pending_records.chunks(batch_size) {
            {
                let page = conn
                    .transaction_with_behavior(TransactionBehavior::Immediate)
                    .map_err(|error| from_sqlite(&error))?;
                crate::content_db::with_batch(&page, || {
                    for record in chunk {
                        index_trash_record(&page, record)?;
                    }
                    Ok(())
                })?;
                page.commit().map_err(|error| from_sqlite(&error))?;
            }
            indexed_records += chunk.len();
            let committed = u64::try_from(indexed_records).map_err(|_error| {
                validation(
                    "rebuild_progress_overflow",
                    "rebuild trash progress does not fit the supported width",
                )
            })?;
            checkpoint.scanned = memo_file_count.checked_add(committed).ok_or_else(|| {
                validation(
                    "rebuild_progress_overflow",
                    "rebuild progress total exceeds the supported width",
                )
            })?;
            save_checkpoint(&checkpoint_path, &checkpoint)?;
        }

        // Tail-state work — authoritative trash markers, purge tombstones, statistics — commits
        // as one final indexing transaction before the Integrity phase.
        {
            let tail = conn
                .transaction_with_behavior(TransactionBehavior::Immediate)
                .map_err(|error| from_sqlite(&error))?;
            // Durable trash markers are authoritative after memo files so a stale physical
            // `trash/{id}.md` cannot outrank the checksummed record.
            apply_trash_record_state(&tail, &trash_records)?;
            // Purge tombstones are durable suppression facts the projection itself carries: the
            // reconcile gate compares `purged_memo` against `.lomo/purged/`, so every build must
            // leave the table equal to the tombstone set the scan just read.
            for memo_id in list_purged_memo_ids(workspace_root)? {
                tail.execute(
                    "INSERT OR REPLACE INTO purged_memo(memo_id) VALUES(?1)",
                    params![memo_id],
                )
                .map_err(|error| from_sqlite(&error))?;
            }

            tail.commit().map_err(|error| from_sqlite(&error))?;
        }
        drop(conn);

        checkpoint.phase = RebuildPhase::Integrity;
        save_checkpoint(&checkpoint_path, &checkpoint)?;
    }

    if checkpoint.phase == RebuildPhase::Integrity {
        let conn = open_temp_existing(&temp_db)?;
        ensure_quick_check(&conn, "temp")?;
        drop(conn);
        checkpoint.phase = RebuildPhase::Compare;
        save_checkpoint(&checkpoint_path, &checkpoint)?;
    }

    // Compare evidence is computed once in Compare and re-read after Complete for the result.
    let mut compare_file_count = 0u64;
    let mut compare_attachment_count = 0u64;
    let mut compare_workspace_digest = String::new();
    let mut compare_store_digest = String::new();

    if checkpoint.phase == RebuildPhase::Compare {
        let conn = open_temp_existing(&temp_db)?;
        let evidence = compare_workspace_to_store(workspace_root, &conn)?;
        compare_file_count = evidence.file_count;
        compare_attachment_count = evidence.attachment_count;
        compare_workspace_digest = evidence.workspace_digest;
        compare_store_digest = evidence.store_digest;
        drop(conn);
        checkpoint.phase = RebuildPhase::Replacing;
        save_checkpoint(&checkpoint_path, &checkpoint)?;
    }

    if checkpoint.phase == RebuildPhase::Replacing {
        finish_atomic_replace(&live_db, &temp_db, &live_bak)?;
        checkpoint.phase = RebuildPhase::Complete;
        save_checkpoint(&checkpoint_path, &checkpoint)?;
        drop(fs::remove_file(&checkpoint_path));
    }

    // Resume path that jumps past Compare (already Complete/replaced): recompute evidence from live.
    if compare_workspace_digest.is_empty() {
        let live = Connection::open(&live_db).map_err(|err| from_sqlite(&err))?;
        live.pragma_update(None, "foreign_keys", "ON")
            .map_err(|err| from_sqlite(&err))?;
        let evidence = compare_workspace_to_store(workspace_root, &live)?;
        compare_file_count = evidence.file_count;
        compare_attachment_count = evidence.attachment_count;
        compare_workspace_digest = evidence.workspace_digest;
        compare_store_digest = evidence.store_digest;
    }

    // The result reports the clock row the promoted temp database actually committed —
    // a resumed run can carry a populated temp whose meta is not the fresh-schema seed.
    let committed_high_water = {
        let live = Connection::open(&live_db).map_err(|err| from_sqlite(&err))?;
        crate::read_meta_u64(&live, "high_water_revision")?
    };

    let memos_indexed = checkpoint.scanned;
    Ok(RebuildResult {
        memos_indexed,
        file_count: compare_file_count,
        attachment_count: compare_attachment_count,
        workspace_digest: compare_workspace_digest,
        store_digest: compare_store_digest,
        corrupt_lomo_isolated: checkpoint.isolated,
        high_water_revision: committed_high_water,
        rewritten: true,
    })
}

#[derive(Debug, Clone)]
struct CompareEvidence {
    file_count: u64,
    attachment_count: u64,
    workspace_digest: String,
    store_digest: String,
}

/// Collects the Direct workspace's predicted committed row image for reconcile or
/// post-rebuild integrity.
///
/// A memo file and a durable trash record may name one identity — the file's row attests
/// content while the record owns the lane — so the lanes merge instead of colliding.
fn collect_direct_workspace_rows(
    workspace_root: &Path,
) -> Result<ScannedRowImage, lomo_core::LomoError> {
    let memo_files = list_memo_files(workspace_root)?;
    let mut image = ScannedRowImage {
        memo_rows: Vec::with_capacity(memo_files.len()),
        ..ScannedRowImage::default()
    };
    for path in &memo_files {
        let content = fs::read_to_string(path).map_err(|err| {
            storage(
                "memo_read_failed",
                &format!("cannot read {} for compare: {err}", path.display()),
            )
        })?;
        let memo_id = path
            .file_stem()
            .and_then(|s| s.to_str())
            .ok_or_else(|| validation("invalid_memo_filename", "memo file stem must be utf-8"))?
            .to_owned();
        // `index_memo_file` derives the lane from the same `trash/` parent convention.
        let trashed = path
            .parent()
            .and_then(|parent| parent.file_name())
            .and_then(|name| name.to_str())
            == Some(lomo_workspace::LEGACY_TRASH_ROOT_NAME);
        image
            .memo_rows
            .push((memo_id, fingerprint_content(&content), trashed));
        let facts = project_content_facts(&content)?;
        image.attachment_count = image
            .attachment_count
            .checked_add(
                u64::try_from(canonical_attachment_keys(&facts.attachment_paths).len())
                    .unwrap_or(u64::MAX),
            )
            .ok_or_else(|| corruption("rebuild_compare_failed", "attachment count overflow"))?;
    }
    // Marker-backed Direct trash bodies are durable workspace facts even when their optional
    // `trash/{id}.md` optimization has been removed. A record for a file-covered identity only
    // claims the lane — the file's row (and its attachment refs) survives indexing — while a
    // record without a file attests the whole row.
    let mut row_index_by_id: std::collections::HashMap<String, usize> = image
        .memo_rows
        .iter()
        .enumerate()
        .map(|(index, (memo_id, _, _))| (memo_id.clone(), index))
        .collect();
    for record in list_trash_records(workspace_root)? {
        let projection = ScannedTrashProjection::from_record(&record)?;
        if let Some(row) = row_index_by_id
            .get(&record.memo_id)
            .and_then(|&index| image.memo_rows.get_mut(index))
        {
            row.2 = true;
        } else {
            let new_index = image.memo_rows.len();
            image.memo_rows.push((
                record.memo_id.clone(),
                record.source_fingerprint.clone(),
                true,
            ));
            row_index_by_id.insert(record.memo_id.clone(), new_index);
            image.attachment_count = image
                .attachment_count
                .checked_add(
                    u64::try_from(
                        canonical_attachment_keys(&projection.memo.attachment_paths).len(),
                    )
                    .unwrap_or(u64::MAX),
                )
                .ok_or_else(|| corruption("rebuild_compare_failed", "attachment count overflow"))?;
        }
        image.trash_attestations.push((
            record.memo_id.clone(),
            record.trashed_at_ms,
            projection.attestation_digest()?,
        ));
    }
    Ok(image)
}

pub fn live_reconciled_result(
    connection: &Connection,
    high_water_revision: u64,
) -> Result<RebuildResult, lomo_core::LomoError> {
    let mut digest = ProjectionDigest::default();
    let mut file_count = 0_u64;
    let mut statement = connection
        .prepare("SELECT memo_id,file_fingerprint FROM memo ORDER BY memo_id")
        .map_err(|error| from_sqlite(&error))?;
    let rows = statement
        .query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })
        .map_err(|error| from_sqlite(&error))?;
    for row in rows {
        let (id, fingerprint) = row.map_err(|error| from_sqlite(&error))?;
        digest.update(&id, &fingerprint);
        file_count += 1;
    }
    let digest = digest.finish();
    let store_attachments: i64 = connection
        .query_row("SELECT COUNT(*) FROM attachment_ref", [], |row| row.get(0))
        .map_err(|error| from_sqlite(&error))?;
    let attachment_count = u64::try_from(store_attachments)
        .map_err(|_error| corruption("rebuild_compare_failed", "negative attachment count"))?;
    Ok(RebuildResult {
        memos_indexed: file_count,
        file_count,
        attachment_count,
        workspace_digest: digest.clone(),
        store_digest: digest,
        corrupt_lomo_isolated: 0,
        high_water_revision,
        rewritten: false,
    })
}

fn rebuild_result_from_evidence(
    evidence: CompareEvidence,
    memos_indexed: u64,
    high_water_revision: u64,
    rewritten: bool,
) -> RebuildResult {
    RebuildResult {
        memos_indexed,
        file_count: evidence.file_count,
        attachment_count: evidence.attachment_count,
        workspace_digest: evidence.workspace_digest,
        store_digest: evidence.store_digest,
        corrupt_lomo_isolated: 0,
        high_water_revision,
        rewritten,
    }
}

/// Whether any projected memo row is missing its file-native `time_part`.
///
/// Uses the narrow partial index `idx_memo_empty_time_part` so healthy projections pay one
/// empty-index probe regardless of library size.
pub fn has_empty_time_part(connection: &Connection) -> Result<bool, lomo_core::LomoError> {
    connection
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM memo INDEXED BY idx_memo_empty_time_part WHERE time_part = '')",
            [],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))
}

/// Live-projection fingerprint gate. `None` means the projection diverges and a rewrite is required.
pub fn try_reconcile_direct(
    workspace_root: &Path,
    connection: &Connection,
    high_water_revision: u64,
) -> Result<Option<RebuildResult>, lomo_core::LomoError> {
    if high_water_revision == 0 {
        return Ok(None);
    }
    let mut image = collect_direct_workspace_rows(workspace_root)?;
    let Some(evidence) = projection_matches_rows(connection, &mut image)? else {
        return Ok(None);
    };
    if crate::query::purged_memo_ids(connection)? != list_purged_memo_ids(workspace_root)? {
        return Ok(None);
    }
    let memos_indexed = evidence.file_count;
    Ok(Some(rebuild_result_from_evidence(
        evidence,
        memos_indexed,
        high_water_revision,
        false,
    )))
}

/// Fail-closed compare: workspace memo files vs store projection counts + digests.
fn compare_workspace_to_store(
    workspace_root: &Path,
    conn: &Connection,
) -> Result<CompareEvidence, lomo_core::LomoError> {
    let mut image = collect_direct_workspace_rows(workspace_root)?;
    projection_matches_rows(conn, &mut image)?.ok_or_else(|| {
        corruption(
            "rebuild_compare_failed",
            "workspace and store content digests diverge",
        )
    })
}

fn projection_matches_staged_rows(
    staged: &Connection,
    live: &Connection,
) -> Result<Option<CompareEvidence>, lomo_core::LomoError> {
    let mut memo_query = staged
        .prepare(
            "SELECT memo_id, fingerprint, trashed FROM rebuild_workspace_evidence ORDER BY memo_id",
        )
        .map_err(|error| from_sqlite(&error))?;
    let mut trash_query = staged
        .prepare(
            "SELECT memo_id, trashed_at_ms, trash_record_digest FROM rebuild_workspace_evidence
             WHERE trashed_at_ms IS NOT NULL ORDER BY memo_id",
        )
        .map_err(|error| from_sqlite(&error))?;
    let expected_memos = memo_query
        .query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get(2)?,
            ))
        })
        .map_err(|error| from_sqlite(&error))?;
    let expected_trash = trash_query
        .query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get(1)?,
                row.get::<_, String>(2)?,
            ))
        })
        .map_err(|error| from_sqlite(&error))?;
    let attachments: i64 = staged
        .query_row(
            "SELECT COALESCE(SUM(attachment_count),0) FROM rebuild_workspace_evidence",
            [],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))?;
    match_projection_rows(
        live,
        expected_memos.map(|row| row.map_err(|error| from_sqlite(&error))),
        expected_trash.map(|row| row.map_err(|error| from_sqlite(&error))),
        u64::try_from(attachments).map_err(|_negative| {
            corruption("rebuild_compare_failed", "negative attachment count")
        })?,
    )
}

/// The certification vector is the committed row image itself:
/// `memo(memo_id, file_fingerprint, is_trashed)` rows plus `memo_trash(memo_id,
/// trashed_at_ms, record_digest)` attestations. A live row and a trash claim can never
/// certify each other, and a rewritten record can never hide behind a stable claimed
/// fingerprint because `record_digest` covers every recoverable record fact.
fn projection_matches_rows(
    connection: &Connection,
    image: &mut ScannedRowImage,
) -> Result<Option<CompareEvidence>, lomo_core::LomoError> {
    image.memo_rows.sort();
    image.trash_attestations.sort();
    match_projection_rows(
        connection,
        image
            .memo_rows
            .iter()
            .map(|(id, fingerprint, trashed)| Ok((id, fingerprint, *trashed))),
        image
            .trash_attestations
            .iter()
            .map(|(id, time, digest)| Ok((id, *time, digest))),
        image.attachment_count,
    )
}

fn match_projection_rows<S: AsRef<str>, T: AsRef<str>>(
    connection: &Connection,
    expected_memos: impl IntoIterator<Item = Result<(S, S, bool), lomo_core::LomoError>>,
    expected_trash: impl IntoIterator<Item = Result<(T, i64, T), lomo_core::LomoError>>,
    attachments: u64,
) -> Result<Option<CompareEvidence>, lomo_core::LomoError> {
    let mut file_count = 0_u64;
    let mut digest = ProjectionDigest::default();
    let mut statement = connection
        .prepare("SELECT memo_id,file_fingerprint,is_trashed FROM memo ORDER BY memo_id")
        .map_err(|error| from_sqlite(&error))?;
    let mut rows = statement.query([]).map_err(|error| from_sqlite(&error))?;
    for expected in expected_memos {
        let (memo_id, fingerprint, trashed) = expected?;
        let memo_id = memo_id.as_ref();
        let fingerprint = fingerprint.as_ref();
        let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? else {
            return Ok(None);
        };
        let stored_id: String = row.get(0).map_err(|error| from_sqlite(&error))?;
        let stored_fingerprint: String = row.get(1).map_err(|error| from_sqlite(&error))?;
        let stored_trashed: i64 = row.get(2).map_err(|error| from_sqlite(&error))?;
        if stored_id != memo_id
            || stored_fingerprint != fingerprint
            || (stored_trashed != 0) != trashed
        {
            return Ok(None);
        }
        file_count += 1;
        digest.update(memo_id, &format!("{fingerprint}:{}", u8::from(trashed)));
    }
    if rows.next().map_err(|error| from_sqlite(&error))?.is_some() {
        return Ok(None);
    }
    let mut statement = connection
        .prepare("SELECT memo_id,trashed_at_ms,record_digest FROM memo_trash ORDER BY memo_id")
        .map_err(|error| from_sqlite(&error))?;
    let mut rows = statement.query([]).map_err(|error| from_sqlite(&error))?;
    for expected in expected_trash {
        let (memo_id, timestamp, digest) = expected?;
        let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? else {
            return Ok(None);
        };
        let stored = (
            row.get::<_, String>(0)
                .map_err(|error| from_sqlite(&error))?,
            row.get::<_, i64>(1).map_err(|error| from_sqlite(&error))?,
            row.get::<_, String>(2)
                .map_err(|error| from_sqlite(&error))?,
        );
        if stored.0 != memo_id.as_ref() || stored.1 != timestamp || stored.2 != digest.as_ref() {
            return Ok(None);
        }
    }
    if rows.next().map_err(|error| from_sqlite(&error))?.is_some() {
        return Ok(None);
    }
    let store_attachments: i64 = connection
        .query_row("SELECT COUNT(*) FROM attachment_ref", [], |row| row.get(0))
        .map_err(|error| from_sqlite(&error))?;
    let store_attachment_count = u64::try_from(store_attachments)
        .map_err(|_error| corruption("rebuild_compare_failed", "negative attachment count"))?;
    if store_attachment_count != attachments {
        return Ok(None);
    }
    let digest = digest.finish();
    Ok(Some(CompareEvidence {
        file_count,
        attachment_count: store_attachment_count,
        workspace_digest: digest.clone(),
        store_digest: digest,
    }))
}

fn projection_matches_pins(
    live: &Connection,
    staged: &Connection,
) -> Result<bool, lomo_core::LomoError> {
    Ok(projection_query_matches(
        live,
        staged,
        "SELECT memo_id,pinned_at_ms FROM memo_pin ORDER BY memo_id",
        |row| Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?)),
    )? && projection_query_matches(
        live,
        staged,
        "SELECT memo_id FROM memo WHERE is_pinned=1 ORDER BY memo_id",
        |row| row.get::<_, String>(0),
    )?)
}

fn projection_matches_history(
    live: &Connection,
    staged: &Connection,
) -> Result<bool, lomo_core::LomoError> {
    projection_query_matches(
        live,
        staged,
        "SELECT memo_id,history_record_id,revision,created_at_ms,file_fingerprint
         FROM revision_index ORDER BY memo_id,history_record_id",
        |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, i64>(2)?,
                row.get::<_, i64>(3)?,
                row.get::<_, String>(4)?,
            ))
        },
    )
}

fn projection_query_matches<T: PartialEq>(
    live: &Connection,
    staged: &Connection,
    sql: &str,
    read: impl Fn(&rusqlite::Row<'_>) -> rusqlite::Result<T>,
) -> Result<bool, lomo_core::LomoError> {
    let mut live_statement = live.prepare(sql).map_err(|error| from_sqlite(&error))?;
    let mut staged_statement = staged.prepare(sql).map_err(|error| from_sqlite(&error))?;
    let mut actual = live_statement
        .query_map([], &read)
        .map_err(|error| from_sqlite(&error))?;
    let mut expected = staged_statement
        .query_map([], &read)
        .map_err(|error| from_sqlite(&error))?;
    loop {
        match (
            actual
                .next()
                .transpose()
                .map_err(|error| from_sqlite(&error))?,
            expected
                .next()
                .transpose()
                .map_err(|error| from_sqlite(&error))?,
        ) {
            (None, None) => return Ok(true),
            (Some(actual), Some(expected)) if actual == expected => {}
            _ => return Ok(false),
        }
    }
}

fn copy_saf_private_state(live_db: &Path, target: &Connection) -> Result<(), lomo_core::LomoError> {
    if !live_db.exists() {
        return Ok(());
    }
    let live = Connection::open_with_flags(live_db, OpenFlags::SQLITE_OPEN_READ_ONLY)
        .map_err(|error| from_sqlite(&error))?;
    // An explicitly unpinned durable state also overrides old private cache evidence.
    let mut statement = live
        .prepare("SELECT memo_id,pinned_at_ms FROM memo_pin")
        .map_err(|error| from_sqlite(&error))?;
    let rows = statement
        .query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?))
        })
        .map_err(|error| from_sqlite(&error))?;
    let mut copy_legacy_pin = target
        .prepare(
            "INSERT OR IGNORE INTO memo_pin(memo_id,pinned_at_ms)
         SELECT ?1,?2 WHERE EXISTS(SELECT 1 FROM memo WHERE memo_id=?1)
         AND NOT EXISTS(SELECT 1 FROM rebuild_pin_attestation WHERE memo_id=?1)",
        )
        .map_err(|error| from_sqlite(&error))?;
    for row in rows {
        let (memo_id, timestamp) = row.map_err(|error| from_sqlite(&error))?;
        copy_legacy_pin
            .execute(params![memo_id, timestamp])
            .map_err(|error| from_sqlite(&error))?;
    }
    target.execute(
        "UPDATE memo SET is_pinned=1 WHERE is_pinned=0 AND memo_id IN (SELECT memo_id FROM memo_pin)",
        [],
    ).map_err(|error| from_sqlite(&error))?;
    if table_exists(&live, "saf_mutation_operation")? {
        copy_saf_operation_rows(&live, target)?;
    }
    if table_exists(&live, "saf_doc_cache")? {
        copy_saf_doc_cache_rows(&live, target)?;
    }
    if table_exists(&live, "media_index")? {
        copy_media_geometry_rows(&live, target)?;
    }
    Ok(())
}

fn copy_media_geometry_rows(
    live: &Connection,
    target: &Connection,
) -> Result<(), lomo_core::LomoError> {
    let mut select = live.prepare(
        "SELECT source_key, size_bytes, source_stamp, content_blake3, width, height, orientation, thumbhash
         FROM media_index"
    ).map_err(|error| from_sqlite(&error))?;
    let mut insert = target
        .prepare("INSERT INTO media_index VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)")
        .map_err(|error| from_sqlite(&error))?;
    let mut rows = select.query([]).map_err(|error| from_sqlite(&error))?;
    while let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? {
        let sql_value = |i| {
            row.get_ref(i)
                .map(rusqlite::types::ToSqlOutput::Borrowed)
                .map_err(|error| from_sqlite(&error))
        };
        insert
            .execute(params![
                sql_value(0)?,
                sql_value(1)?,
                sql_value(2)?,
                sql_value(3)?,
                sql_value(4)?,
                sql_value(5)?,
                sql_value(6)?,
                sql_value(7)?,
            ])
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn copy_saf_doc_cache_rows(
    live: &Connection,
    target: &Connection,
) -> Result<(), lomo_core::LomoError> {
    let mut statement = live
        .prepare(
            "SELECT tree_uri, parent_doc_id, display_name, relative_path, document_id,
                    size_bytes, last_modified_ms, updated_at_ms
             FROM saf_doc_cache",
        )
        .map_err(|error| from_sqlite(&error))?;
    let rows = statement
        .query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, String>(4)?,
                row.get::<_, i64>(5)?,
                row.get::<_, i64>(6)?,
                row.get::<_, i64>(7)?,
            ))
        })
        .map_err(|error| from_sqlite(&error))?;
    let mut insert = target
        .prepare(
            "INSERT OR REPLACE INTO saf_doc_cache (
                 tree_uri, parent_doc_id, display_name, relative_path, document_id,
                 size_bytes, last_modified_ms, updated_at_ms
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
        )
        .map_err(|error| from_sqlite(&error))?;
    for row in rows {
        let values = row.map_err(|error| from_sqlite(&error))?;
        insert
            .execute(params![
                values.0, values.1, values.2, values.3, values.4, values.5, values.6, values.7
            ])
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn copy_saf_operation_rows(
    live: &Connection,
    target: &Connection,
) -> Result<(), lomo_core::LomoError> {
    if table_column_exists(live, "saf_mutation_operation", "reminder_ids_json")? {
        let mut statement = live
            .prepare(
                "SELECT operation_id,mutation_digest,memo_id,core_revision,event_sequence,content_revision,file_fingerprint,reminder_ids_json \
                 FROM saf_mutation_operation",
            )
            .map_err(|error| from_sqlite(&error))?;
        let rows = statement
            .query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, i64>(3)?,
                    row.get::<_, i64>(4)?,
                    row.get::<_, i64>(5)?,
                    row.get::<_, String>(6)?,
                    row.get::<_, Option<String>>(7)?,
                ))
            })
            .map_err(|error| from_sqlite(&error))?;
        for row in rows {
            let values = row.map_err(|error| from_sqlite(&error))?;
            target
                .execute(
                    "INSERT INTO saf_mutation_operation(operation_id,mutation_digest,memo_id,core_revision,event_sequence,content_revision,file_fingerprint,reminder_ids_json) VALUES(?1,?2,?3,?4,?5,?6,?7,?8)",
                    params![values.0, values.1, values.2, values.3, values.4, values.5, values.6, values.7],
                )
                .map_err(|error| from_sqlite(&error))?;
        }
    } else {
        let mut statement = live
            .prepare(
                "SELECT operation_id,mutation_digest,memo_id,core_revision,event_sequence,content_revision,file_fingerprint \
                 FROM saf_mutation_operation",
            )
            .map_err(|error| from_sqlite(&error))?;
        let rows = statement
            .query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, i64>(3)?,
                    row.get::<_, i64>(4)?,
                    row.get::<_, i64>(5)?,
                    row.get::<_, String>(6)?,
                ))
            })
            .map_err(|error| from_sqlite(&error))?;
        for row in rows {
            let values = row.map_err(|error| from_sqlite(&error))?;
            target
                .execute(
                    "INSERT INTO saf_mutation_operation(operation_id,mutation_digest,memo_id,core_revision,event_sequence,content_revision,file_fingerprint) VALUES(?1,?2,?3,?4,?5,?6,?7)",
                    params![values.0, values.1, values.2, values.3, values.4, values.5, values.6],
                )
                .map_err(|error| from_sqlite(&error))?;
        }
    }
    Ok(())
}

fn table_exists(connection: &Connection, name: &str) -> Result<bool, lomo_core::LomoError> {
    let count: i64 = connection
        .query_row(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?1",
            params![name],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(count == 1)
}

fn table_column_exists(
    connection: &Connection,
    table: &str,
    column: &str,
) -> Result<bool, lomo_core::LomoError> {
    let mut statement = connection
        .prepare(&format!("PRAGMA table_info({table})"))
        .map_err(|error| from_sqlite(&error))?;
    let rows = statement
        .query_map([], |row| row.get::<_, String>(1))
        .map_err(|error| from_sqlite(&error))?;
    for row in rows {
        if row.map_err(|error| from_sqlite(&error))? == column {
            return Ok(true);
        }
    }
    Ok(false)
}

fn remove_file_if_exists(path: &Path, context: &str) -> Result<(), lomo_core::LomoError> {
    match fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(storage(
            "sqlite_temp_remove_failed",
            &format!("cannot remove {context} {}: {error}", path.display()),
        )),
    }
}

/// Crash-safe live DB replace.
///
/// Strategy:
/// 1. Never delete the sole good live DB without a verified temp replacement.
/// 2. `live → bak`, then `temp → live`, then delete bak (and WAL/SHM).
/// 3. Resume rules when phase=`replacing`:
///    - temp missing + live exists + integrity OK → rename already completed → success
///    - temp exists → finish replace from temp
///    - temp missing + live missing + bak exists → restore bak then fail closed if no temp
///    - temp missing + live bad/missing + no bak → storage error (cannot invent a DB)
fn finish_atomic_replace(
    live_db: &Path,
    temp_db: &Path,
    live_bak: &Path,
) -> Result<(), lomo_core::LomoError> {
    if let Some(parent) = live_db.parent() {
        fs::create_dir_all(parent).map_err(|err| {
            storage(
                "sqlite_dir_create_failed",
                &format!("cannot create sqlite dir: {err}"),
            )
        })?;
    }

    remove_wal_shm(live_db);
    remove_wal_shm(temp_db);
    remove_wal_shm(live_bak);

    let temp_ok = temp_db.exists() && db_quick_check_ok(temp_db)?;

    if !temp_ok {
        let live_ok = live_db.exists() && db_quick_check_ok(live_db)?;
        if live_ok {
            // Rename temp→live already happened (or temp was never needed): complete as success.
            drop(fs::remove_file(live_bak));
            return Ok(());
        }
        // Live is missing/corrupt; try bak as last resort only if it integrity-checks.
        if live_bak.exists() && db_quick_check_ok(live_bak)? {
            fs::rename(live_bak, live_db).map_err(|err| {
                storage(
                    "sqlite_replace_bak_restore_failed",
                    &format!("cannot restore bak to live: {err}"),
                )
            })?;
            // Still no temp to install — surface that rebuild replace cannot complete without temp.
            // But a good live is restored so the store is not destroyed.
            return Ok(());
        }
        return Err(storage(
            "sqlite_replace_no_good_db",
            "rebuild replace cannot complete: temp missing and live not integrity-ok",
        ));
    }

    // Temp is good. Promote it without deleting live first.
    if live_db.exists() {
        // Replace any prior bak, then move live aside.
        drop(fs::remove_file(live_bak));
        fs::rename(live_db, live_bak).map_err(|err| {
            storage(
                "sqlite_replace_live_to_bak_failed",
                &format!("cannot rename live sqlite to bak: {err}"),
            )
        })?;
    }
    fs::rename(temp_db, live_db).map_err(|err| {
        // Best-effort: put live back if rename failed and bak is present.
        if live_bak.exists() && !live_db.exists() {
            drop(fs::rename(live_bak, live_db));
        }
        storage(
            "sqlite_replace_rename_failed",
            &format!("cannot rename temp sqlite into place: {err}"),
        )
    })?;
    drop(fs::remove_file(live_bak));
    remove_wal_shm(live_db);
    Ok(())
}

fn remove_wal_shm(db: &Path) {
    drop(fs::remove_file(PathBuf::from(format!(
        "{}-wal",
        db.display()
    ))));
    drop(fs::remove_file(PathBuf::from(format!(
        "{}-shm",
        db.display()
    ))));
    drop(fs::remove_file(db.with_extension("db-wal")));
    drop(fs::remove_file(db.with_extension("db-shm")));
}

fn db_quick_check_ok(path: &Path) -> Result<bool, lomo_core::LomoError> {
    let conn = Connection::open(path).map_err(|err| from_sqlite(&err))?;
    let ok: String = conn
        .query_row("PRAGMA quick_check", [], |row| row.get(0))
        .map_err(|err| from_sqlite(&err))?;
    Ok(ok.eq_ignore_ascii_case("ok"))
}

fn ensure_quick_check(conn: &Connection, label: &str) -> Result<(), lomo_core::LomoError> {
    let ok: String = conn
        .query_row("PRAGMA quick_check", [], |row| row.get(0))
        .map_err(|err| from_sqlite(&err))?;
    if !ok.eq_ignore_ascii_case("ok") {
        return Err(corruption(
            "rebuild_integrity_failed",
            &format!("{label} database failed quick_check"),
        ));
    }
    Ok(())
}

/// Returns the write gate for a store that may be mid-rebuild.
#[must_use]
pub fn write_gate_for_checkpoint(workspace_root: &Path) -> WriteGate {
    let checkpoint_path = workspace_root
        .join(SQLITE_DIR_NAME)
        .join("rebuild.checkpoint.json");
    if !checkpoint_path.exists() {
        return WriteGate::Ready;
    }
    match load_or_init_checkpoint(&checkpoint_path) {
        Ok(cp) if cp.phase != RebuildPhase::Complete => WriteGate::RebuildingReadOnly,
        _ => WriteGate::Ready,
    }
}

/// Rejects mutations while rebuilding (helper for callers).
///
/// # Errors
///
/// Returns `store_rebuilding` when the gate is read-only.
pub fn ensure_writable(gate: WriteGate) -> Result<(), lomo_core::LomoError> {
    if gate == WriteGate::RebuildingReadOnly {
        return Err(busy(
            "store_rebuilding",
            "write and sync are rejected during rebuild",
        ));
    }
    Ok(())
}

fn load_or_init_checkpoint(path: &Path) -> Result<RebuildCheckpoint, lomo_core::LomoError> {
    if path.exists() {
        let text = fs::read_to_string(path).map_err(|err| {
            storage(
                "rebuild_checkpoint_read_failed",
                &format!("cannot read checkpoint: {err}"),
            )
        })?;
        let value: serde_json::Value = serde_json::from_str(&text).map_err(|err| {
            corruption(
                "rebuild_checkpoint_corrupt",
                &format!("cannot parse checkpoint: {err}"),
            )
        })?;
        let phase = value
            .get("phase")
            .and_then(|v| v.as_str())
            .ok_or_else(|| corruption("rebuild_checkpoint_corrupt", "missing phase"))?;
        let scanned = value
            .get("scanned")
            .and_then(serde_json::Value::as_u64)
            .unwrap_or(0);
        let total_hint = value
            .get("total_hint")
            .and_then(serde_json::Value::as_u64)
            .unwrap_or(0);
        let isolated = value
            .get("isolated")
            .and_then(serde_json::Value::as_u64)
            .unwrap_or(0);
        return Ok(RebuildCheckpoint {
            phase: RebuildPhase::parse(phase)?,
            scanned,
            total_hint,
            isolated,
        });
    }
    Ok(RebuildCheckpoint {
        phase: RebuildPhase::Starting,
        scanned: 0,
        total_hint: 0,
        isolated: 0,
    })
}

fn save_checkpoint(
    path: &Path,
    checkpoint: &RebuildCheckpoint,
) -> Result<(), lomo_core::LomoError> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|err| {
            storage(
                "sqlite_dir_create_failed",
                &format!("cannot create sqlite dir: {err}"),
            )
        })?;
    }
    let json = serde_json::json!({
        "phase": checkpoint.phase.as_str(),
        "scanned": checkpoint.scanned,
        "total_hint": checkpoint.total_hint,
        "isolated": checkpoint.isolated,
    });
    let tmp = path.with_extension("json.tmp");
    fs::write(&tmp, json.to_string()).map_err(|err| {
        storage(
            "rebuild_checkpoint_write_failed",
            &format!("cannot write checkpoint: {err}"),
        )
    })?;
    fs::rename(&tmp, path).map_err(|err| {
        storage(
            "rebuild_checkpoint_rename_failed",
            &format!("cannot rename checkpoint: {err}"),
        )
    })?;
    Ok(())
}

fn create_or_open_temp(
    temp_db: &Path,
    checkpoint: &RebuildCheckpoint,
) -> Result<Connection, lomo_core::LomoError> {
    if checkpoint.phase == RebuildPhase::Starting || !temp_db.exists() {
        create_schema_db(temp_db)
    } else {
        open_temp_existing(temp_db)
    }
}

fn open_temp_existing(temp_db: &Path) -> Result<Connection, lomo_core::LomoError> {
    let conn = Connection::open(temp_db).map_err(|err| from_sqlite(&err))?;
    conn.pragma_update(None, "foreign_keys", "ON")
        .map_err(|err| from_sqlite(&err))?;
    let version = conn
        .pragma_query_value(None, "user_version", |row| row.get(0))
        .map_err(|error| from_sqlite(&error))?;
    crate::content_db::register_writer(&conn, temp_db, version < 31)?;
    crate::open::admit_schema(&conn, false, version)?;
    Ok(conn)
}

fn list_memo_files(workspace_root: &Path) -> Result<Vec<PathBuf>, lomo_core::LomoError> {
    let mut out = Vec::new();
    collect_md_files(
        &workspace_root.join(lomo_workspace::MEMO_ROOT_NAME),
        &mut out,
    )?;
    // A legacy physical trash body is considered only when no canonical workspace trash record
    // exists.  Once the record is present, the body/metadata in that record is the sole rebuild
    // authority and the file is merely an optional local optimization.
    let mut legacy_trash = Vec::new();
    collect_md_files(
        &workspace_root.join(lomo_workspace::LEGACY_TRASH_ROOT_NAME),
        &mut legacy_trash,
    )?;
    let purged = list_purged_memo_ids(workspace_root)?;
    let recorded: BTreeSet<_> = list_trash_records(workspace_root)?
        .into_iter()
        .map(|record| record.memo_id)
        .collect();
    for path in legacy_trash {
        let memo_id = path
            .file_stem()
            .and_then(|stem| stem.to_str())
            .ok_or_else(|| {
                validation(
                    "invalid_memo_filename",
                    "trash memo file stem must be utf-8",
                )
            })?;
        // A permanent-delete tombstone retires the memo identity entirely: a stale body file
        // can never resurrect it.
        if purged.contains(memo_id) {
            continue;
        }
        if !recorded.contains(memo_id) {
            out.push(path);
        }
    }
    out.sort();
    Ok(out)
}

fn list_trash_records(workspace_root: &Path) -> Result<Vec<TrashRecordV1>, lomo_core::LomoError> {
    let directory = workspace_root.join(lomo_workspace::TRASH_RECORD_DIRECTORY);
    if !directory.exists() {
        return Ok(Vec::new());
    }
    let mut records = Vec::new();
    for entry in fs::read_dir(&directory).map_err(|error| {
        storage(
            "trash_record_list_failed",
            &format!("cannot list durable trash records: {error}"),
        )
    })? {
        let entry = entry.map_err(|error| {
            storage(
                "trash_record_list_failed",
                &format!("cannot read durable trash record entry: {error}"),
            )
        })?;
        let path = entry.path();
        if path.extension().and_then(|extension| extension.to_str()) != Some("md") {
            continue;
        }
        let bytes = fs::read(&path).map_err(|error| {
            storage(
                "trash_record_read_failed",
                &format!(
                    "cannot read durable trash record {}: {error}",
                    path.display()
                ),
            )
        })?;
        let record = decode_trash_record(&bytes)?;
        let expected = trash_record_relative_path(&record.memo_id, &record.source_path)?;
        if path != workspace_root.join(expected.as_str()) {
            return Err(corruption(
                "trash_record_path_mismatch",
                "durable trash record is not stored at its canonical source-labelled path",
            ));
        }
        records.push(record);
    }
    // Permanent-delete tombstones are the suppression authority: a purged memo id must never
    // re-project from a stray, rewritten, or peer-redelivered trash record.
    let purged = list_purged_memo_ids(workspace_root)?;
    records.retain(|record| !purged.contains(&record.memo_id));
    records.sort_by(|left, right| left.memo_id.cmp(&right.memo_id));
    Ok(records)
}

fn index_trash_record(
    conn: &Connection,
    record: &TrashRecordV1,
) -> Result<(), lomo_core::LomoError> {
    // `from_record` is the single record→projection construction: attachment evidence
    // comes from the recoverable body, never from the declared `attachments` payload.
    let projection = ScannedTrashProjection::from_record(record)?;
    index_scanned_memo_with_lifecycle(conn, &projection.memo, true)?;
    conn.execute(
        "INSERT OR REPLACE INTO memo_trash(memo_id,trashed_at_ms,record_digest) VALUES(?1,?2,?3)",
        params![
            record.memo_id,
            record.trashed_at_ms,
            projection.attestation_digest()?,
        ],
    )
    .map_err(|error| from_sqlite(&error))?;
    conn.execute(
        "UPDATE memo SET is_trashed=1 WHERE memo_id=?1",
        params![record.memo_id],
    )
    .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn apply_trash_record_state(
    conn: &Connection,
    records: &[TrashRecordV1],
) -> Result<(), lomo_core::LomoError> {
    for record in records {
        let digest = ScannedTrashProjection::from_record(record)?.attestation_digest()?;
        conn.execute(
            "INSERT OR REPLACE INTO memo_trash(memo_id,trashed_at_ms,record_digest) VALUES(?1,?2,?3)",
            params![record.memo_id, record.trashed_at_ms, digest],
        )
        .map_err(|error| from_sqlite(&error))?;
        conn.execute(
            "UPDATE memo SET is_trashed=1 WHERE memo_id=?1",
            params![record.memo_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn collect_md_files(dir: &Path, out: &mut Vec<PathBuf>) -> Result<(), lomo_core::LomoError> {
    if !dir.exists() {
        return Ok(());
    }
    for entry in fs::read_dir(dir).map_err(|err| {
        storage(
            "memo_list_failed",
            &format!("cannot list {}: {err}", dir.display()),
        )
    })? {
        let entry = entry.map_err(|err| {
            storage(
                "memo_list_failed",
                &format!("cannot read memo entry: {err}"),
            )
        })?;
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) == Some("md") {
            out.push(path);
        }
    }
    Ok(())
}

fn index_memo_file(conn: &Connection, path: &Path) -> Result<(), lomo_core::LomoError> {
    let content = fs::read_to_string(path).map_err(|err| {
        storage(
            "memo_read_failed",
            &format!("cannot read {} for rebuild: {err}", path.display()),
        )
    })?;
    let memo_id = path
        .file_stem()
        .and_then(|s| s.to_str())
        .ok_or_else(|| validation("invalid_memo_filename", "memo file stem must be utf-8"))?
        .to_owned();
    let fingerprint = fingerprint_content(&content);
    let facts = project_content_facts(&content)?;
    // The workspace parser is the sole reminder authority.  Direct-mode files are plain
    // Markdown bodies in the same grammar as SAF documents; carry its typed references into the
    // projection instead of manufacturing an empty `reminders_json` value.
    let reminders = project_reminder_references(&content, &memo_id)?;
    let parent_name = path
        .parent()
        .and_then(|p| p.file_name())
        .and_then(|n| n.to_str())
        .unwrap_or(lomo_workspace::MEMO_ROOT_NAME);
    let source_path = format!("{parent_name}/{memo_id}.md");
    let modified = fs::metadata(path)
        .and_then(|metadata| metadata.modified())
        .map_err(|error| {
            storage(
                "memo_chronology_unavailable",
                &format!("cannot read {} modification time: {error}", path.display()),
            )
        })?;
    let duration = modified
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|_error| {
            validation(
                "invalid_memo_chronology",
                "direct memo modification time must be after the Unix epoch",
            )
        })?;
    let chronology_epoch_ms = i64::try_from(duration.as_millis()).map_err(|_error| {
        validation(
            "invalid_memo_chronology",
            "direct memo modification epoch exceeds i64 milliseconds",
        )
    })?;
    if chronology_epoch_ms <= 0 {
        return Err(validation(
            "invalid_memo_chronology",
            "direct memo modification epoch must be positive",
        ));
    }
    index_scanned_memo(
        conn,
        &ScannedMemoProjection {
            memo_id,
            source_path,
            time_part: String::new(),
            file_fingerprint: fingerprint,
            chronology_epoch_ms,
            body: content,
            tags: facts.tags,
            attachment_paths: facts.attachment_paths,
            has_todo: facts.has_todo,
            has_url: facts.has_url,
            reminders,
        },
    )
}

fn index_scanned_memo(
    conn: &Connection,
    memo: &ScannedMemoProjection,
) -> Result<(), lomo_core::LomoError> {
    index_scanned_memo_with_lifecycle(conn, memo, memo.source_path.starts_with("trash/"))
}

fn index_scanned_memo_with_lifecycle(
    conn: &Connection,
    memo: &ScannedMemoProjection,
    is_trashed: bool,
) -> Result<(), lomo_core::LomoError> {
    validate_scanned_projection(memo)?;
    let preview = body_preview(&memo.body);
    let word_count = count_words(&memo.body);
    let char_count = count_characters(&memo.body);
    let has_todo = i64::from(memo.has_todo);
    let has_url = i64::from(memo.has_url);
    let has_attachment = i64::from(!memo.attachment_paths.is_empty());
    let is_trashed = i64::from(is_trashed);
    let reminders_json = serde_json::to_string(&memo.reminders)
        .map_err(|error| validation("invalid_reminder_projection", &error.to_string()))?;
    let (image_urls_json, has_open_todo) = project_body_facts(&memo.body)?;
    let has_open_todo = i64::from(has_open_todo);

    // Skip if already indexed (resume).
    let exists: i64 = conn
        .query_row(
            "SELECT COUNT(*) FROM memo WHERE memo_id = ?1",
            params![memo.memo_id],
            |row| row.get(0),
        )
        .map_err(|err| from_sqlite(&err))?;
    if exists > 0 {
        return Ok(());
    }

    conn.execute(
        "INSERT INTO memo(memo_id, source_path, time_part, file_fingerprint, has_todo, has_open_todo, has_url, has_attachment, \
         created_at_ms, updated_at_ms, body_preview, body, word_count, char_count, content_revision, reminders_json, image_urls_json, is_pinned, is_trashed, review_hash) \
         VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?9,?10,lomo_stage_body(?11),?12,?13,1,?14,?15,0,?16,?17)",
        params![
            &memo.memo_id,
            &memo.source_path,
            &memo.time_part,
            &memo.file_fingerprint,
            has_todo,
            has_open_todo,
            has_url,
            has_attachment,
            memo.chronology_epoch_ms,
            preview,
            &memo.body,
            word_count,
            char_count,
            reminders_json,
            image_urls_json,
            is_trashed,
            crate::search::collector::memo_review_hash(&memo.memo_id),
        ],
    )
    .map_err(|err| from_sqlite(&err))?;
    for tag in &memo.tags {
        rehydrate_tag(conn, &memo.memo_id, tag)?;
    }
    // Destinations that cannot name a workspace file (external objects, root escapes) carry no
    // attachment key and get no `attachment_ref` row.
    for key in canonical_attachment_keys(&memo.attachment_paths) {
        conn.execute(
            "INSERT OR IGNORE INTO attachment_ref(memo_id, relative_path) VALUES(?1, ?2)",
            params![memo.memo_id, &key],
        )
        .map_err(|err| from_sqlite(&err))?;
    }
    Ok(())
}

fn validate_scanned_projection(memo: &ScannedMemoProjection) -> Result<(), lomo_core::LomoError> {
    if memo.memo_id.is_empty() || memo.memo_id.len() > 512 {
        return Err(validation(
            "invalid_memo_id",
            "scanned memo id is empty or too long",
        ));
    }
    let _path = lomo_workspace::WorkspaceRelativePath::parse(&memo.source_path)?;
    let _fingerprint = lomo_workspace::SourceFingerprint::parse(&memo.file_fingerprint)?;
    if memo.chronology_epoch_ms <= 0 {
        return Err(validation(
            "invalid_memo_chronology",
            "scanned memo chronology must be a positive epoch millisecond",
        ));
    }
    if memo.time_part.len() > 32
        || memo.time_part.contains('_')
        || memo.time_part.chars().any(char::is_control)
    {
        return Err(validation(
            "invalid_memo_time_part",
            "scanned memo time_part must be bounded without '_' or controls",
        ));
    }

    Ok(())
}

fn rehydrate_tag(conn: &Connection, memo_id: &str, tag: &str) -> Result<(), lomo_core::LomoError> {
    if tag.is_empty() || tag.len() > 128 || tag.contains('\'') {
        return Err(validation(
            "invalid_tag_on_rebuild",
            "durable state tag is invalid",
        ));
    }
    conn.execute("INSERT OR IGNORE INTO tag(name) VALUES(?1)", params![tag])
        .map_err(|err| from_sqlite(&err))?;
    let tag_id: i64 = conn
        .query_row("SELECT id FROM tag WHERE name = ?1", params![tag], |row| {
            row.get(0)
        })
        .map_err(|err| from_sqlite(&err))?;
    conn.execute(
        "INSERT OR IGNORE INTO memo_tag(memo_id, tag_id) VALUES(?1, ?2)",
        params![memo_id, tag_id],
    )
    .map_err(|err| from_sqlite(&err))?;
    Ok(())
}
