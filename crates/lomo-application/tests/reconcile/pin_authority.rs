use super::{
    Ctx, assert_equivalent_to_fresh_scan, copy_store_db, memo_by_body, open_session, open_with,
    summaries, write_doc,
};
use lomo_application::{
    DeleteMemoRequest, PermanentDeleteManyRequest, PermanentDeleteManyTarget, PinMemoRequest,
    PinPolicy,
};
use lomo_core::OperationId;
use lomo_workspace::MemoId;
use std::collections::BTreeSet;
use std::fs;
use std::path::Path;
use tempfile::tempdir;

fn pin_rows(cache_dir: &Path) -> Vec<(String, i64)> {
    let conn =
        rusqlite::Connection::open(cache_dir.join(".lomo-sqlite/store.db")).expect("open store db");
    let mut stmt = conn
        .prepare("SELECT memo_id, pinned_at_ms FROM memo_pin ORDER BY memo_id")
        .expect("prepare memo_pin query");
    stmt.query_map([], |row| Ok((row.get(0)?, row.get(1)?)))
        .expect("query memo_pin")
        .collect::<Result<Vec<_>, _>>()
        .expect("collect memo_pin")
}

fn is_pinned(ctx: &Ctx, memo_id: &str) -> bool {
    summaries(&ctx.session, false)
        .iter()
        .any(|summary| summary.memo_id == memo_id && summary.is_pinned)
}

fn pin_active(ctx: &Ctx, memo_id: &str, op: &str) {
    ctx.session
        .pin_memo(
            PinMemoRequest::new(
                OperationId::parse(op).expect("op"),
                MemoId::parse(memo_id).expect("id"),
                PinPolicy::Pinned { at_ms: None },
            )
            .expect("pin req"),
        )
        .expect("pin");
    ctx.session.settle_workspace().expect("settle pin");
}

fn force_full_scan(workspace: &Path) {
    let dir = workspace.join(".lomo/unknown-layout");
    fs::create_dir_all(&dir).expect("unknown layout dir");
    fs::write(dir.join("force.bin"), b"force-materialize").expect("force scan marker");
}

#[test]
fn attested_unpinned_identity_never_resurrects_a_stale_cached_pin() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "pinned victim")],
    );
    let ctx_a = open_session(scratch.path());
    ctx_a.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx_a, "pinned victim");
    pin_active(&ctx_a, &victim, "pin-victim");

    let stale_cache = tempdir().expect("stale cache");
    copy_store_db(&ctx_a.cache_dir, stale_cache.path());

    ctx_a
        .session
        .pin_memo(
            PinMemoRequest::new(
                OperationId::parse("unpin-victim").expect("op"),
                MemoId::parse(&victim).expect("id"),
                PinPolicy::Unpinned,
            )
            .expect("unpin req"),
        )
        .expect("unpin");
    ctx_a.session.settle_workspace().expect("settle unpin");
    assert!(!is_pinned(&ctx_a, &victim));

    force_full_scan(&ctx_a.workspace);
    let ctx_b = open_with(
        &ctx_a.workspace,
        Some(&ctx_a.state_dir),
        Some(stale_cache.path()),
    )
    .expect("open with stale cache");
    ctx_b
        .session
        .rebuild_projection()
        .expect("materialize overrides stale pin");

    assert!(!is_pinned(&ctx_b, &victim));
    assert_eq!(pin_rows(&ctx_b.cache_dir), Vec::new());
    assert_equivalent_to_fresh_scan(&ctx_b);
}

#[test]
fn purged_attested_identity_cannot_carry_a_stale_cache_pin() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "pinned victim")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx, "pinned victim");
    pin_active(&ctx, &victim, "pin-victim");

    let summary = summaries(&ctx.session, false)
        .into_iter()
        .find(|s| s.memo_id == victim)
        .expect("summary");
    ctx.session
        .delete_memo(DeleteMemoRequest {
            operation_id: OperationId::parse("del-victim").expect("op"),
            version: lomo_application::MemoVersion::try_from(&summary).expect("version"),
            trashed_at_ms: Some(1_757_500_000_000),
        })
        .expect("trash");
    ctx.session.settle_workspace().expect("settle trash");

    let stale_cache = tempdir().expect("stale cache");
    copy_store_db(&ctx.cache_dir, stale_cache.path());

    let trashed = summaries(&ctx.session, true)
        .into_iter()
        .find(|s| s.memo_id == victim)
        .expect("trashed");
    ctx.session
        .permanently_delete_many(&PermanentDeleteManyRequest {
            operation_id: OperationId::parse("purge-victim").expect("op"),
            targets: vec![PermanentDeleteManyTarget {
                memo_id: MemoId::parse(&victim).expect("id"),
                source_path: trashed.source_path,
                expected_revision: trashed.content_revision,
                expected_fingerprint: trashed.file_fingerprint,
            }],
        })
        .expect("purge");
    ctx.session.settle_workspace().expect("settle purge");

    force_full_scan(&ctx.workspace);
    let ctx_b = open_with(
        &ctx.workspace,
        Some(&ctx.state_dir),
        Some(stale_cache.path()),
    )
    .expect("open with stale cache");
    ctx_b
        .session
        .rebuild_projection()
        .expect("materialize drops purged pin");

    assert_eq!(pin_rows(&ctx_b.cache_dir), Vec::new());
    assert_equivalent_to_fresh_scan(&ctx_b);
}

