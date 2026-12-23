use super::{
    assert_equivalent_to_fresh_scan, lift_purge_tombstone, open_session, open_with,
    park_unclassifiable, projected_ids, summaries, write_doc, write_purge_tombstone,
    write_trash_record,
};
use lomo_application::{CreateMemoRequest, DeleteMemoRequest};
use lomo_core::{OperationId, RelativeWorkspacePath};
use lomo_workspace::{SourceFingerprint, TrashRecordCreate, TrashRecordV1};
use tempfile::tempdir;

#[test]
fn dual_lane_membership_must_not_flip_verdict_with_the_fallback_path() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "stayer"), ("10:01:00", "dual-lane memo")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");
    let victim = summaries(&ctx.session, false)
        .into_iter()
        .find(|summary| {
            ctx.session
                .projected_memo(&summary.memo_id)
                .expect("snapshot")
                .is_some_and(|snapshot| snapshot.body.contains("dual-lane memo"))
        })
        .expect("victim memo");
    let snapshot = ctx
        .session
        .projected_memo(&victim.memo_id)
        .expect("snapshot")
        .expect("victim snapshot");

    // The record arrives while the document still attests the block — e.g. a peer
    // redelivery or a sync merge that kept the local document revision. The doc
    // never changed, so the identity map still matches; the scoped pass is the
    // only writer that can converge this without the gate ever seeing it.
    write_trash_record(
        &ctx.workspace,
        &TrashRecordV1::try_new(TrashRecordCreate {
            memo_id: victim.memo_id.clone(),
            source_path: "2026_09_10.md".to_owned(),
            time_part: "10:01:00".to_owned(),
            source_fingerprint: victim.file_fingerprint.clone(),
            chronology_epoch_ms: snapshot.summary.created_at_ms,
            trashed_at_ms: 1_757_500_000_000,
            body: snapshot.body,
            tags: Vec::new(),
            attachments: Vec::new(),
            reminders: Vec::new(),
            has_todo: false,
            has_url: false,
        })
        .expect("record"),
    );
    ctx.session
        .rebuild_projection()
        .expect("the scoped pass accepts dual-lane facts");
    assert!(
        projected_ids(&ctx, true).contains(&victim.memo_id),
        "the merge arm converges dual-lane facts: the record claims the memo"
    );

    // The same durable facts on the inventory-gate path: an unrelated
    // unclassifiable `.lomo` passenger forces the fallback, and the pair
    // builder must answer "not equal" — materialize — not "corrupt". And a
    // fresh session must be able to open the same workspace — its first
    // reconcile reaches the same gate before materialize.
    park_unclassifiable(&ctx.workspace);
    let gated = ctx.session.rebuild_projection();
    let cold = open_with(&ctx.workspace, Some(&ctx.state_dir), None);
    assert!(
        gated.is_ok() && cold.is_ok(),
        "the inventory gate hard-errors on a state the merge arm converges: \
         gated={:?} cold={:?}",
        gated.map(|result| result.rewritten),
        cold.map(|_| ()).map_err(|error| format!("{error:?}"))
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

#[test]
fn inventory_gate_must_not_certify_trash_drift_under_fingerprint_collision() {
    let scratch = tempdir().expect("workspace");
    write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "stayer")]);
    let ctx = open_session(scratch.path());
    let doc_fingerprint = summaries(&ctx.session, false)
        .first()
        .expect("seeded memo")
        .file_fingerprint
        .clone();
    let ghost = "m_00000000000000000000000000000faded";

    // A durable trash record claiming the live document's fingerprint: the
    // committed row is anchored to the sibling document fingerprint either way,
    // so this is exactly the pair value the store will carry.
    let record = |body: &str, trashed_at_ms: i64| {
        TrashRecordV1::try_new(TrashRecordCreate {
            memo_id: ghost.to_owned(),
            source_path: "2026_09_10.md".to_owned(),
            time_part: "10:02:00".to_owned(),
            source_fingerprint: doc_fingerprint.clone(),
            chronology_epoch_ms: 1_757_400_000_000,
            trashed_at_ms,
            body: body.to_owned(),
            tags: Vec::new(),
            attachments: Vec::new(),
            reminders: Vec::new(),
            has_todo: false,
            has_url: false,
        })
        .expect("record")
    };
    write_trash_record(
        &ctx.workspace,
        &record("original trash body", 1_757_500_000_000),
    );
    ctx.session
        .rebuild_projection()
        .expect("the scoped pass claims the new trash record");
    assert!(projected_ids(&ctx, true).contains(ghost), "fixture sanity");

    // The record is redelivered with corrected content — same claimed
    // fingerprint, different recoverable facts. Pair evidence alone cannot see
    // it; the gate must refuse to certify so materialize re-derives the row.
    write_trash_record(
        &ctx.workspace,
        &record("rewritten trash body", 1_757_500_999_000),
    );
    park_unclassifiable(&ctx.workspace);
    ctx.session
        .rebuild_projection()
        .expect("the gated reconcile must not error — it must materialize");
    assert_equivalent_to_fresh_scan(&ctx);

    // Once realigned, the digest short-circuits — an unnoticed drift would be
    // cemented: every later pass must still agree with the cold peer.
    ctx.session.rebuild_projection().expect("steady-state");
    assert_equivalent_to_fresh_scan(&ctx);
}

