use super::{
    assert_equivalent_to_fresh_scan, ghost_record, open_session, park_unclassifiable,
    projected_ids, summaries, write_doc,
};
use lomo_workspace::{
    SourceFingerprint, TrashRecordV1, trash_record_relative_path, write_trash_record_atomic,
};
use rusqlite::OptionalExtension;
use std::fs;
use std::path::Path;
use tempfile::tempdir;

/// The committed `record_digest` for one trash identity, read at the raw layer.
fn committed_digest(cache_dir: &Path, memo_id: &str) -> Option<String> {
    let db = cache_dir.join(".lomo-sqlite").join("store.db");
    let conn = rusqlite::Connection::open(&db).expect("store db");
    conn.query_row(
        "SELECT record_digest FROM memo_trash WHERE memo_id=?1",
        rusqlite::params![memo_id],
        |row| row.get(0),
    )
    .optional()
    .expect("digest query")
}

/// Simulates the post-v11→v12-migration committed state: the row survives with
/// a `''` digest the scan can never reproduce.
fn blank_out_digest(cache_dir: &Path, memo_id: &str) {
    let db = cache_dir.join(".lomo-sqlite").join("store.db");
    let conn = rusqlite::Connection::open(&db).expect("store db");
    let changed = conn
        .execute(
            "UPDATE memo_trash SET record_digest='' WHERE memo_id=?1",
            rusqlite::params![memo_id],
        )
        .expect("tamper digest");
    assert_eq!(changed, 1, "fixture tamper must hit the trash row");
}

fn replace_trash_record(workspace: &Path, record: &TrashRecordV1) {
    let rel = trash_record_relative_path(&record.memo_id, &record.source_path).expect("trash path");
    let abs = workspace.join(rel.as_str());
    fs::create_dir_all(abs.parent().expect("record dir")).expect("record dir");
    write_trash_record_atomic(&abs, record).expect("write record");
    // This fixture replaces one record, including its filename when the source moves.
    // Write first, then retire its previous address; do not turn a rewrite scenario into
    // two simultaneous claims for the same identity.
    for entry in fs::read_dir(abs.parent().expect("record dir")).expect("record dir") {
        let previous = entry.expect("record entry").path();
        let relative = format!(
            ".trash/{}",
            previous.file_name().expect("name").to_str().expect("utf8")
        );
        if previous != abs
            && lomo_workspace::trash_record_path_matches_identity(&relative, &record.memo_id)
        {
            fs::remove_file(previous).expect("retire replaced record address");
        }
    }
}

#[test]
fn a_v11_era_empty_digest_never_certifies_and_heals_on_the_first_gate() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "trash me")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");
    let victim = summaries(&ctx.session, false)
        .into_iter()
        .find(|summary| {
            ctx.session
                .projected_memo(&summary.memo_id)
                .expect("snapshot")
                .is_some_and(|snapshot| snapshot.body.contains("trash me"))
        })
        .expect("victim");
    let victim_id = victim.memo_id.clone();
    ctx.session
        .delete_memo(lomo_application::DeleteMemoRequest {
            operation_id: lomo_core::OperationId::parse("v11-delete").expect("op"),
            version: lomo_application::MemoVersion::try_from(&victim).expect("version"),
            trashed_at_ms: Some(1_757_500_000_000),
        })
        .expect("delete commits a trash row");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    let digest = committed_digest(&ctx.cache_dir, &victim_id).expect("trash row");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    assert!(!digest.is_empty(), "the commit path writes a real digest");

    // A v11-era store ends the session converged: the committed listing
    // snapshot already contains the record file the delete wrote. Settle
    // it so the blanked digest is the ONLY divergence the next pass sees.
    ctx.session
        .rebuild_projection()
        .expect("settle the listing after the delete");

    // The simulated migration window: row survives, digest blanked.
    blank_out_digest(&ctx.cache_dir, &victim_id);
    assert_eq!(
        committed_digest(&ctx.cache_dir, &victim_id).as_deref(),
        Some("")
    );

    // A listing-quiet reconcile certifies nothing and heals nothing — the
    // digest short-circuit answers without ever comparing the row.
    let quiet = ctx.session.rebuild_projection().expect("quiet reconcile");
    assert!(!quiet.rewritten, "a quiet pass must not claim a rewrite");
    assert_eq!(
        committed_digest(&ctx.cache_dir, &victim_id).as_deref(),
        Some(""),
        "descriptive: the short-circuit never inspected the blank row — \
         the fail-closed property is 'can never certify', not 'healed eagerly'"
    );

    // The first gate pass must materialize exactly once and repopulate the
    // real digest — then steady-state must short-circuit again.
    park_unclassifiable(&ctx.workspace);
    let gated = ctx
        .session
        .rebuild_projection()
        .expect("the gate must materialize, not error");
    assert!(
        gated.rewritten,
        "a '' digest can never equal the scanned attestation — the gate \
         must decline and materialize"
    );
    let healed = committed_digest(&ctx.cache_dir, &victim_id).expect("trash row");
    assert!(
        !healed.is_empty(),
        "materialize repopulates the attestation digest"
    );
    let steady = ctx.session.rebuild_projection().expect("steady-state");
    assert!(
        !steady.rewritten,
        "the healed row must certify on the very next pass — one materialize, \
         not a permanent rewrite loop"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

#[test]
fn a_rewritten_records_new_fingerprint_claim_must_reach_the_committed_row() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let ghost = "m_00000000000000000000000000000fade1";

    replace_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_10.md", b"ghost-doc-v1", 1_757_500_000_000),
    );
    ctx.session
        .rebuild_projection()
        .expect("the scoped pass claims the record");
    assert!(projected_ids(&ctx, true).contains(ghost), "fixture sanity");

    // The same durable record redelivered with a corrected fingerprint claim —
    // listing token drifts, the scoped diff admits exactly this record.
    replace_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_10.md", b"ghost-doc-v2", 1_757_500_000_000),
    );
    ctx.session
        .rebuild_projection()
        .expect("the scoped apply must converge the rewrite, not error");

    assert_equivalent_to_fresh_scan(&ctx);
}

