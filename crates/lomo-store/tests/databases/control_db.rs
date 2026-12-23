//! Contract tests for device-private `control.db` (`ControlStore`).

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use lomo_core::OperationId;
    use lomo_store::{
        AppendHistoryInput, CONTROL_DB_FILE_NAME, CONTROL_SCHEMA_VERSION, ControlStateChange,
        ControlStore, KEYFRAME_INTERVAL, MAX_HISTORY_REVISIONS_PER_MEMO, PurgeRecordV1,
        encode_purge_record, purge_record_relative_path,
    };
    use lomo_workspace::{
        HistoryHead, HistoryRevisionV2, HistoryTombstone, LomoLayoutVersion, MemoId,
        MemoIdentityMap, SourceBytes, SourceFingerprint, StateHead, StateRevisionCreate,
        StateRevisionV2, WorkspaceLayout, WorkspaceRelativePath, WorkspaceRootId,
        memo_identity_record_path, parse_workspace_document, write_history_head,
        write_history_revision, write_history_tombstone, write_record_atomic, write_state_head,
        write_state_revision,
    };
    use rusqlite::Connection;
    use tempfile::TempDir;

    fn root_id() -> WorkspaceRootId {
        WorkspaceRootId::Notes
    }

    fn op_id(suffix: &str) -> OperationId {
        OperationId::parse(&format!("op-control-{suffix}")).expect("valid op")
    }

    #[test]
    fn opens_with_wal_fk_and_round_trips_identity_state_and_purge() {
        let dir = TempDir::new().expect("tempdir");
        let mut store = ControlStore::open(dir.path()).expect("open control.db");
        assert_eq!(store.db_path(), dir.path().join(CONTROL_DB_FILE_NAME));

        let conn = Connection::open(store.db_path()).expect("raw sqlite");
        let version: u32 = conn
            .query_row("PRAGMA user_version", [], |row| row.get(0))
            .expect("user_version");
        assert_eq!(version, CONTROL_SCHEMA_VERSION);
        let fk: i64 = conn
            .query_row("PRAGMA foreign_keys", [], |row| row.get(0))
            .expect("fk");
        assert_eq!(fk, 1);
        let mode: String = conn
            .query_row("PRAGMA journal_mode", [], |row| row.get(0))
            .expect("journal_mode");
        assert_eq!(mode.to_ascii_lowercase(), "wal");

        let rel = WorkspaceRelativePath::parse("2026/01/01.md").expect("rel");
        let bytes = SourceBytes::try_from_bytes(b"- 10:00 first\n\n- 10:05 second\n".to_vec())
            .expect("bytes");
        let doc = parse_workspace_document(&bytes, "01").expect("doc");
        let m1 = MemoId::parse("0123456789abcdef0123456789abcdef").expect("m1");
        let m2 = MemoId::parse("fedcba9876543210fedcba9876543210").expect("m2");
        let map = MemoIdentityMap::initialize(
            op_id("init"),
            root_id(),
            rel,
            &doc,
            vec![m1.clone(), m2.clone()],
        )
        .expect("init map");

        store
            .upsert_identity_map(&map, 1_700_000_000_000)
            .expect("upsert identity");
        let loaded = store
            .get_identity_map_for_path(root_id(), "2026/01/01.md")
            .expect("get map")
            .expect("map exists");
        assert_eq!(loaded, map);
        let by_id = store
            .get_identity_for_memo(m1.as_str())
            .expect("by id")
            .expect("found");
        assert_eq!(by_id.0, "2026/01/01.md");

        let s1 = store
            .set_pin_state(
                m1.as_str(),
                Some(1_700_000_001_000),
                "op-pin-1",
                1_700_000_001_000,
            )
            .expect("pin");
        assert!(s1.is_pinned);
        assert_eq!(s1.pinned_at_ms, Some(1_700_000_001_000));
        let s2 = store
            .apply_state_change(
                m1.as_str(),
                ControlStateChange::Trash(1_700_000_002_000),
                "op-trash-1",
                1_700_000_002_000,
            )
            .expect("trash");
        assert!(s2.is_pinned);
        assert_eq!(s2.trashed_at_ms, Some(1_700_000_002_000));
        assert_eq!(s2.generation, 2);

        let pins = store.list_pins_batched(10, None).expect("pins");
        assert_eq!(pins.len(), 1);
        assert_eq!(pins.first().expect("pin 0").memo_id, m1.as_str());

        store
            .record_purged_memo(m2.as_str(), 1_700_000_003_000, Some("op-purge"))
            .expect("purge");
        assert!(store.is_purged(m2.as_str()).expect("is_purged"));
        assert!(!store.is_purged(m1.as_str()).expect("not purged"));
        assert_eq!(store.list_purged_ids().expect("purged ids").len(), 1);

        let removed = store
            .delete_identities_for_path("2026/01/01.md")
            .expect("delete identities");
        assert_eq!(removed, 2);
        assert!(
            store
                .get_identity_map_for_path(root_id(), "2026/01/01.md")
                .expect("gone")
                .is_none()
        );
    }

    #[test]
    fn zstd_keyframes_deltas_tamper_detection_and_20_revision_pruning_preserve_chain() {
        let dir = TempDir::new().expect("tempdir");
        let mut store = ControlStore::open(dir.path()).expect("open");
        let id = "11111111111111111111111111111111";

        let mut expected_bodies = Vec::new();
        let total = 26_u64;
        for rev in 1..=total {
            let body = format!(
                "# Title\nline 1 unchanged\nline 2 version {rev}\n{}\nfooter unchanged\n",
                "repeated payload block\n".repeat(12)
            );
            let fp = SourceFingerprint::of_bytes(body.as_bytes())
                .as_str()
                .to_owned();
            let entry = store
                .append_history_revision(&AppendHistoryInput {
                    memo_id: id,
                    revision_seq: None,
                    revision_id: None,
                    parent_id: None,
                    created_at_ms: 1_700_000_000_000 + i64::try_from(rev).expect("i64"),
                    updated_at_ms: 1_700_000_000_000 + i64::try_from(rev).expect("i64"),
                    source_path: "2026/01/02.md",
                    content: &body,
                    content_fingerprint: &fp,
                    pruned_at_ms: 1_700_000_100_000,
                })
                .expect("append");
            assert_eq!(entry.revision_seq, rev);
            assert_eq!(entry.is_keyframe, rev == 1 || rev % KEYFRAME_INTERVAL == 0);
            expected_bodies.push((rev, body, entry.revision_id));
        }

        // Only newest 20 revisions remain (seq 7..=26); seq 1..=6 were tombstoned.
        let retained = store.list_history_revisions(id).expect("list history");
        assert_eq!(retained.len(), MAX_HISTORY_REVISIONS_PER_MEMO);
        assert_eq!(retained.first().expect("newest").revision_seq, total);
        assert_eq!(retained.last().expect("oldest retained").revision_seq, 7);
        // Oldest surviving revisions 7, 8, 9 originally depended on evicted keyframe 5;
        // pruning promoted 7 to a standalone keyframe and re-anchored 8, 9 cleanly.
        let oldest = retained.last().expect("oldest retained");
        assert!(oldest.is_keyframe);
        for item in &retained {
            let expected = expected_bodies
                .iter()
                .find(|(seq, _, _)| *seq == item.revision_seq)
                .expect("expected seq");
            assert_eq!(item.content, expected.1);
            assert_eq!(
                store
                    .read_history_content(&item.revision_id)
                    .expect("read content")
                    .as_deref(),
                Some(expected.1.as_str())
            );
        }

        let tombstones = store.list_history_tombstones(id).expect("tombstones");
        assert_eq!(tombstones.len(), 6);

        let mut streamed = Vec::new();
        let count = store
            .stream_history_for_projection(7, |batch| {
                streamed.extend_from_slice(batch);
                Ok(())
            })
            .expect("stream");
        assert_eq!(count, 20);
        assert_eq!(streamed.len(), 20);

        // Tamper a compressed blob in SQLite -> decode must fail closed.
        let tampered_id = &retained.get(1).expect("second retained").revision_id;
        let raw_conn = Connection::open(store.db_path()).expect("raw conn");
        raw_conn
            .execute(
                "UPDATE memo_history_blob SET zstd_payload = X'deadbeef'
                 WHERE revision_id = ?1",
                rusqlite::params![tampered_id],
            )
            .expect("corrupt blob");
        let err = store
            .read_history_content(tampered_id)
            .expect_err("tampered payload must fail closed");
        assert_ne!(err.code(), "");
    }

    fn seed_legacy_tree(
        root: &std::path::Path,
    ) -> (MemoIdentityMap, MemoId, MemoId, lomo_workspace::RevisionId) {
        let lomo_root = root.join(".lomo");
        let layout = WorkspaceLayout::for_workspace_with_layout(root, LomoLayoutVersion::V2);
        std::fs::create_dir_all(lomo_root.join("identity/v1")).expect("id dir");
        std::fs::create_dir_all(lomo_root.join("purged/v1")).expect("purge dir");
        std::fs::create_dir_all(layout.state.join("heads")).expect("state heads");
        std::fs::create_dir_all(layout.state.join("objects")).expect("state objs");
        std::fs::create_dir_all(layout.history.join("heads")).expect("hist heads");
        std::fs::create_dir_all(layout.history.join("objects")).expect("hist objs");
        std::fs::create_dir_all(layout.history.join("tombstones")).expect("hist tombs");

        let rel = WorkspaceRelativePath::parse("2026/02/03.md").expect("rel");
        let bytes = SourceBytes::try_from_bytes(b"- 11:00 legacy memo\n".to_vec()).expect("bytes");
        let doc = parse_workspace_document(&bytes, "03").expect("doc");
        let active_id = MemoId::parse("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa").expect("active_id");
        let map = MemoIdentityMap::initialize(
            op_id("legacy-id"),
            root_id(),
            rel,
            &doc,
            vec![active_id.clone()],
        )
        .expect("init");
        let id_rel = memo_identity_record_path(map.root_id(), map.path()).expect("id rel");
        std::fs::write(root.join(id_rel.as_str()), map.encode().expect("enc")).expect("write id");

        let purged_id = MemoId::parse("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb").expect("purged_id");
        let purge = PurgeRecordV1 {
            memo_id: purged_id.as_str().to_owned(),
            operation_id: "op-legacy-purge".to_owned(),
            purged_at_ms: 1_700_000_010_000,
        };
        let purge_rel = purge_record_relative_path(purged_id.as_str()).expect("purge rel");
        std::fs::write(
            root.join(purge_rel.as_str()),
            encode_purge_record(&purge).expect("enc purge"),
        )
        .expect("write purge");

        write_record_atomic(
            &lomo_root.join("layout_head.rec"),
            &lomo_workspace::LomoPayload {
                kind: lomo_workspace::LomoRecordKind::LayoutHead,
                record_id: "layout".to_owned(),
                body_json: r#"{"layout":"v2"}"#.to_owned(),
            },
        )
        .expect("layout head");
        let state_rev = StateRevisionV2::create(StateRevisionCreate {
            memo_id: active_id.as_str(),
            parent: None,
            pinned: true,
            trashed: false,
            pinned_at_ms: Some(1_700_000_020_000),
            trashed_at_ms: None,
            pin_operation_id: Some("op-legacy-pin".to_owned()),
            trash_operation_id: None,
            canonical_metadata: "",
            created_at_ms: 1_700_000_020_000,
        })
        .expect("state rev");
        write_state_revision(&layout, &state_rev).expect("write state rev");
        write_state_head(
            &layout,
            &StateHead {
                memo_id: active_id.as_str().to_owned(),
                head_revision_id: state_rev.revision_id,
            },
        )
        .expect("write state head");
        let pruned_id = seed_legacy_history(&layout, &active_id);
        (map, active_id, purged_id, pruned_id)
    }

    fn seed_legacy_history(
        layout: &WorkspaceLayout,
        active_id: &MemoId,
    ) -> lomo_workspace::RevisionId {
        let fp1 = SourceFingerprint::of_bytes(b"rev 1 body")
            .as_str()
            .to_owned();
        let h1 = HistoryRevisionV2::create(
            active_id.as_str(),
            &[],
            "rev 1 body".to_owned(),
            &fp1,
            "",
            1_700_000_030_000,
        )
        .expect("h1");
        let fp2 = SourceFingerprint::of_bytes(b"rev 2 body")
            .as_str()
            .to_owned();
        let h2 = HistoryRevisionV2::create(
            active_id.as_str(),
            std::slice::from_ref(&h1),
            "rev 2 body".to_owned(),
            &fp2,
            "",
            1_700_000_031_000,
        )
        .expect("h2");
        write_history_revision(layout, &h1).expect("write h1");
        write_history_revision(layout, &h2).expect("write h2");
        write_history_head(
            layout,
            &HistoryHead {
                memo_id: active_id.as_str().to_owned(),
                head_revision_id: h2.revision_id,
            },
        )
        .expect("write h head");
        let pruned_fp = SourceFingerprint::of_bytes(b"pruned").as_str().to_owned();
        let pruned_id =
            lomo_workspace::RevisionId::compute(active_id.as_str(), &[], &pruned_fp, "");
        write_history_tombstone(
            layout,
            &HistoryTombstone {
                memo_id: active_id.as_str().to_owned(),
                revision_id: pruned_id.clone(),
                pruned_at_ms: 1_700_000_029_000,
            },
        )
        .expect("write tombstone");
        pruned_id
    }

    #[test]
    fn streaming_legacy_lomo_import_migrates_and_cleans_valid_tree_while_rejecting_corruption() {
        let dir = TempDir::new().expect("tempdir");
        let lomo_root = dir.path().join(".lomo");
        let (map, active_id, purged_id, pruned_id) = seed_legacy_tree(dir.path());

        let mut store = ControlStore::open(dir.path()).expect("open control");
        let summary = store
            .import_legacy_lomo_dir(&lomo_root, 2)
            .expect("import legacy");
        assert_eq!(summary.identities_imported, 1);
        assert_eq!(summary.purges_imported, 1);
        assert_eq!(summary.states_imported, 1);
        assert_eq!(summary.history_revisions_imported, 2);
        assert_eq!(summary.history_tombstones_imported, 1);
        assert!(store.legacy_import_completed().expect("completed flag"));
        assert!(!lomo_root.join("identity/v1").exists());
        assert!(!lomo_root.join("purged/v1").exists());
        assert!(!lomo_root.join("state/v2").exists());
        assert!(!lomo_root.join("history/v2").exists());

        assert_eq!(
            store
                .get_identity_map_for_path(root_id(), "2026/02/03.md")
                .expect("id")
                .expect("present"),
            map
        );
        assert!(store.is_purged(purged_id.as_str()).expect("purged"));
        assert!(
            store
                .get_state(active_id.as_str())
                .expect("state")
                .expect("pin")
                .is_pinned
        );
        let history = store
            .list_history_revisions(active_id.as_str())
            .expect("hist");
        assert_eq!(history.len(), 2);
        assert_eq!(history.first().expect("h2").content, "rev 2 body");
        assert_eq!(history.get(1).expect("h1").content, "rev 1 body");
        assert_eq!(
            store
                .list_history_tombstones(active_id.as_str())
                .expect("tomb"),
            vec![pruned_id.as_str().to_owned()]
        );

        // Fail-closed test: corrupt legacy record aborts import without deleting legacy dir.
        let bad_dir = TempDir::new().expect("bad dir");
        let bad_lomo = bad_dir.path().join(".lomo/purged/v1");
        std::fs::create_dir_all(&bad_lomo).expect("mkdir");
        std::fs::write(bad_lomo.join("bad.rec"), b"not-a-lomo-record").expect("write bad");
        let mut bad_store = ControlStore::open(bad_dir.path()).expect("open bad");
        let err = bad_store
            .import_legacy_lomo_dir(&bad_dir.path().join(".lomo"), 2)
            .expect_err("corrupt legacy record must fail closed");
        assert_ne!(err.code(), "");
        assert!(bad_lomo.join("bad.rec").exists());
    }

    #[test]
    fn completed_legacy_import_retries_cleanup_without_reading_deleted_objects() {
        let dir = TempDir::new().expect("tempdir");
        let lomo_root = dir.path().join(".lomo");
        let (_map, active_id, _purged_id, _pruned_id) = seed_legacy_tree(dir.path());
        let mut store = ControlStore::open(dir.path()).expect("open control");
        let first = store
            .import_legacy_lomo_dir(&lomo_root, 2)
            .expect("initial import");
        assert_eq!(first.history_revisions_imported, 2);

        // Simulate cleanup interrupted after legacy objects were deleted while a head pointer stayed.
        let layout = WorkspaceLayout::for_workspace_with_layout(dir.path(), LomoLayoutVersion::V2);
        std::fs::create_dir_all(layout.history.join("heads")).expect("heads dir");
        std::fs::write(
            layout
                .history
                .join("heads")
                .join(format!("{}.rec", active_id.as_str())),
            b"corrupt-or-dangling-head-never-redecoded-after-commit",
        )
        .expect("dangling head");

        let mut reopened = ControlStore::open(dir.path()).expect("reopen");
        assert!(reopened.legacy_import_completed().expect("completed flag"));
        let second = reopened
            .import_legacy_lomo_dir(&lomo_root, 2)
            .expect("retry cleanup without re-reading deleted objects");
        assert_eq!(second.history_revisions_imported, 0);
        assert!(!layout.history.exists());
        assert_eq!(
            reopened
                .list_history_revisions(active_id.as_str())
                .expect("db history intact")
                .len(),
            2
        );
    }

    #[test]
    fn legacy_history_import_preserves_original_generation_and_walks_bounded_tail() {
        let dir = TempDir::new().expect("tempdir");
        let lomo_root = dir.path().join(".lomo");
        let layout = WorkspaceLayout::for_workspace_with_layout(dir.path(), LomoLayoutVersion::V2);
        std::fs::create_dir_all(layout.history.join("heads")).expect("heads");
        std::fs::create_dir_all(layout.history.join("objects")).expect("objs");

        let memo_id = MemoId::parse("cccccccccccccccccccccccccccccccc").expect("memo_id");
        let mut chain = Vec::new();
        for generation in 1..=25_u64 {
            let body = format!("revision body {generation}");
            let fp = SourceFingerprint::of_bytes(body.as_bytes())
                .as_str()
                .to_owned();
            let parents: Vec<HistoryRevisionV2> = chain
                .last()
                .cloned()
                .map_or_else(Vec::new, |prev| vec![prev]);
            let rev = HistoryRevisionV2::create(
                memo_id.as_str(),
                &parents,
                body,
                &fp,
                "",
                1_700_000_000_000 + i64::try_from(generation).expect("i64"),
            )
            .expect("create rev");
            write_history_revision(&layout, &rev).expect("write rev");
            chain.push(rev);
        }
        // Corrupt revision #1..#5 objects on disk: bounded tail walk must stop at #6 and never read #1..#5.
        for old in chain.iter().take(5) {
            std::fs::write(
                layout
                    .history
                    .join("objects")
                    .join(format!("{}.rec", old.revision_id.as_str())),
                b"corrupted-beyond-retention-horizon",
            )
            .expect("corrupt old object");
        }
        let head_rev = chain.last().expect("rev 25");
        write_history_head(
            &layout,
            &HistoryHead {
                memo_id: memo_id.as_str().to_owned(),
                head_revision_id: head_rev.revision_id.clone(),
            },
        )
        .expect("head");

        let mut store = ControlStore::open(dir.path()).expect("open");
        let summary = store
            .import_legacy_lomo_dir(&lomo_root, 4)
            .expect("bounded import");
        assert_eq!(summary.history_revisions_imported, 20);

        let retained = store
            .list_history_revisions(memo_id.as_str())
            .expect("list retained");
        assert_eq!(retained.len(), MAX_HISTORY_REVISIONS_PER_MEMO);
        assert_eq!(retained.first().expect("newest").revision_seq, 25);
        assert_eq!(retained.last().expect("oldest retained").revision_seq, 6);
        assert!(retained.last().expect("oldest retained").is_keyframe);

        let fp26 = SourceFingerprint::of_bytes(b"revision body 26")
            .as_str()
            .to_owned();
        let next = store
            .append_history_revision(&AppendHistoryInput {
                memo_id: memo_id.as_str(),
                revision_seq: None,
                revision_id: None,
                parent_id: None,
                created_at_ms: 1_700_000_000_026,
                updated_at_ms: 1_700_000_000_026,
                source_path: "2026/02/03.md",
                content: "revision body 26",
                content_fingerprint: &fp26,
                pruned_at_ms: 1_700_000_000_026,
            })
            .expect("append rev 26");
        assert_eq!(next.revision_seq, 26);
    }
}