#[test]
fn commit_written_files_converge_within_one_bounded_pass() {
    let scratch = tempdir().expect("workspace");
    write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "seed")]);
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");

    ctx.session
        .create_memo(CreateMemoRequest {
            operation_id: OperationId::parse("cw-create").expect("op"),
            relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("p")),
            time_token: Some("12:00:00".to_owned()),
            content: "committed through the SAF path".to_owned(),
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

    ctx.counting.reset();
    let first = ctx
        .session
        .rebuild_projection()
        .expect("post-commit reconcile");
    assert!(
        !first.rewritten,
        "re-reading the commit's own writes proves them content-identical"
    );
    assert!(
        ctx.counting.reads() <= 16,
        "certifying one commit's durable writes cost {} reads — the stale \
         listing evidence must converge in a bounded pass, not a re-scan: {:?}",
        ctx.counting.reads(),
        ctx.counting.paths()
    );

    ctx.counting.reset();
    ctx.session
        .rebuild_projection()
        .expect("follow-up reconcile");
    let rereads = ctx.counting.paths();
    assert!(
        rereads.iter().all(|path| path == ".lomo/layout_head.rec"),
        "once the listing rows are realigned the digest must short-circuit; \
         only the fixed layout-head validation read remains: {rereads:?}"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

/// Watchers legitimately emit directory-level paths; `cover_observed` attests
/// every currently listed path beneath the prefix — and nothing outside it. A
/// trash record observed only through its parent directory must still claim the
/// memo, while an unobserved new document must stay deferred until a
/// digest-diffed pass; over-covering would make attestation meaningless and
/// under-covering silently drops soft deletes.
#[test]
fn observed_directory_prefix_attests_nested_trash_records() {
    let scratch = tempdir().expect("workspace");
    write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "stayer")]);
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");
    let ghost = "m_00000000000000000000000000000feed0";

    // A durable record for a memo the document never held — the watcher only
    // reports the trash *directory*, not the file.
    write_trash_record(
        &ctx.workspace,
        &TrashRecordV1::try_new(TrashRecordCreate {
            memo_id: ghost.to_owned(),
            source_path: "2026_09_10.md".to_owned(),
            time_part: "10:02:00".to_owned(),
            source_fingerprint: SourceFingerprint::of_bytes(b"ghost-doc")
                .as_str()
                .to_owned(),
            chronology_epoch_ms: 1_757_400_000_000,
            trashed_at_ms: 1_757_500_000_000,
            body: "directory-attested trash body".to_owned(),
            tags: Vec::new(),
            attachments: Vec::new(),
            reminders: Vec::new(),
            has_todo: false,
            has_url: false,
        })
        .expect("record"),
    );

    // Control: an unrelated new document arrives in the same listing diff and is
    // NOT inside the observed prefix — it must stay deferred, not sneak into the
    // same scoped pass.
    write_doc(
        scratch.path(),
        "2026_09_11.md",
        &[("09:00:00", "unobserved document memo")],
    );

    ctx.session
        .reconcile_observed_paths(&[RelativeWorkspacePath::parse(".trash").expect("trash dir")])
        .expect("directory-scoped reconcile");

    assert!(
        projected_ids(&ctx, true).contains(ghost),
        "a directory-level observation must still admit the nested record"
    );
    assert!(
        summaries(&ctx.session, false)
            .iter()
            .all(|summary| summary.source_path != "2026_09_11.md"),
        "an unobserved document must not be covered by a `.trash` prefix"
    );

    // The deferred document converges on the next digest-diffed pass — deferral
    // must be honest, not silent loss.
    ctx.session
        .rebuild_projection()
        .expect("the deferred document catches up");
    assert!(
        summaries(&ctx.session, false)
            .iter()
            .any(|summary| summary.source_path == "2026_09_11.md"),
        "the deferred document must converge on the next pass"
    );
    assert_equivalent_to_fresh_scan(&ctx);
}

