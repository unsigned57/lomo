use super::{
    Ctx, assert_equivalent_to_fresh_scan, fresh_oracle, lift_purge_tombstone, open_session,
    projected_ids, summaries, write_doc,
};
use lomo_application::{
    CreateMemoRequest, DeleteMemoRequest, MemoFilters, MemoQuery, MemoSort,
    PermanentDeleteManyRequest, PermanentDeleteManyTarget, UpdateMemoRequest,
};
use lomo_core::{OperationId, PageSize, RelativeWorkspacePath};
use lomo_workspace::{
    MemoId, decode_trash_record, trash_record_relative_path, write_trash_record_atomic,
};
use std::collections::BTreeSet;
use std::fmt::Write as _;
use std::fs;
use std::path::Path;
use tempfile::tempdir;

fn append_block(path: &Path, time: &str, body: &str) {
    let mut text = fs::read_to_string(path).expect("read doc");
    write!(text, "- {time}\n{body}\n\n").expect("append text");
    fs::write(path, text).expect("append block");
}

/// The snapshot-diff poll watcher (the non-Linux backend) pairs a created path with a
/// deleted path sharing one file identity and emits `Renamed{path: destination}` only —
/// the source never reaches the event stream, and `host.rs` forwards exactly the event
/// path. The observed set `[destination]` must still converge: an unobserved source path
/// cannot stay certified.
#[test]
fn rename_reported_destination_only_must_not_certify_the_stale_source() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "alpha body"), ("10:01:00", "beta body")],
    );
    write_doc(scratch.path(), "2026_09_11.md", &[("10:00:00", "gamma")]);
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");
    let seeded = projected_ids(&ctx, false);
    assert_eq!(seeded.len(), 3, "fixture sanity");

    // A real rename preserves inode identity; this is the payload a poll watcher can
    // legitimately deliver: destination only.
    fs::rename(
        ctx.workspace.join("2026_09_10.md"),
        ctx.workspace.join("2026_09_14.md"),
    )
    .expect("rename");
    ctx.session
        .reconcile_observed_paths(&[RelativeWorkspacePath::parse("2026_09_14.md").expect("path")])
        .expect("scoped reconcile");

    assert_equivalent_to_fresh_scan(&ctx);
}

/// Rename plus a same-event content edit: the destination blocks resolve to fresh memo
/// identities while the source blocks' rows must still be retired. A live session that
/// keeps the source projection shows the memos as ghosts under a path that no longer
/// exists.
#[test]
fn rename_and_rewrite_reported_destination_only_must_not_ghost_source_memos() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "alpha body"), ("10:01:00", "beta body")],
    );
    write_doc(scratch.path(), "2026_09_11.md", &[("10:00:00", "gamma")]);
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");
    // The renamed document's projected ids — the identities that must vanish once the
    // edited destination mints fresh ones. An unrelated document's memo keeps its
    // durable identity; it belongs to both sides of the equivalence, not to this set.
    let source_ids: BTreeSet<String> = summaries(&ctx.session, false)
        .iter()
        .filter(|summary| summary.source_path == "2026_09_10.md")
        .map(|summary| summary.memo_id.clone())
        .collect();
    assert_eq!(source_ids.len(), 2, "fixture sanity");

    fs::rename(
        ctx.workspace.join("2026_09_10.md"),
        ctx.workspace.join("2026_09_14.md"),
    )
    .expect("rename");
    write_doc(
        scratch.path(),
        "2026_09_14.md",
        &[
            ("10:00:00", "alpha body EDITED"),
            ("10:01:00", "beta body EDITED"),
        ],
    );
    ctx.session
        .reconcile_observed_paths(&[RelativeWorkspacePath::parse("2026_09_14.md").expect("path")])
        .expect("scoped reconcile");

    let live = projected_ids(&ctx, false);
    let oracle = fresh_oracle(&ctx.workspace, &ctx.state_dir);
    let oracle_ids = projected_ids(&oracle, false);
    assert_eq!(
        live,
        oracle_ids,
        "destination-only evidence must retire the source document's memos; \
         live keeps {} extra rows under a path that no longer exists",
        live.difference(&oracle_ids).count()
    );
    assert!(
        live.is_disjoint(&source_ids),
        "edited blocks mint fresh identities — the original memo ids must be gone"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

/// Control: when the observed set covers BOTH endpoints — the payload the inotify backend
/// produces (`MOVED_FROM` + `MOVED_TO` each map to `Renamed`) — the same scoped pass must
/// converge, isolating the failure to missing source evidence rather than the scoped
/// retire machinery.
#[test]
fn rename_reported_with_source_and_destination_converges() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "alpha body"), ("10:01:00", "beta body")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");

    fs::rename(
        ctx.workspace.join("2026_09_10.md"),
        ctx.workspace.join("2026_09_14.md"),
    )
    .expect("rename");
    write_doc(
        scratch.path(),
        "2026_09_14.md",
        &[
            ("10:00:00", "alpha body EDITED"),
            ("10:01:00", "beta body EDITED"),
        ],
    );
    ctx.session
        .reconcile_observed_paths(&[
            RelativeWorkspacePath::parse("2026_09_10.md").expect("source path"),
            RelativeWorkspacePath::parse("2026_09_14.md").expect("dest path"),
        ])
        .expect("scoped reconcile");

    assert_equivalent_to_fresh_scan(&ctx);
}

