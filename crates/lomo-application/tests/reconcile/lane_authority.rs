use super::{
    Ctx, assert_equivalent_to_fresh_scan, commit_dual_lane, ghost_record, memo_by_body,
    open_session, projected_ids, remove_trash_record, summaries, write_doc, write_purge_tombstone,
    write_trash_record,
};
use lomo_application::{DeleteMemoRequest, PinMemoRequest, PinPolicy, TrashMemoRequest};
use lomo_core::OperationId;
use lomo_workspace::MemoId;
use std::path::Path;
use tempfile::tempdir;

/// Deletes the durable purge tombstone for `memo_id` from `control.db`.
fn remove_purge_tombstone(state_dir: &Path, memo_id: &str) {
    let conn = rusqlite::Connection::open(state_dir.join("control.db"))
        .expect("open control.db to remove purge tombstone");
    let removed = conn
        .execute(
            "DELETE FROM purged_memo WHERE memo_id = ?1",
            rusqlite::params![memo_id],
        )
        .expect("delete purge tombstone row");
    assert_eq!(removed, 1, "purge tombstone row must exist");
}

/// Pins a memo through the app path so the durable state tip keeps
/// `pinned=true` — the fact every pin probe below depends on. The rebuild
/// realigns the committed `memo_pin` row to the durable tip's timestamp
/// (the mutation publishes a wall-clock value the scan later rewrites).
fn pin_active(ctx: &Ctx, memo_id: &str, operation_id: &str) {
    ctx.session
        .pin_memo(
            PinMemoRequest::new(
                OperationId::parse(operation_id).expect("operation id"),
                MemoId::parse(memo_id).expect("memo id"),
                PinPolicy::Pinned { at_ms: None },
            )
            .expect("pin request"),
        )
        .expect("pin");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    ctx.session
        .rebuild_projection()
        .expect("the pin's durable state records reconcile");
    assert!(
        summaries(&ctx.session, false)
            .iter()
            .any(|summary| summary.memo_id == memo_id && summary.is_pinned),
        "fixture sanity: the memo is pinned"
    );
}

/// Trashes a memo through the app path: the document block is removed, a
/// durable trash record is written, and the state tip keeps `pinned=true`
/// when the memo was pinned — exactly the durable shape a peer replays.
/// A `purged_memo` target takes the delete's tombstone-aware retirement
/// (the row is dropped outright, never left trashed), so the caller picks
/// the committed shape it expects.
fn app_trash(ctx: &Ctx, memo_id: &str, operation_id: &str) {
    let summary = summaries(&ctx.session, false)
        .into_iter()
        .find(|summary| summary.memo_id == memo_id)
        .expect("active summary");
    ctx.session
        .delete_memo(DeleteMemoRequest {
            operation_id: OperationId::parse(operation_id).expect("operation id"),
            version: lomo_application::MemoVersion::try_from(&summary).expect("version"),
            trashed_at_ms: Some(1_757_500_000_000),
        })
        .expect("app trash");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    ctx.session
        .rebuild_projection()
        .expect("the trash's durable records reconcile");
    assert!(
        projected_ids(ctx, true).contains(memo_id),
        "fixture sanity: the memo is committed trashed"
    );
}

/// Writes a durable pinned state row into `control.db` without any document or record.
fn write_pinned_state_tip(state_dir: &Path, memo_id: &str, pinned_at_ms: i64) {
    lomo_store::ControlStore::open(state_dir)
        .expect("open control store")
        .set_pin_state(memo_id, Some(pinned_at_ms), "peer-pin", pinned_at_ms)
        .expect("write pin state");
}