#[test]
fn a_rewritten_records_new_source_path_claim_must_converge_not_wedge() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let ghost = "m_00000000000000000000000000000fade2";

    replace_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_10.md", b"ghost-doc", 1_757_500_000_000),
    );
    ctx.session
        .rebuild_projection()
        .expect("the scoped pass claims the record");

    // A peer redelivery moves the claim to a different source document —
    // `certification_image` treats this as "no certifiable image →
    // materialize", and materialize converges because no committed row
    // survives inside the temp build.
    replace_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_11.md", b"ghost-doc", 1_757_500_000_000),
    );
    let first = ctx.session.rebuild_projection();
    assert!(
        first.is_ok(),
        "the scoped apply hard-errored on a record rewrite the cold scan \
         converges — and the wedge repeats on every later pass: {first:?}"
    );
    let second = ctx.session.rebuild_projection();
    assert!(
        second.is_ok(),
        "the wedge is permanent: the failed transaction never re-lists, so \
         the same diff reproduces the same error forever: {second:?}"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

/// A rewritten fingerprint claim lands in the committed row on every scoped
/// pass — the record is the only fingerprint authority for a
/// document-absent identity, so each rewrite must re-derive the row from
/// the new claim instead of inheriting the superseded one.
#[test]
fn rewritten_fingerprint_claims_converge_through_every_scoped_pass() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let ghost = "m_00000000000000000000000000000bade1";

    for claim in [b"claim-v1".as_slice(), b"claim-v2", b"claim-v3"] {
        replace_trash_record(
            &ctx.workspace,
            &ghost_record(ghost, "2026_09_10.md", claim, 1_757_500_000_000),
        );
        ctx.session
            .rebuild_projection()
            .expect("every scoped pass converges the rewrite");
        let expected = SourceFingerprint::of_bytes(claim).as_str().to_owned();
        assert_eq!(
            ctx.session
                .projected_memo(ghost)
                .expect("read trash entry")
                .expect("trash entry")
                .summary
                .file_fingerprint,
            expected,
            "the committed fingerprint must be the record's current claim"
        );
    }
    assert_equivalent_to_fresh_scan(&ctx);
}

/// A moved `source_path` claim converges identically: with no document
/// emitting the identity, the record's new claim is the row's only truth —
/// the scoped apply commits it, and unrelated classifiable churn keeps the
/// converged image because the record never re-diffs onto a stale row.
#[test]
fn a_moved_source_path_claim_converges_and_stays_converged() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let ghost = "m_00000000000000000000000000000bade2";

    replace_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_10.md", b"ghost-doc", 1_757_500_000_000),
    );
    ctx.session.rebuild_projection().expect("claim");
    replace_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_11.md", b"ghost-doc", 1_757_500_000_000),
    );

    ctx.session
        .rebuild_projection()
        .expect("the scoped apply converges a moved claim — the cold verdict");

    // Ordinary classifiable churn keeps the converged image: the record no
    // longer re-diffs onto a stale committed row.
    write_doc(
        &ctx.workspace,
        "2026_09_20.md",
        &[("09:00:00", "unrelated doc churn")],
    );
    ctx.session
        .rebuild_projection()
        .expect("classifiable churn after the move must not disturb it");
    assert_equivalent_to_fresh_scan(&ctx);
}

/// A committed record echo can also squat under a *live* document path —
/// the document exists but does not emit the identity. A claim moving off
/// that path must converge like a cold scan (sibling-or-claim at the new
/// path): the echo may not act as document attestation, so the claimed
/// document is rescanned to decide the lane before the merge runs.
#[test]
fn a_moved_claim_off_a_live_document_path_converges_like_a_cold_scan() {
    let scratch = tempdir().expect("workspace");
    write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "stayer")]);
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let ghost = "m_00000000000000000000000000000bade3";

    // The record squats under the live document's path: the committed row is
    // a record echo anchored on the sibling document's fingerprint.
    replace_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_10.md", b"ghost-doc", 1_757_500_000_000),
    );
    ctx.session.rebuild_projection().expect("squatter claim");
    assert_equivalent_to_fresh_scan(&ctx);

    replace_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_11.md", b"ghost-doc", 1_757_500_000_000),
    );
    ctx.session
        .rebuild_projection()
        .expect("the echo row must not wedge the moved claim");
    assert_equivalent_to_fresh_scan(&ctx);
}