/// The residue from destination-only evidence is healed by the next unscoped pass — the
/// committed snapshot diff then re-verifies the source path and retires its rows. This
/// bounds the defect: it persists exactly as long as only watcher-scoped reconciles run.
#[test]
fn unscoped_reconcile_heals_destination_only_rename_residue() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "alpha body"), ("10:01:00", "beta body")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");

    fs::rename(
        ctx.workspace.join("2026_09_10.md"),
        ctx.workspace.join("2026_09_14.md"),
    )
    .expect("rename");
    write_doc(
        scratch.path(),
        "2026_09_14.md",
        &[
            ("10:00:00", "alpha body EDITED"),
            ("10:01:00", "beta body EDITED"),
        ],
    );
    ctx.session
        .reconcile_observed_paths(&[RelativeWorkspacePath::parse("2026_09_14.md").expect("path")])
        .expect("scoped reconcile");
    ctx.session
        .rebuild_projection()
        .expect("unscoped reconcile");

    assert_equivalent_to_fresh_scan(&ctx);
}

/// While the source document still exists, a trashed sibling's `file_fingerprint` must
/// track the live document fingerprint — both the incremental blanket update and the cold
/// merge's `source_document_fingerprint` anchor it there.
#[test]
fn trashed_sibling_tracks_canonical_fingerprint_while_document_lives() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let active = ctx
        .session
        .create_memo(CreateMemoRequest {
            operation_id: OperationId::parse("anchor-a").expect("op"),
            relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("p")),
            time_token: Some("12:00:00".to_owned()),
            content: "active sibling".to_owned(),
            expected_document_fingerprint: None,
            pinned: false,
            pending_promotes: Vec::new(),
            chronology_epoch_ms: None,
            date_format: None,
            timestamp_format: None,
        })
        .expect("create active");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    let victim = ctx
        .session
        .create_memo(CreateMemoRequest {
            operation_id: OperationId::parse("anchor-b").expect("op"),
            relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("p")),
            time_token: Some("12:01:00".to_owned()),
            content: "victim sibling".to_owned(),
            expected_document_fingerprint: None,
            pinned: false,
            pending_promotes: Vec::new(),
            chronology_epoch_ms: None,
            date_format: None,
            timestamp_format: None,
        })
        .expect("create victim");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    ctx.session
        .delete_memo(DeleteMemoRequest {
            operation_id: OperationId::parse("anchor-del").expect("op"),
            version: lomo_application::MemoVersion::try_from(&victim.commit_result)
                .expect("version"),
            trashed_at_ms: Some(1_757_500_000_000),
        })
        .expect("trash victim");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");

    append_block(
        &ctx.workspace.join("2026_09_10.md"),
        "12:02:00",
        "appended third",
    );
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    ctx.session.rebuild_projection().expect("reconcile");
    assert!(
        projected_ids(&ctx, false).contains(active.memo_id.as_str()),
        "the active sibling must stay projected"
    );

    assert_equivalent_to_fresh_scan(&ctx);
}