/// `apply_purged_id`'s row delete cascades `memo_pin`. The batch's answer is
/// the `purged_upserts ∩ committed_trashed ∩ emitted_ids` gate pushing the
/// identity back through `state_memos` so the durable pin tip lands on the
/// reinserted row. A pinned dual-lane identity purged while its document is
/// untouched must come back active AND pinned — exactly what a cold scan
/// commits (tombstone suppresses the record only, pin tip still applies).
#[test]
fn a_purge_tombstone_over_a_pinned_dual_lane_memo_re_pins_the_reinserted_row() {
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
    commit_dual_lane(&ctx, &victim);

    write_purge_tombstone(&ctx.state_dir, &victim, "r5-purge");
    ctx.session
        .rebuild_projection()
        .expect("the scoped purge converges and re-pins");

    assert_equivalent_to_fresh_scan(&ctx);
    let summary = summaries(&ctx.session, false)
        .into_iter()
        .find(|summary| summary.memo_id == victim)
        .expect("the document lane survives");
    assert!(
        summary.is_pinned && !summary.is_trashed,
        "the tombstone may kill the trash lane only — the reinserted \
         document row must get its durable pin back"
    );
}

/// The `trash_removed` arm's `retire_memo` already re-pushes `state_memos`
/// unconditionally: a pinned dual-lane identity whose record is deleted
/// must come back active AND pinned — the pin row the cascade took is
/// re-derived from the durable tip, as a cold scan does.
#[test]
fn a_removed_trash_record_over_a_pinned_dual_lane_memo_restores_lane_and_pin() {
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
    commit_dual_lane(&ctx, &victim);

    remove_trash_record(&ctx.workspace, &victim);
    ctx.session
        .rebuild_projection()
        .expect("the scoped removal converges and re-pins");

    assert_equivalent_to_fresh_scan(&ctx);
    let summary = summaries(&ctx.session, false)
        .into_iter()
        .find(|summary| summary.memo_id == victim)
        .expect("the document lane is restored");
    assert!(
        summary.is_pinned && !summary.is_trashed,
        "the record was the only trash authority — the restored document \
         row must get its durable pin back"
    );
}

#[test]
fn a_retired_pinned_echo_converges_incremental_and_cold_identically() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "pinned echo")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let echo = memo_by_body(&ctx, "pinned echo");
    pin_active(&ctx, &echo, "pin-echo");
    app_trash(&ctx, &echo, "del-echo");
    assert_equivalent_to_fresh_scan(&ctx);

    // Peer-style record deletion: the only trash authority leaves, no
    // document emits the identity, and the durable state tip still says
    // pinned — the retire meets a dead pin fact, not a landable one.
    remove_trash_record(&ctx.workspace, &echo);
    ctx.session
        .rebuild_projection()
        .expect("a dead pinned tip must not wedge the scoped reconcile");
    assert_equivalent_to_fresh_scan(&ctx);
}

/// The purge arm reaches the same dead pin fact through the widen itself:
/// the `purged_upserts ∩ committed_trashed` arm inserts the live document
/// into `docs_changed`, the rescan does not re-emit the echo, and
/// `documents()` retires it through `retire_memo`. The landing tombstone
/// suppression plus the dead tip still converge on both paths — the cold
/// scan emits nothing for the identity either.
#[test]
fn a_purge_tombstone_over_a_pinned_echo_converges_incremental_and_cold_identically() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "pinned echo")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let echo = memo_by_body(&ctx, "pinned echo");
    pin_active(&ctx, &echo, "pin-echo");
    app_trash(&ctx, &echo, "del-echo");
    assert_equivalent_to_fresh_scan(&ctx);

    write_purge_tombstone(&ctx.state_dir, &echo, "r5-purge-echo");
    ctx.session
        .rebuild_projection()
        .expect("a tombstoned pinned echo must not wedge the scoped reconcile");
    assert_equivalent_to_fresh_scan(&ctx);
}