/// The guard is preserved for the lane it exists for: while a live document
/// still emits the identity, a record claiming a different source path is a
/// genuine attestation conflict — the scoped apply surfaces
/// `saf_trash_source_path_mismatch`, the same verdict the cold merge
/// produces, instead of silently moving the row off the document.
#[test]
fn a_record_claim_moving_off_a_live_document_still_fails_the_guard() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "dual lane memo")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed");
    let victim = summaries(&ctx.session, false)
        .first()
        .expect("seeded memo")
        .memo_id
        .clone();

    // The block still sits in the document: record + doc = dual lane.
    replace_trash_record(
        &ctx.workspace,
        &ghost_record(&victim, "2026_09_10.md", b"doc", 1_757_500_000_000),
    );
    ctx.session
        .rebuild_projection()
        .expect("a claim matching the live document commits dual lane");
    assert_equivalent_to_fresh_scan(&ctx);

    replace_trash_record(
        &ctx.workspace,
        &ghost_record(&victim, "2026_09_11.md", b"doc", 1_757_500_000_000),
    );
    let moved = ctx.session.rebuild_projection();
    assert_eq!(
        moved
            .as_ref()
            .expect_err("a claim moving off the live document must fail")
            .code(),
        "saf_trash_source_path_mismatch",
        "verdict parity with the cold merge — the live document still emits \
         the identity, so a disagreeing claim is a real attestation conflict"
    );
}

/// `time_part` is now committed to the `memo` projection row so file-native
/// header timestamps survive into display queries. A record rewrite that changes
/// only `time_part` must update the committed row, converge on the next pass, and
/// match a fresh cold scan (unlike declared `attachments`, which remain payload-only).
#[test]
fn a_rewrite_touching_time_part_updates_committed_row_and_converges() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let ghost = "m_00000000000000000000000000000fade3";

    let mut record = ghost_record(ghost, "2026_09_10.md", b"ghost-doc", 1_757_500_000_000);
    replace_trash_record(&ctx.workspace, &record);
    ctx.session.rebuild_projection().expect("claim");

    record.time_part = "23:59:59".to_owned();
    replace_trash_record(&ctx.workspace, &record);
    ctx.session
        .rebuild_projection()
        .expect("scoped apply updates time_part");
    assert_eq!(
        summaries(&ctx.session, true)
            .into_iter()
            .find(|summary| summary.memo_id == ghost)
            .expect("trashed summary")
            .time_part,
        "23:59:59",
    );
    let follow_up = ctx
        .session
        .rebuild_projection()
        .expect("follow-up pass converges");
    assert!(
        !follow_up.rewritten,
        "updated record digest must converge so the next pass performs no rewrite"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

/// The declared `attachments` list is payload, never evidence: attachment
/// rows derive from the body alone. A rewrite that changes only the declared
/// list (body untouched) must not move a single committed row — the digest
/// covers body-derived keys, so both the apply and the gate see an identical
/// image.
#[test]
fn a_rewrite_touching_only_declared_attachments_stays_converged() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let ghost = "m_00000000000000000000000000000fade4";

    let mut record = ghost_record(ghost, "2026_09_10.md", b"ghost-doc", 1_757_500_000_000);
    replace_trash_record(&ctx.workspace, &record);
    ctx.session.rebuild_projection().expect("claim");

    record.attachments = vec!["media/phantom.png".to_owned()];
    replace_trash_record(&ctx.workspace, &record);
    let result = ctx
        .session
        .rebuild_projection()
        .expect("scoped apply converges");
    assert!(
        !result.rewritten,
        "a declared-attachments rewrite moves nothing: attachment evidence \
         comes from the body, so the committed image is identical"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

/// `trashed_at_ms` IS a row-deciding fact: the digest covers it and the
/// committed `memo_trash.trashed_at_ms` column tracks it. A timestamp-only
/// rewrite through the scoped path must land in the committed row — and a
/// fresh oracle must agree byte-for-byte.
#[test]
fn a_rewrite_of_the_trash_timestamp_tracks_through_the_scoped_apply() {
    let scratch = tempdir().expect("workspace");
    let ctx = open_session(scratch.path());
    let ghost = "m_00000000000000000000000000000fade5";

    replace_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_10.md", b"ghost-doc", 1_757_500_000_000),
    );
    ctx.session.rebuild_projection().expect("claim");

    replace_trash_record(
        &ctx.workspace,
        &ghost_record(ghost, "2026_09_10.md", b"ghost-doc", 1_757_500_999_000),
    );
    ctx.session
        .rebuild_projection()
        .expect("scoped apply converges the timestamp");
    assert_equivalent_to_fresh_scan(&ctx);
}