/// Once the source document is gone, no row can anchor the trashed memo's fingerprint:
/// a cold scan falls back to the fingerprint stored in the trash record. The incremental
/// path must reproduce that — a row that tracked every intermediate document edit must
/// not keep a fingerprint the durable record never saw.
#[test]
fn trashed_memo_fingerprint_must_fall_back_to_the_record_once_source_is_gone() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    ctx.session
        .create_memo(CreateMemoRequest {
            operation_id: OperationId::parse("anchor2-a").expect("op"),
            relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("p")),
            time_token: Some("12:00:00".to_owned()),
            content: "active sibling".to_owned(),
            expected_document_fingerprint: None,
            pinned: false,
            pending_promotes: Vec::new(),
            chronology_epoch_ms: None,
            date_format: None,
            timestamp_format: None,
        })
        .expect("create active");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    let victim = ctx
        .session
        .create_memo(CreateMemoRequest {
            operation_id: OperationId::parse("anchor2-b").expect("op"),
            relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("p")),
            time_token: Some("12:01:00".to_owned()),
            content: "victim sibling".to_owned(),
            expected_document_fingerprint: None,
            pinned: false,
            pending_promotes: Vec::new(),
            chronology_epoch_ms: None,
            date_format: None,
            timestamp_format: None,
        })
        .expect("create victim");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    ctx.session
        .delete_memo(DeleteMemoRequest {
            operation_id: OperationId::parse("anchor2-del").expect("op"),
            version: lomo_application::MemoVersion::try_from(&victim.commit_result)
                .expect("version"),
            trashed_at_ms: Some(1_757_500_000_000),
        })
        .expect("trash victim");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");

    // Move the live fingerprint forward while the victim sits trashed, then remove the
    // document entirely: the live row keeps the last canonical fingerprint while the
    // durable record can only attest the trash-time one.
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    append_block(
        &ctx.workspace.join("2026_09_10.md"),
        "12:02:00",
        "appended third",
    );
    ctx.session.rebuild_projection().expect("reconcile edit");
    fs::remove_file(ctx.workspace.join("2026_09_10.md")).expect("remove doc");
    ctx.session.rebuild_projection().expect("reconcile delete");

    assert_equivalent_to_fresh_scan(&ctx);
}

/// Creates one memo, trashes it, and returns the permanent-delete target plus the durable
/// trash record bytes captured before the purge removes them.
fn purge_target(
    ctx: &Ctx,
    op_seed: &str,
    file: &str,
    content: &str,
) -> (MemoId, PermanentDeleteManyTarget, Vec<u8>) {
    let created = ctx
        .session
        .create_memo(CreateMemoRequest {
            operation_id: OperationId::parse(&format!("{op_seed}-create")).expect("op"),
            relative_path: Some(RelativeWorkspacePath::parse(file).expect("path")),
            time_token: Some("12:00:00".to_owned()),
            content: content.to_owned(),
            expected_document_fingerprint: None,
            pinned: false,
            pending_promotes: Vec::new(),
            chronology_epoch_ms: None,
            date_format: None,
            timestamp_format: None,
        })
        .expect("create");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    let deleted = ctx
        .session
        .delete_memo(DeleteMemoRequest {
            operation_id: OperationId::parse(&format!("{op_seed}-delete")).expect("op"),
            version: lomo_application::MemoVersion::try_from(&created.commit_result)
                .expect("version"),
            trashed_at_ms: Some(1_757_500_000_000),
        })
        .expect("delete");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    let record_rel =
        trash_record_relative_path(created.memo_id.as_str(), file).expect("trash record path");
    let record_abs = ctx.workspace.join(record_rel.as_str());
    let record_bytes = fs::read(&record_abs).expect("read durable trash record");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    (
        created.memo_id.clone(),
        PermanentDeleteManyTarget {
            memo_id: created.memo_id,
            source_path: file.to_owned(),
            expected_revision: deleted.commit_result.content_revision,
            expected_fingerprint: deleted.commit_result.file_fingerprint,
        },
        record_bytes,
    )
}

