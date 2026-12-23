//! Publish verified document facts or acknowledge them after rebuilding the projection.
//! Only a normal commit mutates memo rows and advances the clock. Both paths record the
//! same receipt in the transaction that established the result.

use std::collections::{BTreeMap, BTreeSet};

use lomo_core::LomoError;
use rusqlite::{Connection, OptionalExtension, Transaction, params};

use super::{
    SafPermanentDeleteMemoResult, SafPermanentDeleteTarget, SafProjectionCommitResult,
    SafProjectionMutation, SafProjectionMutationKind as Kind, ScannedMemoProjection,
    ScannedTrashProjection, bump_counters, current_time_ms, delete_memo_row, fingerprint_content,
    index_scanned_history_revision, persisted_revision, saf_projection_scopes, stored_revision,
    update_document_fingerprint, upsert_saf_projection, validate_scanned_projection,
};
use crate::error::{conflict, corruption, from_sqlite, validation};
use crate::{DocumentPublication, ProjectionClock, RebuiltPublicationEvidence};

#[derive(Clone, Copy)]
pub enum Publication<'a> {
    Commit,
    Rebuilt(ProjectionClock, RebuiltPublicationEvidence<'a>),
}

pub fn publish(
    connection: &Connection,
    publication: &DocumentPublication,
    mode: Publication<'_>,
) -> Result<(SafProjectionCommitResult, ProjectionClock), LomoError> {
    publication.validate()?;
    let mutation = &publication.mutation;
    if matches!(mode, Publication::Commit) {
        validate_command(mutation)?;
    }
    let json = serde_json::to_string(publication)
        .map_err(|error| corruption("publication_digest_failed", &error.to_string()))?;
    let digest = fingerprint_content(&json);
    let tx = connection
        .unchecked_transaction()
        .map_err(|error| from_sqlite(&error))?;
    if let Some(receipt) = find_publication_receipt(&tx, mutation, &digest)? {
        // Replay returns the old operation's receipt, even if the library has since advanced.
        return Ok((receipt, crate::read_projection_clock(&tx)?));
    }
    let (current, clock, (content_revision, file_fingerprint)) = match mode {
        Publication::Commit => {
            let result = apply_change(&tx, mutation)?;
            if let Some(history) = &publication.history {
                index_scanned_history_revision(&tx, history)?;
            }
            let current = bump_counters(&tx)?;
            (current, current, result)
        }
        Publication::Rebuilt(clock, evidence) => {
            let current = crate::read_projection_clock(&tx)?;
            if clock.core_revision == 0
                || clock.event_sequence == 0
                || clock.core_revision > current.core_revision
                || clock.event_sequence > current.event_sequence
            {
                return Err(corruption(
                    "recovery_clock_mismatch",
                    "rebuild must retain the frozen operation publication clock",
                ));
            }
            (
                current,
                clock,
                verify_rebuilt_publication(&tx, publication, evidence)?,
            )
        }
    };
    tx.execute(
        "INSERT INTO saf_mutation_operation( \
         operation_id,mutation_digest,memo_id,core_revision,event_sequence,content_revision,file_fingerprint \
         ) VALUES(?1,?2,?3,?4,?5,?6,?7)",
        params![
            &mutation.operation_id, &digest, &mutation.memo_id,
            persisted_revision(clock.core_revision)?, persisted_revision(clock.event_sequence)?,
            persisted_revision(content_revision)?, &file_fingerprint,
        ],
    ).map_err(|error| from_sqlite(&error))?;
    tx.commit().map_err(|error| from_sqlite(&error))?;
    let receipt = SafProjectionCommitResult {
        operation_id: mutation.operation_id.clone(),
        memo_id: mutation.memo_id.clone(),
        core_revision: clock.core_revision,
        event_sequence: clock.event_sequence,
        content_revision,
        file_fingerprint,
        scopes: saf_projection_scopes(mutation.kind),
        idempotent_replay: matches!(mode, Publication::Rebuilt(..)),
        deleted_memos: batch_deleted_facts(mutation),
    };
    Ok((receipt, current))
}