#[test]
fn a_permanently_deleted_pinned_memo_converges_the_next_reconcile_too() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "doomed")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let doomed = memo_by_body(&ctx, "doomed");
    pin_active(&ctx, &doomed, "pin-doomed");

    // No reconcile between trash and permanent delete: the durable
    // writes of both operations are still pending diffs, so the state
    // head diff reaches the pin re-walk with the parent row already gone.
    let summary = summaries(&ctx.session, false)
        .into_iter()
        .find(|summary| summary.memo_id == doomed)
        .expect("active summary");
    ctx.session
        .delete_memo(DeleteMemoRequest {
            operation_id: OperationId::parse("del-doomed").expect("operation id"),
            version: lomo_application::MemoVersion::try_from(&summary).expect("version"),
            trashed_at_ms: Some(1_757_500_000_000),
        })
        .expect("app trash");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    ctx.session
        .apply_trash_action(&TrashMemoRequest {
            operation_id: OperationId::parse("purge-doomed").expect("operation id"),
            version: lomo_application::MemoVersion::try_from(
                &ctx.session
                    .projected_memo(&doomed)
                    .expect("read trash")
                    .expect("trashed memo")
                    .summary,
            )
            .expect("version"),
            action: lomo_application::TrashAction::PermanentDelete,
        })
        .expect("permanent delete");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");

    ctx.session
        .rebuild_projection()
        .expect("a dead pinned tip must not wedge the scoped reconcile");
    assert_equivalent_to_fresh_scan(&ctx);
}

#[test]
fn a_permanently_deleted_pinned_memo_materializes_cold_identically() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "doomed")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let doomed = memo_by_body(&ctx, "doomed");
    pin_active(&ctx, &doomed, "pin-doomed");
    app_trash(&ctx, &doomed, "del-doomed");
    ctx.session
        .apply_trash_action(&TrashMemoRequest {
            operation_id: OperationId::parse("purge-doomed").expect("operation id"),
            version: lomo_application::MemoVersion::try_from(
                &ctx.session
                    .projected_memo(&doomed)
                    .expect("read trash")
                    .expect("trashed memo")
                    .summary,
            )
            .expect("version"),
            action: lomo_application::TrashAction::PermanentDelete,
        })
        .expect("permanent delete");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");

    ctx.session
        .rebuild_projection()
        .expect("the live session stays converged");
    assert_equivalent_to_fresh_scan(&ctx);
}

/// The purest dead-pin fact: a peer-delivered state head whose tip says
/// `pinned=true` for an identity nothing else in the workspace emits — no
/// document block, no trash record, not even a committed row. The scoped
/// `state_heads` arm re-walks it to a dead fact and the cold `pins()`
/// filter drops it; both paths converge on "no such identity".
#[test]
fn a_pinned_state_tip_over_a_rowless_identity_converges_both_paths() {
    let scratch = tempdir().expect("workspace");
    write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "stayer")]);
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");

    write_pinned_state_tip(&ctx.state_dir, "ghost-pinned", 1_757_500_000_000);
    ctx.session
        .rebuild_projection()
        .expect("a rowless pinned tip must not wedge the scoped reconcile");
    assert_equivalent_to_fresh_scan(&ctx);
    assert!(
        !projected_ids(&ctx, false).contains("ghost-pinned")
            && !projected_ids(&ctx, true).contains("ghost-pinned"),
        "a dead pinned tip projects no identity on either lane"
    );
}

