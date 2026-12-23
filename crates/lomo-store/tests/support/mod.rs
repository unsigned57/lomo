//! Shared Direct-workspace seed helpers for store contracts.
//!
//! Document create, update, pin, trash, and restore belong to
//! [`lomo_application::WorkspaceSession`]. Store tests seed `memos/<id>.md` plus rebuildable
//! `.lomo` state, or publish pin/trash through the projection commit used by the session.

#![expect(
    clippy::expect_used,
    reason = "contract helpers fail closed with panics on missing seed facts"
)]
#![allow(
    dead_code,
    reason = "each integration test binary compiles this module independently and uses a subset"
)]

use std::fs;
use std::path::Path;

use lomo_store::{
    DocumentPublication, RebuildResult, SafProjectionMutation, SafProjectionMutationKind,
    SafProjectionRebuild, ScannedHistoryProjection, ScannedMemoProjection, Store,
    fingerprint_content, project_reminder_references, run_rebuild,
};
use lomo_workspace::{
    MemoIdentity, TrashRecordCreate, TrashRecordV1, encode_trash_record, trash_record_relative_path,
};

/// Seed a short provider listing through the same paged API as a workspace scan.
///
/// # Errors
/// Returns any scan or publication error.
pub fn scan_page(
    root: &Path,
    rows: &[ScannedMemoProjection],
) -> Result<RebuildResult, lomo_core::LomoError> {
    let mut scan = SafProjectionRebuild::begin(root)?;
    scan.append_page(rows)?;
    scan.finish()
}

pub const fn state_change(mutation: SafProjectionMutation) -> DocumentPublication {
    DocumentPublication {
        mutation,
        history: None,
    }
}

/// The fixture supplies a real history object, including its own stable ID and timestamp.
pub fn content_change(
    operation: &str,
    kind: SafProjectionMutationKind,
    revision: u64,
    before: Option<String>,
    memo: ScannedMemoProjection,
) -> DocumentPublication {
    DocumentPublication {
        history: Some(ScannedHistoryProjection {
            memo_id: memo.memo_id.clone(),
            record_id: operation.to_owned(),
            revision,
            created_at_ms: memo.chronology_epoch_ms,
            content: memo.body.clone(),
            file_fingerprint: memo.file_fingerprint.clone(),
        }),
        mutation: SafProjectionMutation {
            operation_id: operation.to_owned(),
            kind,
            expected_revision: revision.checked_sub(1).expect("revision starts at one"),
            expected_fingerprint: before,
            memo_id: memo.memo_id.clone(),
            projection: Some(memo),
            trashed_at_ms: None,
            batch_targets: Vec::new(),
        },
    }
}

pub fn seed_memo(root: &Path, memo: &str, content: &str, tags: &[&str]) {
    let dir = root.join("memos");
    fs::create_dir_all(&dir).expect("memos dir");
    let mut body = content.to_owned();
    for tag in tags {
        let marker = format!("#{tag}");
        if !body.contains(&marker) {
            body.push(' ');
            body.push_str(&marker);
        }
    }
    fs::write(dir.join(format!("{memo}.md")), body).expect("write memo");
}

/// Seeds the canonical durable trash marker. `run_rebuild` rehydrates the trashed projection from
/// this record alone; pin state belongs to the session-owned V2 state graph, not this indexer.
pub fn seed_trash_record(root: &Path, memo_id: &str, body: &str, tags: &[&str]) {
    let time_part = MemoIdentity::parse(memo_id).map_or_else(
        |_| memo_id.to_owned(),
        |identity| identity.time_part().to_owned(),
    );
    let record = TrashRecordV1::try_new(TrashRecordCreate {
        memo_id: memo_id.to_owned(),
        source_path: format!("memos/{memo_id}.md"),
        time_part,
        source_fingerprint: fingerprint_content(body),
        chronology_epoch_ms: 1_700_000_000_000,
        trashed_at_ms: 1_700_000_000_001,
        body: body.to_owned(),
        tags: tags.iter().map(|tag| (*tag).to_owned()).collect(),
        attachments: Vec::new(),
        reminders: project_reminder_references(body, memo_id).expect("reminders"),
        has_todo: false,
        has_url: false,
    })
    .expect("trash record");
    let relative = trash_record_relative_path(memo_id, &record.source_path).expect("record path");
    let marker = root.join(relative.as_str());
    fs::create_dir_all(marker.parent().expect("trash parent")).expect("trash dir");
    fs::write(&marker, encode_trash_record(&record).expect("encode")).expect("write marker");
}