fn apply_change(
    tx: &Transaction<'_>,
    mutation: &SafProjectionMutation,
) -> Result<(u64, String), LomoError> {
    match mutation.kind {
        Kind::Create => {
            let projection = scanned_memo(mutation)?;
            let pending = verify_create(tx, mutation, projection)?;
            validate_scanned_projection(projection)?;
            let result = write_projection(tx, projection, published_revision(mutation)?)?;
            if pending {
                tx.execute(
                    "UPDATE memo SET pending_operation_id = NULL WHERE memo_id = ?1",
                    params![&mutation.memo_id],
                )
                .map_err(|error| from_sqlite(&error))?;
            }
            Ok(result)
        }
        Kind::Update | Kind::HistoryRestore => {
            let projection = scanned_memo(mutation)?;
            check_current(tx, mutation, "update")?;
            validate_scanned_projection(projection)?;
            write_projection(tx, projection, published_revision(mutation)?)
        }
        Kind::Delete => {
            let memo = lifecycle_target(tx, mutation, "delete")?;
            trash_memo(tx, memo, mutation)?;
            Ok((mutation.expected_revision, memo.file_fingerprint.clone()))
        }
        Kind::Restore => {
            let memo = lifecycle_target(tx, mutation, "restore")?;
            require_trashed(tx, &memo.memo_id, "SAF restore")?;
            let result = write_projection(tx, memo, published_revision(mutation)?)?;
            tx.execute(
                "DELETE FROM memo_trash WHERE memo_id=?1",
                params![&memo.memo_id],
            )
            .map_err(|error| from_sqlite(&error))?;
            Ok(result)
        }
        Kind::PermanentDelete => {
            let memo = lifecycle_target(tx, mutation, "permanent delete")?;
            require_trashed(tx, &memo.memo_id, "permanent delete")?;
            purge_memo(tx, &memo.memo_id, &memo.source_path, &memo.file_fingerprint)?;
            Ok((mutation.expected_revision, memo.file_fingerprint.clone()))
        }
        Kind::PermanentDeleteMany => purge_batch(tx, mutation),
        Kind::Pin | Kind::Unpin => {
            let current = check_current(tx, mutation, "pin")?;
            let pinned = mutation.kind == Kind::Pin;
            if pinned {
                tx.execute(
                    "INSERT OR REPLACE INTO memo_pin(memo_id, pinned_at_ms) VALUES(?1, ?2)",
                    params![&mutation.memo_id, current_time_ms()?],
                )
            } else {
                tx.execute(
                    "DELETE FROM memo_pin WHERE memo_id=?1",
                    params![&mutation.memo_id],
                )
            }
            .map_err(|error| from_sqlite(&error))?;
            tx.execute(
                "UPDATE memo SET is_pinned=?1 WHERE memo_id=?2",
                params![pinned, &mutation.memo_id],
            )
            .map_err(|error| from_sqlite(&error))?;
            Ok((mutation.expected_revision, current.fingerprint))
        }
    }
}

// Only body writes create a durable history revision. Restoring from trash relocates
// the unchanged body and must agree with a projection rebuilt from that same history.
fn published_revision(mutation: &SafProjectionMutation) -> Result<u64, LomoError> {
    match mutation.kind {
        Kind::Create | Kind::Update | Kind::HistoryRestore => mutation
            .expected_revision
            .checked_add(1)
            .ok_or_else(|| validation("revision_overflow", "content revision overflow")),
        Kind::Delete
        | Kind::Restore
        | Kind::Pin
        | Kind::Unpin
        | Kind::PermanentDelete
        | Kind::PermanentDeleteMany => Ok(mutation.expected_revision),
    }
}

fn write_projection(
    tx: &Transaction<'_>,
    memo: &ScannedMemoProjection,
    revision: u64,
) -> Result<(u64, String), LomoError> {
    upsert_saf_projection(tx, memo, revision)?;
    update_document_fingerprint(tx, &memo.source_path, &memo.file_fingerprint)?;
    Ok((revision, memo.file_fingerprint.clone()))
}