/// `purged_upserts ∩ committed_trashed` is exactly the row set
/// `apply_purged_id` deletes. A tombstone over a pure document row (no
/// `memo_trash` membership) suppresses records only — the row is neither
/// widened nor deleted, matching the cold scan's answer byte for byte.
#[test]
fn a_purge_tombstone_over_a_pure_document_row_suppresses_only_records() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "doc only victim")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx, "doc only victim");

    // A peer-delivered tombstone for an identity that was never trashed:
    // no membership means `apply_purged_id` must leave the row standing.
    write_purge_tombstone(&ctx.state_dir, &victim, "r5-pure-purge");
    ctx.session
        .rebuild_projection()
        .expect("the scoped purge keeps the document row");
    assert!(
        projected_ids(&ctx, false).contains(&victim),
        "the document row must survive a tombstone it never asked for"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

/// The fourth arbitration path: `purge_removed` lifting the tombstone over
/// a purged identity while its durable claim record is still live. The
/// lifted suppression lets the record claim again — the same row a cold
/// scan produces once the tombstone is gone. (The app-level delete on a
/// tombstoned identity retires the row outright, so the record waits
/// suppressed in durable state until the lift.)
#[test]
fn a_lifted_tombstone_reclaims_the_suppressed_record() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "reclaimed")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let reclaimed = memo_by_body(&ctx, "reclaimed");

    // Peer tombstone over the pure document row: it commits `purged_memo`
    // while the row stays active.
    write_purge_tombstone(&ctx.state_dir, &reclaimed, "r5-lift");
    ctx.session
        .rebuild_projection()
        .expect("the tombstone commits");
    assert_equivalent_to_fresh_scan(&ctx);

    // The app trashes the tombstoned identity: the mutation retires the
    // row outright and leaves the suppressed record in durable state.
    let summary = summaries(&ctx.session, false)
        .into_iter()
        .find(|summary| summary.memo_id == reclaimed)
        .expect("active summary");
    ctx.session
        .delete_memo(DeleteMemoRequest {
            operation_id: OperationId::parse("del-reclaimed").expect("operation id"),
            version: lomo_application::MemoVersion::try_from(&summary).expect("version"),
            trashed_at_ms: Some(1_757_500_000_000),
        })
        .expect("app delete on a tombstoned memo retires the row");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    ctx.session
        .rebuild_projection()
        .expect("the suppressed record stays suppressed");
    assert!(
        !projected_ids(&ctx, false).contains(&reclaimed)
            && !projected_ids(&ctx, true).contains(&reclaimed),
        "fixture sanity: the tombstoned identity left the projection"
    );

    // Peer lift: the tombstone disappears, the record speaks again.
    remove_purge_tombstone(&ctx.state_dir, &reclaimed);
    ctx.session
        .rebuild_projection()
        .expect("the lifted suppression lets the record claim");
    assert_equivalent_to_fresh_scan(&ctx);
    assert!(
        projected_ids(&ctx, true).contains(&reclaimed),
        "the reclaimed identity must be trashed again — the durable \
         record outlives the lifted tombstone"
    );
}

/// The same lift with the record removed in the very same pass: no
/// authority remains. The removed record resolves to neither a committed
/// trash owner nor an effective purge owner — the scope cannot be proven,
/// so the pass must fall back to the full scan rather than strand a stale
/// `purged_memo` row or a ghost identity.
#[test]
fn a_lifted_tombstone_plus_a_removed_record_falls_back_to_the_full_scan() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "twice dead")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx, "twice dead");

    write_purge_tombstone(&ctx.state_dir, &victim, "r5-lift-dead");
    ctx.session
        .rebuild_projection()
        .expect("the tombstone commits");
    assert_equivalent_to_fresh_scan(&ctx);

    // Tombstone and a never-claimed ghost record leave in one pass —
    // nothing re-attests, and the removed record's owner resolves to
    // neither lane's committed set.
    write_trash_record(
        &ctx.workspace,
        &ghost_record(&victim, "2026_09_10.md", b"doc", 1_757_500_000_000),
    );
    ctx.session
        .rebuild_projection()
        .expect("the suppressed record cannot project");
    remove_purge_tombstone(&ctx.state_dir, &victim);
    remove_trash_record(&ctx.workspace, &victim);
    ctx.session
        .rebuild_projection()
        .expect("the unclassifiable scope falls back and converges");
    assert_equivalent_to_fresh_scan(&ctx);
    assert!(
        projected_ids(&ctx, false).contains(&victim),
        "the document still emits the identity — the lift only freed the \
         suppression; the live doc lane keeps the row, exactly as a cold \
         scan reports"
    );
    assert!(
        !projected_ids(&ctx, true).contains(&victim),
        "no record survived the same-pass removal — nothing may re-trash it"
    );
}