pub fn indexed_store(root: &Path) -> Store {
    lomo_workspace::load_or_mint_workspace_generation(root).expect("workspace generation");
    run_rebuild(root, 8).expect("index seed markdown");
    Store::open(root).expect("open indexed store")
}

pub fn publish_pin(store: &mut Store, memo_id: &str, operation_id: &str) {
    let snap = store
        .get_memo_projection(memo_id)
        .expect("projection")
        .expect("memo");
    store
        .publish_document(&state_change(SafProjectionMutation {
            operation_id: operation_id.to_owned(),
            kind: SafProjectionMutationKind::Pin,
            memo_id: memo_id.to_owned(),
            expected_revision: snap.content_revision,
            expected_fingerprint: Some(snap.file_fingerprint),
            projection: None,
            trashed_at_ms: None,
            batch_targets: Vec::new(),
        }))
        .expect("pin publication");
}

pub fn publish_trash(store: &mut Store, memo_id: &str, operation_id: &str) {
    let snap = store.get_memo(memo_id).expect("get").expect("memo");
    let projection = ScannedMemoProjection {
        memo_id: snap.summary.memo_id.clone(),
        source_path: snap.summary.source_path.clone(),
        time_part: snap.summary.time_part.clone(),
        file_fingerprint: snap.summary.file_fingerprint.clone(),
        chronology_epoch_ms: snap.summary.created_at_ms,
        body: snap.body.clone(),
        tags: snap.summary.tags.clone(),
        attachment_paths: snap.summary.image_urls.clone(),
        has_todo: snap.summary.has_todo,
        has_url: snap.summary.has_url,
        reminders: snap.summary.reminders.clone(),
    };
    store
        .publish_document(&state_change(SafProjectionMutation {
            operation_id: operation_id.to_owned(),
            kind: SafProjectionMutationKind::Delete,
            memo_id: memo_id.to_owned(),
            expected_revision: snap.summary.content_revision,
            expected_fingerprint: Some(snap.summary.file_fingerprint),
            projection: Some(projection),
            trashed_at_ms: Some(1_700_000_000_001),
            batch_targets: Vec::new(),
        }))
        .expect("trash publication");
}

/// Restores the external-content FTS shape used by pre-v21 projection fixtures.
pub fn use_external_content_fts(connection: &rusqlite::Connection) {
    connection
        .execute_batch(
            "DROP TRIGGER IF EXISTS memo_search_changelog_insert;
             DROP TRIGGER IF EXISTS memo_search_changelog_delete;
             DROP TRIGGER IF EXISTS memo_search_changelog_update;
             DROP TRIGGER IF EXISTS memo_tag_search_changelog_insert;
             DROP TRIGGER IF EXISTS memo_tag_search_changelog_delete;
             DROP TABLE IF EXISTS search_changelog;
             DROP TRIGGER IF EXISTS memo_fts_delete;
             DROP TABLE IF EXISTS memo_fts;
             ALTER TABLE memo ADD COLUMN search_content TEXT NOT NULL DEFAULT '';
             CREATE VIRTUAL TABLE memo_fts USING fts5(
                search_content, content='memo', content_rowid='rowid', tokenize='unicode61'
             );",
        )
        .expect("legacy external-content FTS schema");
}