fn verify_create(
    tx: &Transaction<'_>,
    mutation: &SafProjectionMutation,
    projection: &ScannedMemoProjection,
) -> Result<bool, LomoError> {
    let prior = tx
        .query_row(
            "SELECT source_path, pending_operation_id FROM memo WHERE memo_id=?1",
            params![&mutation.memo_id],
            |row| Ok((row.get::<_, String>(0)?, row.get::<_, Option<String>>(1)?)),
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?;
    if let Some((path, owner)) = &prior {
        if owner.as_deref() != Some(mutation.operation_id.as_str()) {
            return Err(validation(
                "saf_projection_create_conflict",
                "SAF projection create target already exists",
            ));
        }
        if *path != projection.source_path {
            return Err(validation(
                "saf_projection_source_path_mismatch",
                "committed create facts do not match the begun source path",
            ));
        }
    }
    if mutation.expected_revision != 0 {
        return Err(validation(
            "saf_projection_create_conflict",
            "SAF projection create requires expected revision zero",
        ));
    }
    Ok(prior.is_some())
}

fn scanned_memo(mutation: &SafProjectionMutation) -> Result<&ScannedMemoProjection, LomoError> {
    let projection = mutation.projection.as_ref().ok_or_else(|| {
        let detail = match mutation.kind {
            Kind::Delete => "delete SAF projection commit requires the verified result fingerprint",
            Kind::Restore => "restore SAF projection commit requires verified active memo facts",
            Kind::PermanentDelete => {
                "permanent delete requires the verified result source fingerprint"
            }
            Kind::Create
            | Kind::Update
            | Kind::HistoryRestore
            | Kind::PermanentDeleteMany
            | Kind::Pin
            | Kind::Unpin => "create/update SAF projection commit requires scanned facts",
        };
        validation("saf_projection_facts_missing", detail)
    })?;
    if projection.memo_id != mutation.memo_id {
        let detail = match mutation.kind {
            Kind::Restore => "restore projection memo id does not match mutation",
            Kind::PermanentDelete => "permanent delete projection memo id does not match mutation",
            Kind::Create
            | Kind::Update
            | Kind::HistoryRestore
            | Kind::Delete
            | Kind::PermanentDeleteMany
            | Kind::Pin
            | Kind::Unpin => "scanned projection memo id does not match mutation",
        };
        return Err(validation("saf_projection_memo_id_mismatch", detail));
    }
    Ok(projection)
}

struct CurrentMemo {
    revision: i64,
    fingerprint: String,
    source_path: String,
}

impl CurrentMemo {
    fn from_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<Self> {
        Ok(Self {
            revision: row.get(0)?,
            fingerprint: row.get(1)?,
            source_path: row.get(2)?,
        })
    }

    fn check_version(
        &self,
        revision: u64,
        fingerprint: Option<&str>,
        stale: &str,
    ) -> Result<(), LomoError> {
        let expected = i64::try_from(revision)
            .map_err(|_error| validation("revision_overflow", "revision overflow"))?;
        if self.revision != expected || fingerprint != Some(&self.fingerprint) {
            return Err(conflict("stale_snapshot", stale));
        }
        Ok(())
    }

    fn check_path(&self, source_path: &str, action: &str) -> Result<(), LomoError> {
        if self.source_path != source_path {
            return Err(validation(
                "saf_projection_source_path_mismatch",
                &format!("{action} source path does not match the current memo"),
            ));
        }
        Ok(())
    }
}

fn check_current(
    tx: &Transaction<'_>,
    mutation: &SafProjectionMutation,
    action: &str,
) -> Result<CurrentMemo, LomoError> {
    let current = tx
        .query_row(
            "SELECT content_revision, file_fingerprint, source_path FROM memo WHERE memo_id=?1",
            params![&mutation.memo_id],
            CurrentMemo::from_row,
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?
        .ok_or_else(|| {
            validation(
                "memo_not_found",
                &format!("SAF projection {action} target is absent"),
            )
        })?;
    current.check_version(
        mutation.expected_revision,
        mutation.expected_fingerprint.as_deref(),
        &format!("SAF projection {action} snapshot is stale"),
    )?;
    Ok(current)
}

fn lifecycle_target<'a>(
    tx: &Transaction<'_>,
    mutation: &'a SafProjectionMutation,
    action: &str,
) -> Result<&'a ScannedMemoProjection, LomoError> {
    let projection = scanned_memo(mutation)?;
    validate_scanned_projection(projection)?;
    let label = match action {
        "delete" => "delete projection",
        "restore" => "restore projection",
        other => other,
    };
    check_current(tx, mutation, action)?.check_path(&projection.source_path, label)?;
    Ok(projection)
}