fn purged_ids(cache_dir: &Path) -> BTreeSet<String> {
    let db = cache_dir.join(".lomo-sqlite").join("store.db");
    let conn = rusqlite::Connection::open(&db).expect("store db");
    let mut stmt = conn
        .prepare("SELECT memo_id FROM purged_memo ORDER BY memo_id")
        .expect("prepare");
    stmt.query_map([], |row| row.get::<_, String>(0))
        .expect("query")
        .collect::<Result<BTreeSet<_>, _>>()
        .expect("collect")
}

#[test]
fn permanent_delete_must_project_the_tombstone_immediately() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let (memo_id, target, _record) =
        purge_target(&ctx, "pur0", "2026_09_10.md", "memo purged in place");
    ctx.session
        .permanently_delete_many(&PermanentDeleteManyRequest {
            operation_id: OperationId::parse("pur0-purge").expect("op"),
            targets: vec![target],
        })
        .expect("purge");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    assert!(
        lomo_store::ControlStore::open(&ctx.state_dir)
            .expect("control")
            .is_purged(memo_id.as_str())
            .expect("is_purged"),
        "permanent delete writes a durable tombstone in control.db"
    );

    let oracle = fresh_oracle(&ctx.workspace, &ctx.state_dir);
    assert_eq!(
        purged_ids(&ctx.cache_dir),
        purged_ids(&oracle.cache_dir),
        "the committed projection must carry the tombstone a cold scan finds"
    );
}

/// Consequence of the unprojected tombstone: a watcher-scoped reconcile that only
/// observes a re-delivered trash record consults the committed `purged_memo` set —
/// which the commit left empty — and resurrects a permanently deleted memo.
#[test]
fn observed_scope_reconcile_must_not_resurrect_a_purged_memo() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let (memo_id, target, record_bytes) =
        purge_target(&ctx, "pur1", "2026_09_10.md", "memo that must stay purged");
    // Commit a non-empty listing snapshot first — otherwise the scoped pass correctly
    // fails closed ("no baseline, no provable deletions") and the resurrection hole
    // in the committed purged_memo set is never exercised.
    ctx.session
        .rebuild_projection()
        .expect("seed committed snapshot");
    ctx.session
        .permanently_delete_many(&PermanentDeleteManyRequest {
            operation_id: OperationId::parse("pur1-purge").expect("op"),
            targets: vec![target.clone()],
        })
        .expect("purge");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    assert!(
        lomo_store::ControlStore::open(&ctx.state_dir)
            .expect("control")
            .is_purged(memo_id.as_str())
            .expect("is_purged"),
        "the suppression fact still exists durably in control.db"
    );

    // Peer sync replays the pre-purge trash record; the watcher reports exactly that
    // path — the tombstone in a sibling directory is outside the observed scope.
    let record_rel =
        trash_record_relative_path(memo_id.as_str(), &target.source_path).expect("trash path");
    let record_abs = ctx.workspace.join(record_rel.as_str());
    let record = decode_trash_record(&record_bytes).expect("decode");
    write_trash_record_atomic(&record_abs, &record).expect("restore record");
    ctx.session
        .reconcile_observed_paths(&[
            RelativeWorkspacePath::parse(record_rel.as_str()).expect("relative path")
        ])
        .expect("scoped reconcile");

    let oracle = fresh_oracle(&ctx.workspace, &ctx.state_dir);
    assert_eq!(
        projected_ids(&ctx, true),
        projected_ids(&oracle, true),
        "a purged memo must stay deleted under observed-scope reconcile"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

/// When the scoped pass cannot prove coverage (an unclassifiable `.lomo` path forces the
/// fallback), the inventory gate certifies the live projection by comparing memo pairs,
/// attachments, pins and history — a `.lomo/purged/` tombstone that disappeared between
/// commits must not leave its `purged_memo` row standing.
#[test]
fn lifted_purge_tombstone_must_not_survive_the_inventory_gate() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let (memo_id, target, _record) =
        purge_target(&ctx, "pur", "2026_09_10.md", "memo that must stay purged");
    ctx.session
        .permanently_delete_many(&PermanentDeleteManyRequest {
            operation_id: OperationId::parse("pur-purge").expect("op"),
            targets: vec![target],
        })
        .expect("purge");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    assert!(
        lomo_store::ControlStore::open(&ctx.state_dir)
            .expect("control")
            .is_purged(memo_id.as_str())
            .expect("is_purged"),
        "permanent delete writes a tombstone"
    );

    // A reconcile projects the tombstone the commit left unprojected.
    ctx.session
        .rebuild_projection()
        .expect("reconcile tombstone");
    assert!(
        purged_ids(&ctx.cache_dir).contains(memo_id.as_str()),
        "the reconcile must carry the durable tombstone into purged_memo"
    );

    // Peer sync lifts the tombstone while an unclassifiable .lomo change defeats the
    // scoped pass; the inventory gate must still detect the divergence.
    lift_purge_tombstone(&ctx.state_dir, memo_id.as_str());
    let blob = ctx.workspace.join(".lomo/unknown-layout/blob.bin");
    fs::create_dir_all(blob.parent().expect("parent")).expect("blob dir");
    fs::write(&blob, b"opaque").expect("blob");
    ctx.session.rebuild_projection().expect("gated reconcile");

    let oracle = fresh_oracle(&ctx.workspace, &ctx.state_dir);
    assert_eq!(
        purged_ids(&ctx.cache_dir),
        purged_ids(&oracle.cache_dir),
        "a removed .lomo/purged tombstone must drop the committed purged_memo row"
    );
}