#[test]
fn tombstone_over_a_doc_present_memo_suppresses_only_the_trash_lane() {
    let scratch = tempdir().expect("workspace");
    write_doc(
        scratch.path(),
        "2026_09_10.md",
        &[("10:00:00", "still alive")],
    );
    let ctx = open_session(scratch.path());
    ctx.session.rebuild_projection().expect("seed rebuild");
    let alive = projected_ids(&ctx, false);
    assert_eq!(alive.len(), 1, "fixture sanity");
    let target = alive.iter().next().expect("the memo").clone();

    write_purge_tombstone(&ctx.state_dir, &target, "tb-purge");
    ctx.session
        .rebuild_projection()
        .expect("reconcile tombstone");
    assert!(
        projected_ids(&ctx, false).contains(&target),
        "a tombstone does not suppress a memo the document still attests"
    );
    assert_equivalent_to_fresh_scan(&ctx);

    // Suppression and re-claim, trash lane only: a tombstoned record never
    // projects, and lifting the tombstone lets the surviving record claim the
    // identity again — exactly once, in the trash lane.
    let ghost = "m_00000000000000000000000000000cafe0";
    write_trash_record(
        &ctx.workspace,
        &TrashRecordV1::try_new(TrashRecordCreate {
            memo_id: ghost.to_owned(),
            source_path: "2026_09_10.md".to_owned(),
            time_part: "10:02:00".to_owned(),
            source_fingerprint: SourceFingerprint::of_bytes(b"ghost-doc")
                .as_str()
                .to_owned(),
            chronology_epoch_ms: 1_757_400_000_000,
            trashed_at_ms: 1_757_500_000_000,
            body: "suppressed then reclaimed".to_owned(),
            tags: Vec::new(),
            attachments: Vec::new(),
            reminders: Vec::new(),
            has_todo: false,
            has_url: false,
        })
        .expect("record"),
    );
    write_purge_tombstone(&ctx.state_dir, ghost, "tb-purge-ghost");
    ctx.session
        .rebuild_projection()
        .expect("reconcile suppressed record");
    assert!(
        !projected_ids(&ctx, true).contains(ghost) && !projected_ids(&ctx, false).contains(ghost),
        "a tombstoned record must never project"
    );
    assert_equivalent_to_fresh_scan(&ctx);

    lift_purge_tombstone(&ctx.state_dir, ghost);
    ctx.session
        .rebuild_projection()
        .expect("reconcile lifted tombstone");
    assert!(
        projected_ids(&ctx, true).contains(ghost) && !projected_ids(&ctx, false).contains(ghost),
        "with suppression lifted the surviving record claims the memo — trash only"
    );
    assert_equivalent_to_fresh_scan(&ctx);

    // The standing tombstone must keep `delete_memo`'s committed projection equal
    // to what the same durable facts scan to: the block leaves the document and
    // the record it writes is already suppressed — no scan admits a trash row.
    let victim = summaries(&ctx.session, false)
        .into_iter()
        .find(|summary| summary.memo_id == target)
        .expect("victim row");
    ctx.session
        .delete_memo(DeleteMemoRequest {
            operation_id: OperationId::parse("tb-delete").expect("op"),
            version: lomo_application::MemoVersion::try_from(&victim).expect("version"),
            trashed_at_ms: Some(1_757_500_000_000),
        })
        .expect("delete over a standing tombstone");
    ctx.session
        .settle_workspace()
        .expect("committed writes converge");
    assert!(
        !projected_ids(&ctx, true).contains(&target)
            && !projected_ids(&ctx, false).contains(&target),
        "the commit arm must not project a trash row the standing tombstone \
         already suppresses in every cold scan"
    );
}