fn require_trashed(tx: &Transaction<'_>, id: &str, action: &str) -> Result<(), LomoError> {
    let trashed: bool = tx
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM memo_trash WHERE memo_id=?1)",
            params![id],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))?;
    if !trashed {
        return Err(validation(
            "memo_not_trashed",
            &format!("{action} requires a memo currently projected in trash"),
        ));
    }
    Ok(())
}

fn trash_memo(
    tx: &Transaction<'_>,
    memo: &ScannedMemoProjection,
    mutation: &SafProjectionMutation,
) -> Result<(), LomoError> {
    // A prior purge also suppresses this trash record on a subsequent rebuild.
    let tombstoned: bool = tx
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM purged_memo WHERE memo_id=?1)",
            params![&memo.memo_id],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))?;
    if tombstoned {
        return delete_memo_row(tx, &memo.memo_id);
    }
    update_document_fingerprint(tx, &memo.source_path, &memo.file_fingerprint)?;
    let trashed_at_ms = mutation.trashed_at_ms.ok_or_else(|| {
        validation(
            "invalid_trash_timestamp",
            "SAF delete requires a durable trash timestamp",
        )
    })?;
    let record_digest = ScannedTrashProjection {
        memo: memo.clone(),
        trashed_at_ms,
    }
    .attestation_digest()?;
    tx.execute(
        "INSERT OR REPLACE INTO memo_trash(memo_id, trashed_at_ms, record_digest) VALUES(?1, ?2, ?3)",
        params![&memo.memo_id, trashed_at_ms, record_digest],
    ).map_err(|error| from_sqlite(&error))?;
    tx.execute(
        "UPDATE memo SET is_trashed=1 WHERE memo_id=?1",
        params![&memo.memo_id],
    )
    .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