/// Consequence of the stale tombstone row: once the inventory gate has certified a
/// `purged_memo` row whose file is gone, a watcher-scoped reconcile suppresses a
/// legitimately re-delivered trash record — the memo stays invisible even though a cold
/// scan resurrects it.
#[test]
fn stale_tombstone_row_must_not_suppress_a_restored_trash_record() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let (memo_id, target, record_bytes) = purge_target(
        &ctx,
        "pur2",
        "2026_09_10.md",
        "memo suppressed by a stale row",
    );
    ctx.session
        .permanently_delete_many(&PermanentDeleteManyRequest {
            operation_id: OperationId::parse("pur2-purge").expect("op"),
            targets: vec![target.clone()],
        })
        .expect("purge");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    ctx.session
        .rebuild_projection()
        .expect("reconcile tombstone");
    lift_purge_tombstone(&ctx.state_dir, memo_id.as_str());
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    let blob = ctx.workspace.join(".lomo/unknown-layout/blob.bin");
    fs::create_dir_all(blob.parent().expect("parent")).expect("blob dir");
    fs::write(&blob, b"opaque").expect("blob");
    ctx.session.rebuild_projection().expect("gated reconcile");

    let record_rel =
        trash_record_relative_path(memo_id.as_str(), &target.source_path).expect("trash path");
    let record_abs = ctx.workspace.join(record_rel.as_str());
    let record = decode_trash_record(&record_bytes).expect("decode");
    write_trash_record_atomic(&record_abs, &record).expect("restore record");
    ctx.session
        .reconcile_observed_paths(&[
            RelativeWorkspacePath::parse(record_rel.as_str()).expect("relative path")
        ])
        .expect("scoped reconcile");

    let oracle = fresh_oracle(&ctx.workspace, &ctx.state_dir);
    assert_eq!(
        projected_ids(&ctx, true),
        projected_ids(&oracle, true),
        "a lifted tombstone must let the restored trash record resurrect the memo"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

/// Consequence of the stale tombstone: a trash record the purge once suppressed must
/// resurrect when the tombstone is lifted — the scoped reconcile reads the committed
/// `purged_memo` set as its suppression authority.
#[test]
fn restored_trash_record_must_resurrect_once_the_tombstone_is_lifted() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let (memo_id, target, record_bytes) = purge_target(
        &ctx,
        "res",
        "2026_09_10.md",
        "memo resurrected by record restore",
    );
    ctx.session
        .permanently_delete_many(&PermanentDeleteManyRequest {
            operation_id: OperationId::parse("res-purge").expect("op"),
            targets: vec![target.clone()],
        })
        .expect("purge");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    lift_purge_tombstone(&ctx.state_dir, memo_id.as_str());
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    let blob = ctx.workspace.join(".lomo/unknown-layout/blob.bin");
    fs::create_dir_all(blob.parent().expect("parent")).expect("blob dir");
    fs::write(&blob, b"opaque").expect("blob");
    ctx.session.rebuild_projection().expect("gated reconcile");

    // The lifted tombstone lets a re-delivered trash record claim the memo again.
    let record_rel =
        trash_record_relative_path(memo_id.as_str(), &target.source_path).expect("trash path");
    let record_abs = ctx.workspace.join(record_rel.as_str());
    let record = decode_trash_record(&record_bytes).expect("decode");
    write_trash_record_atomic(&record_abs, &record).expect("restore record");
    ctx.session.rebuild_projection().expect("reconcile restore");

    let oracle = fresh_oracle(&ctx.workspace, &ctx.state_dir);
    assert_eq!(
        projected_ids(&ctx, true),
        projected_ids(&oracle, true),
        "trash lane must match a cold materialize once the tombstone is gone"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

fn feed_query() -> MemoQuery {
    MemoQuery {
        search_text: None,
        filters: MemoFilters::default(),
        sort: MemoSort::default(),
    }
}

/// Rewriting a document with identical bytes moves only the listing token (inode/mtime),
/// not the content. The scoped pass must prove content-identical, leave the publication
/// clock alone and keep already-issued page cursors valid.
#[test]
fn content_identical_rewrite_keeps_clock_and_cursors() {
    let scratch = tempdir().expect("workspace");
    for doc in 0..4 {
        write_doc(
            scratch.path(),
            &format!("2026_09_1{doc}.md"),
            &[("10:00:00", &format!("memo {doc}"))],
        );
    }
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");

    let query = feed_query();
    let first = ctx
        .session
        .query_memos_page(&query, None, None, PageSize::new(2).expect("ps"))
        .expect("page one");
    let cursor = first.next_cursor.expect("four memos page at size two");

    let path = ctx.workspace.join("2026_09_12.md");
    let bytes = fs::read(&path).expect("read doc");
    fs::remove_file(&path).expect("remove doc");
    fs::write(&path, &bytes).expect("rewrite identical bytes");

    ctx.counting.reset();
    let result = ctx.session.rebuild_projection().expect("reconcile");
    assert!(
        !result.rewritten,
        "identical content must not advance the publication clock"
    );
    assert!(
        ctx.counting.reads() >= 1,
        "the token drift must still reach the scoped diff"
    );
    let second = ctx
        .session
        .query_memos_page(&query, None, Some(&cursor), PageSize::new(2).expect("ps"))
        .expect("a cursor from before an identical reconcile must stay valid");
    assert_eq!(second.items.len(), 2, "remaining page");
    assert_equivalent_to_fresh_scan(&ctx);
}

/// A real content change must move the publication clock exactly once and stale every
/// cursor minted before it.
#[test]
fn content_change_advances_clock_and_stales_cursors() {
    let scratch = tempdir().expect("workspace");
    for doc in 0..4 {
        write_doc(
            scratch.path(),
            &format!("2026_09_1{doc}.md"),
            &[("10:00:00", &format!("memo {doc}"))],
        );
    }
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");

    let query = feed_query();
    let first = ctx
        .session
        .query_memos_page(&query, None, None, PageSize::new(2).expect("ps"))
        .expect("page one");
    let cursor = first.next_cursor.expect("four memos page at size two");

    append_block(
        &ctx.workspace.join("2026_09_13.md"),
        "10:05:00",
        "new memo arriving",
    );
    let result = ctx.session.rebuild_projection().expect("reconcile");
    assert!(
        result.rewritten,
        "a content-moving apply must advance the publication clock"
    );
    let error = ctx
        .session
        .query_memos_page(&query, None, Some(&cursor), PageSize::new(2).expect("ps"))
        .expect_err("a pre-change cursor must be rejected");
    assert_eq!(error.code(), "stale_cursor");
    assert_equivalent_to_fresh_scan(&ctx);
}

/// The full-materialize path replaces the projection wholesale; its clock must move even
/// though the live store object is swapped, and every prior cursor goes stale.
#[test]
fn unprovable_scope_materialize_stales_cursors() {
    let scratch = tempdir().expect("workspace");
    for doc in 0..4 {
        write_doc(
            scratch.path(),
            &format!("2026_09_1{doc}.md"),
            &[("10:00:00", &format!("memo {doc}"))],
        );
    }
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");

    let query = feed_query();
    let first = ctx
        .session
        .query_memos_page(&query, None, None, PageSize::new(2).expect("ps"))
        .expect("page one");
    let cursor = first.next_cursor.expect("four memos page at size two");

    // An unclassifiable .lomo change defeats the scoped pass; the appended memo makes the
    // inventory gate diverge, forcing the materialize-and-replace path.
    let blob = ctx.workspace.join(".lomo/unknown-layout/blob.bin");
    fs::create_dir_all(blob.parent().expect("parent")).expect("blob dir");
    fs::write(&blob, b"opaque").expect("blob");
    append_block(
        &ctx.workspace.join("2026_09_13.md"),
        "10:05:00",
        "new memo arriving",
    );
    let result = ctx.session.rebuild_projection().expect("reconcile");
    assert!(result.rewritten, "a materialize always moves the clock");
    let error = ctx
        .session
        .query_memos_page(&query, None, Some(&cursor), PageSize::new(2).expect("ps"))
        .expect_err("a pre-materialize cursor must be rejected");
    assert_eq!(error.code(), "stale_cursor");
    assert_equivalent_to_fresh_scan(&ctx);
}

/// A reconcile that writes identity/history records for new memo identities must refresh
/// those files' listing rows before committing; otherwise the very next reconcile
/// rediscovers its own writes as unverified `.lomo` changes and pays for a re-scan.
#[test]
fn reconcile_generated_writes_must_refresh_their_listing_evidence() {
    let scratch = tempdir().expect("workspace");
    write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "memo a")]);
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");

    append_block(&ctx.workspace.join("2026_09_10.md"), "10:01:00", "memo b");
    ctx.session.rebuild_projection().expect("reconcile append");

    ctx.counting.reset();
    ctx.session
        .rebuild_projection()
        .expect("follow-up reconcile");
    assert!(
        ctx.counting.reads() <= 2,
        "records written by the previous reconcile must already be certified: {} reads",
        ctx.counting.reads()
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

/// Attachment references materialized from durable history (`history_attachment_ref`) and
/// live bodies (`attachment_ref`) must be identical whether produced by the commit-time
/// publication path plus incremental reconciles, or by a cold scan.
#[test]
fn history_and_live_attachment_rows_match_fresh_materialize() {
    let scratch = tempdir().expect("workspace");
    fs::create_dir_all(scratch.path().join("media")).expect("media dir");
    fs::write(scratch.path().join("media/x.png"), b"png").expect("media file");
    let ctx = open_session(scratch.path());
    let created = ctx
        .session
        .create_memo(CreateMemoRequest {
            operation_id: OperationId::parse("att-create").expect("op"),
            relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("p")),
            time_token: Some("12:00:00".to_owned()),
            content: "see ![[media/x.png]]".to_owned(),
            expected_document_fingerprint: None,
            pinned: false,
            pending_promotes: Vec::new(),
            chronology_epoch_ms: None,
            date_format: None,
            timestamp_format: None,
        })
        .expect("create");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    ctx.session
        .update_memo(UpdateMemoRequest {
            operation_id: OperationId::parse("att-update").expect("op"),
            version: lomo_application::MemoVersion::try_from(&created.commit_result)
                .expect("version"),
            content: "detached".to_owned(),
            pending_promotes: Vec::new(),
        })
        .expect("update writes history retaining the reference");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");

    // External change to an unrelated document: the scoped pass must leave the materialized
    // attachment state byte-identical to a cold scan of the same durable facts.
    write_doc(
        scratch.path(),
        "2026_09_11.md",
        &[("10:00:00", "unrelated")],
    );
    ctx.session.rebuild_projection().expect("reconcile");

    assert_equivalent_to_fresh_scan(&ctx);
}
