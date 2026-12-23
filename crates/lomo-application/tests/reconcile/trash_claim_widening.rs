use super::{
    assert_equivalent_to_fresh_scan, commit_dual_lane, ghost_record, memo_by_body, open_session,
    projected_ids, remove_trash_record, write_doc, write_purge_tombstone, write_trash_record,
};
use tempfile::tempdir;

#[test]
fn a_removed_trash_record_over_a_live_document_must_restore_the_document_lane() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "dual lane victim")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx, "dual lane victim");
    commit_dual_lane(&ctx, &victim);

    // The record half of a restore arrives alone — the document already
    // carried the block when the dual lane committed, so nothing in this
    // pass re-reads it. The document is the only remaining authority and
    // it still emits the identity: the row must stay, untrashed.
    remove_trash_record(&ctx.workspace, &victim);
    ctx.session
        .rebuild_projection()
        .expect("the scoped removal converge, not error");

    assert_equivalent_to_fresh_scan(&ctx);
    assert!(
        projected_ids(&ctx, false).contains(&victim),
        "the document lane must survive the record's removal — the \
         document still emits the identity",
    );
}

/// The same gap through the purge arm: `apply_purged_id` deletes every row
/// carrying `memo_trash`, and a dual-lane committed row carries both. The
/// tombstone is documented to suppress only the trash lane — a cold scan
/// keeps the document row because the document still emits the identity —
/// but the incremental apply deletes it outright when the document was not
/// rescanned in the same pass.
#[test]
fn a_purge_tombstone_over_a_live_document_must_keep_its_document_lane() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "dual lane victim")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx, "dual lane victim");
    commit_dual_lane(&ctx, &victim);

    // A peer-delivered tombstone lands while the document is untouched.
    // Cold: the record is suppressed, the document row stays — the
    // tombstone retires the trash lane only.
    write_purge_tombstone(&ctx.state_dir, &victim, "r4-purge");
    ctx.session
        .rebuild_projection()
        .expect("the scoped purge converges");

    assert_equivalent_to_fresh_scan(&ctx);
    assert!(
        projected_ids(&ctx, false).contains(&victim),
        "the tombstone suppresses the trash lane, never the document lane"
    );
}

/// The retire is correct for the lane it was designed for: a
/// document-absent echo's authority is the record alone — delete it and
/// the identity leaves the projection exactly as the cold scan computes.
#[test]
fn a_removed_trash_record_over_an_echo_still_retires_the_identity() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let ghost = "m_00000000000000000000000000000re4a1";

    write_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_10.md", b"ghost-doc", 1_757_500_000_000),
    );
    ctx.session.rebuild_projection().expect("claim");
    assert!(projected_ids(&ctx, true).contains(ghost), "fixture sanity");

    remove_trash_record(&ctx.workspace, ghost);
    ctx.session
        .rebuild_projection()
        .expect("echo retire converges");
    assert!(
        !projected_ids(&ctx, true).contains(ghost) && !projected_ids(&ctx, false).contains(ghost),
        "with the record gone nothing attests the identity"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

/// The delete+reinsert convergence arm: when the record removal and the
/// document change land in the SAME pass, the rescan re-emits the identity
/// into `memo_upserts`; `memo_removes` deleting the row first and the
/// upsert re-creating it after is exactly the cold outcome — untrashed
/// document lane restored. The hole is specifically the unrescanned arm.
#[test]
fn a_rescanned_document_survives_a_same_pass_record_delete() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "dual lane victim")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx, "dual lane victim");
    commit_dual_lane(&ctx, &victim);

    // The restore arrives as one diff: document re-emits the block, the
    // record leaves — both scopes in one transaction.
    write_doc(
        &ctx.workspace,
        "2026_09_10.md",
        &[
            ("10:00:00", "stayer"),
            ("10:01:00", "dual lane victim"),
            ("10:03:00", "restored neighbor"),
        ],
    );
    remove_trash_record(&ctx.workspace, &victim);
    ctx.session
        .rebuild_projection()
        .expect("same-pass rescan converges the restore");
    assert_equivalent_to_fresh_scan(&ctx);
}

/// The purge-ordering rescue arm the fix did add: `purged_upserts` land
/// before `memo_upserts`, so a tombstone arriving in the same pass as the
/// document's rescan lets the re-emitted row re-project after the delete —
/// cold-isomorphic. The remaining hole is the unchanged-document arm.
#[test]
fn a_rescanned_document_survives_a_same_pass_purge() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "dual lane victim")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx, "dual lane victim");
    commit_dual_lane(&ctx, &victim);

    write_doc(
        &ctx.workspace,
        "2026_09_10.md",
        &[
            ("10:00:00", "stayer"),
            ("10:01:00", "dual lane victim"),
            ("10:03:00", "restored neighbor"),
        ],
    );
    write_purge_tombstone(&ctx.state_dir, &victim, "r4-purge-rescan");
    ctx.session
        .rebuild_projection()
        .expect("same-pass rescan converges the purge");
    assert_equivalent_to_fresh_scan(&ctx);
}

/// A first claim on a path a live document occupies (without emitting the
/// identity) squats under it by sibling derivation: no committed row for
/// the identity exists, so the merge's `current=None` arm anchors the
/// sibling document's fingerprint — the cold outcome, and the post-apply
/// self-certification's re-derived expectation.
#[test]
fn a_first_claim_squatting_a_live_document_path_anchors_the_sibling() {
    let scratch = tempdir().expect("workspace");
    write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "stayer")]);
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let ghost = "m_00000000000000000000000000000re4a2";

    write_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_10.md", b"not-the-doc", 1_757_500_000_000),
    );
    ctx.session
        .rebuild_projection()
        .expect("first claim squats the live path by sibling anchor");
    assert!(projected_ids(&ctx, true).contains(ghost), "fixture sanity");
    assert_equivalent_to_fresh_scan(&ctx);
}

/// A dual-lane claim rewritten on the same path keeps the document's
/// fingerprint authority: the rescan the disambiguation stage widens
/// re-emits the identity, the merge sees the fresh document row, and the
/// record's own claimed fingerprint never touches the committed row.
#[test]
fn a_dual_lane_record_rewrite_keeps_document_attestation() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "dual lane victim")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = memo_by_body(&ctx, "dual lane victim");
    commit_dual_lane(&ctx, &victim);

    // Same path, drifted claim: the document still emits the identity, so
    // the claim's fingerprint is payload, never authority.
    write_trash_record(
        &ctx.workspace,
        &ghost_record(
            &victim,
            "2026_09_10.md",
            b"drifted-claim",
            1_757_500_999_000,
        ),
    );
    ctx.session
        .rebuild_projection()
        .expect("same-path rewrite converges on the document lane");
    assert_equivalent_to_fresh_scan(&ctx);
}