// Cascading foreign keys own the live memo's tags, pin, trash and attachment rows.
// Revision contents and their references belong to durable history and survive a purge.
fn purge_memo(
    tx: &Transaction<'_>,
    id: &str,
    path: &str,
    fingerprint: &str,
) -> Result<(), LomoError> {
    update_document_fingerprint(tx, path, fingerprint)?;
    delete_memo_row(tx, id)?;
    tx.execute(
        "INSERT OR REPLACE INTO purged_memo(memo_id) VALUES(?1)",
        params![id],
    )
    .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn purge_batch(
    tx: &Transaction<'_>,
    mutation: &SafProjectionMutation,
) -> Result<(u64, String), LomoError> {
    let last = validate_permanent_delete_targets(mutation)?;
    // Validate the entire batch before changing a sibling's source fingerprint.
    for target in &mutation.batch_targets {
        let (row, reminders) = tx.query_row(
            "SELECT content_revision, file_fingerprint, source_path, reminders_json FROM memo WHERE memo_id=?1",
            params![&target.memo_id],
            |row| Ok((CurrentMemo::from_row(row)?, row.get::<_, String>(3)?)),
        ).optional().map_err(|error| from_sqlite(&error))?.ok_or_else(|| {
            validation("memo_not_found", "permanent delete batch target is absent")
        })?;
        row.check_version(
            target.expected_revision,
            Some(&target.expected_fingerprint),
            "permanent delete batch snapshot is stale",
        )?;
        row.check_path(&target.source_path, "permanent delete")?;
        require_trashed(tx, &target.memo_id, "permanent delete")?;
        let projected: Vec<lomo_workspace::ReminderReference> = serde_json::from_str(&reminders)
            .map_err(|error| {
                corruption(
                    "invalid_reminder_projection",
                    &format!("cannot decode reminder projection: {error}"),
                )
            })?;
        let saved: BTreeSet<_> = projected
            .iter()
            .map(|reference| &reference.opaque_id)
            .collect();
        if saved != target.reminder_ids.iter().collect() {
            return Err(conflict(
                "stale_snapshot",
                "permanent delete reminder facts disagree with the projection",
            ));
        }
    }
    for target in &mutation.batch_targets {
        purge_memo(
            tx,
            &target.memo_id,
            &target.source_path,
            &target.result_fingerprint,
        )?;
    }
    Ok((last.expected_revision, last.result_fingerprint.clone()))
}

fn validate_command(mutation: &SafProjectionMutation) -> Result<(), LomoError> {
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
    if mutation.kind != Kind::PermanentDeleteMany && !mutation.batch_targets.is_empty() {
        return Err(validation(
            "unexpected_batch_targets",
            "batch targets are only valid for a permanent-delete batch",
        ));
    }
    if mutation.kind == Kind::Delete {
        if mutation
            .trashed_at_ms
            .is_none_or(|timestamp| timestamp <= 0)
        {
            return Err(validation(
                "invalid_trash_timestamp",
                "SAF delete requires a positive durable trash timestamp",
            ));
        }
    } else if mutation.trashed_at_ms.is_some() {
        return Err(validation(
            "unexpected_trash_timestamp",
            "only SAF delete may publish a trash timestamp",
        ));
    }
    Ok(())
}

fn find_publication_receipt(
    connection: &Connection,
    mutation: &SafProjectionMutation,
    mutation_digest: &str,
) -> Result<Option<SafProjectionCommitResult>, LomoError> {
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
) -> Result<bool, LomoError> {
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
    if mutation.kind != Kind::PermanentDeleteMany {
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

fn publication_fingerprint(publication: &DocumentPublication) -> Result<&str, LomoError> {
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
    publication: &DocumentPublication,
) -> Result<(), LomoError> {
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
    publication: &DocumentPublication,
    evidence: RebuiltPublicationEvidence<'_>,
) -> Result<(u64, String), LomoError> {
    match evidence {
        RebuiltPublicationEvidence::Current => verify_current_publication(
            connection,
            publication,
            publication_fingerprint(publication)?,
        ),
        RebuiltPublicationEvidence::EditChain {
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
            if earlier.kind != Kind::Update
                || terminal.kind != Kind::Update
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
    publication: &DocumentPublication,
    desired_fingerprint: &str,
) -> Result<(u64, String), LomoError> {
    let mutation = &publication.mutation;
    let current = crate::query::get_projected_memo(connection, &mutation.memo_id)?;
    if mutation.kind == Kind::PermanentDelete && current.is_none() {
        return Ok((mutation.expected_revision, desired_fingerprint.to_owned()));
    }
    if mutation.kind == Kind::PermanentDeleteMany {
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
    let expected_revision = published_revision(mutation)?;
    let lifecycle_matches = match mutation.kind {
        Kind::Delete => current.summary.is_trashed,
        Kind::Pin => current.summary.is_pinned && !current.summary.is_trashed,
        Kind::Unpin => !current.summary.is_pinned && !current.summary.is_trashed,
        Kind::PermanentDelete | Kind::PermanentDeleteMany => false,
        Kind::Create | Kind::Update | Kind::HistoryRestore | Kind::Restore => {
            !current.summary.is_trashed
        }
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
    mutation: &SafProjectionMutation,
) -> Result<&SafPermanentDeleteTarget, LomoError> {
    if mutation.projection.is_some() {
        return Err(validation(
            "unexpected_projection_facts",
            "permanent delete batch carries per-target facts, not one projection",
        ));
    }
    let targets = &mutation.batch_targets;
    let last = targets.last().ok_or_else(|| {
        validation(
            "empty_permanent_delete_batch",
            "permanent delete batch must contain at least one target",
        )
    })?;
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
    Ok(last)
}