#[test]
fn headless_dead_identity_cache_pin_never_lands_orphaned() {
    let scratch = tempdir().expect("workspace");
    write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "stayer")]);
    write_doc(
        scratch.path(),
        "2026_09_11.md",
        &[("10:01:00", "vanishing pinned")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx, "vanishing pinned");
    pin_active(&ctx, &victim, "pin-vanish");

    let stale_cache = tempdir().expect("stale cache");
    copy_store_db(&ctx.cache_dir, stale_cache.path());

    fs::remove_file(ctx.workspace.join("2026_09_11.md")).expect("remove source document");
    force_full_scan(&ctx.workspace);

    let ctx_b = open_with(
        &ctx.workspace,
        Some(&ctx.state_dir),
        Some(stale_cache.path()),
    )
    .expect("open with stale cache");
    ctx_b
        .session
        .rebuild_projection()
        .expect("materialize drops dead pin");

    let live_ids: BTreeSet<_> = summaries(&ctx_b.session, false)
        .into_iter()
        .map(|s| s.memo_id)
        .collect();
    assert!(!live_ids.contains(&victim));
    assert_eq!(pin_rows(&ctx_b.cache_dir), Vec::new());
    assert_equivalent_to_fresh_scan(&ctx_b);
}

#[test]
fn corrupt_control_state_fails_closed_identically_on_live_and_cold_open() {
    let scratch = tempdir().expect("workspace");
    write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "pinned")]);
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx, "pinned");
    pin_active(&ctx, &victim, "pin-victim");

    let conn =
        rusqlite::Connection::open(ctx.state_dir.join("control.db")).expect("open control db");
    conn.execute(
        "UPDATE memo_state SET pinned_at_ms = NULL WHERE memo_id = ?1",
        rusqlite::params![victim],
    )
    .expect("corrupt pinned_at_ms");
    drop(conn);

    let incremental_err = ctx
        .session
        .rebuild_projection()
        .expect_err("corrupt pin state must fail closed incrementally");
    let Err(cold_err) = open_with(&ctx.workspace, Some(&ctx.state_dir), None) else {
        panic!("corrupt pin state must fail closed on cold open")
    };
    assert_eq!(incremental_err.code(), cold_err.code());
}

#[test]
fn batch_permanent_delete_and_survivor_pins_match_fresh_materialize() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[
            ("10:00:00", "survivor pinned"),
            ("10:01:00", "doomed pinned"),
        ],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let survivor = memo_by_body(&ctx, "survivor pinned");
    let doomed = memo_by_body(&ctx, "doomed pinned");
    pin_active(&ctx, &survivor, "pin-survivor");
    pin_active(&ctx, &doomed, "pin-doomed");

    let doomed_summary = summaries(&ctx.session, false)
        .into_iter()
        .find(|s| s.memo_id == doomed)
        .expect("doomed summary");
    ctx.session
        .delete_memo(DeleteMemoRequest {
            operation_id: OperationId::parse("trash-doomed").expect("op"),
            version: lomo_application::MemoVersion::try_from(&doomed_summary).expect("version"),
            trashed_at_ms: Some(1_757_500_000_000),
        })
        .expect("trash doomed");
    ctx.session.settle_workspace().expect("settle trash");

    let trashed = summaries(&ctx.session, true)
        .into_iter()
        .find(|s| s.memo_id == doomed)
        .expect("trashed doomed");
    ctx.session
        .permanently_delete_many(&PermanentDeleteManyRequest {
            operation_id: OperationId::parse("purge-doomed").expect("op"),
            targets: vec![PermanentDeleteManyTarget {
                memo_id: MemoId::parse(&doomed).expect("id"),
                source_path: trashed.source_path,
                expected_revision: trashed.content_revision,
                expected_fingerprint: trashed.file_fingerprint,
            }],
        })
        .expect("batch purge");
    ctx.session.settle_workspace().expect("settle purge");

    // Unrelated external edit triggers incremental reconcile alongside surviving pin.
    write_doc(scratch.path(), "2026_09_11.md", &[("11:00:00", "neighbor")]);
    ctx.session.rebuild_projection().expect("reconcile");

    let pins = pin_rows(&ctx.cache_dir);
    assert_eq!(pins.len(), 1);
    assert_eq!(
        pins.first().map(|(id, _)| id.as_str()),
        Some(survivor.as_str())
    );
    assert_equivalent_to_fresh_scan(&ctx);
}
