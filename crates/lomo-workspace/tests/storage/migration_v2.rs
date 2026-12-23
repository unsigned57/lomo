#[cfg(test)]
mod tests {
    use crate::result_failure::ResultFailureTestExt;
    use crate::result_success::ResultTestExt;
    use lomo_core::ErrorCategory;
    use lomo_workspace::{
        HistoryHead, LomoLayoutVersion, LomoPayload, LomoRecordKind, StateHead, StateRevisionV2,
        WorkspaceLayout, history_head_path, migrate_history_state_v1_to_v2, read_history_revision,
        read_record, state_head_path, state_revision_path, write_record_atomic,
    };
    use std::{fs, path::Path};
    use tempfile::tempdir;

    const JOURNAL: &[u8] = b"- 08:23 first\n- 10:00 revised\n";
    const PHOTO: &[u8] = &[0, 0xff, 0, 0x7f];

    fn legacy_library(root: &Path) -> WorkspaceLayout {
        let old = WorkspaceLayout::for_workspace_with_layout(root, LomoLayoutVersion::V1);
        old.ensure_layout().test_ok("v1 library");
        fs::write(root.join("2026_09_12.md"), JOURNAL).test_ok("note");
        fs::create_dir_all(root.join("2026/media")).test_ok("year");
        fs::write(root.join("2026/media/photo.bin"), PHOTO).test_ok("photo");
        for (revision, content) in [(2, "revised"), (1, "first")] {
            let id = format!("memo-a-r{revision}");
            let record = LomoPayload {
                kind: LomoRecordKind::History,
                record_id: id.clone(),
                body_json: serde_json::json!({
                    "memo_id":"memo-a", "revision":revision, "content":content, "file_fingerprint":"fp"
                }).to_string(),
            };
            write_record_atomic(&old.history.join(format!("{id}.rec")), &record).test_ok("history");
        }
        write_record_atomic(
            &old.state.join("memo-a.rec"),
            &LomoPayload {
                kind: LomoRecordKind::State,
                record_id: "memo-a".to_owned(),
                body_json:
                    r#"{"memo_id":"memo-a","pinned":true,"pinned_at_ms":194,"trashed":false}"#
                        .to_owned(),
            },
        )
        .test_ok("pin");
        old
    }

    fn assert_documents(root: &Path) {
        assert_eq!(
            fs::read(root.join("2026_09_12.md")).test_ok("note"),
            JOURNAL
        );
        assert_eq!(
            fs::read(root.join("2026/media/photo.bin")).test_ok("photo"),
            PHOTO
        );
    }

    fn assert_migrated(root: &Path) {
        assert_documents(root);
        let paths = WorkspaceLayout::for_workspace(root).test_ok("workspace layout");
        assert_eq!(paths.layout, LomoLayoutVersion::V2);
        let record = read_record(&history_head_path(&paths, "memo-a")).test_ok("history head");
        let head: HistoryHead = serde_json::from_str(&record.payload.body_json).test_ok("head");
        let latest = read_history_revision(&paths, &head.head_revision_id).test_ok("latest");
        assert_eq!(latest.content, "revised");
        let [parent] = latest.parent_ids.as_slice() else {
            panic!("a single prior revision")
        };
        let prior = read_history_revision(&paths, parent).test_ok("prior");
        assert_eq!(prior.content, "first");
        assert_eq!(prior.parent_ids, []);
        let record = read_record(&state_head_path(&paths, "memo-a")).test_ok("pin head");
        let head: StateHead = serde_json::from_str(&record.payload.body_json).test_ok("state head");
        let state =
            read_record(&state_revision_path(&paths, &head.head_revision_id)).test_ok("pin");
        let state: StateRevisionV2 =
            serde_json::from_str(&state.payload.body_json).test_ok("state");
        assert!(state.pinned && !state.trashed);
        assert_eq!(state.pinned_at_ms, Some(194));
    }

    #[test]
    fn migration_preserves_both_revisions_pin_time_and_user_files_across_reopen() {
        let dir = tempdir().test_ok("library");
        let old = legacy_library(dir.path());
        let first = migrate_history_state_v1_to_v2(dir.path()).test_ok("migrate");
        assert_eq!(
            (
                first.history_revisions_written,
                first.state_revisions_written,
                first.memo_heads
            ),
            (2, 1, 2)
        );
        assert_migrated(dir.path());
        // A process can exit after publication but before retiring the old tree.
        fs::rename(old.history.with_extension("v1-retired"), &old.history)
            .test_ok("interrupted cleanup");
        fs::write(old.history.join("stale.rec"), b"obsolete").test_ok("old data");
        let again = migrate_history_state_v1_to_v2(dir.path()).test_ok("resume");
        assert_eq!(again.history_revisions_written, 0);
        assert!(!old.history.exists());
        assert_migrated(dir.path());
    }

    #[test]
    fn history_uses_the_original_time_and_never_links_to_another_memo() {
        let dir = tempdir().test_ok("library");
        let root = dir.path();
        let old = legacy_library(root);
        let record = LomoPayload {
            kind: LomoRecordKind::History,
            record_id: "memo-b-r1".to_owned(),
            body_json: serde_json::json!({
                "memo_id":"memo-b", "revision":1, "content":"another note",
                "file_fingerprint":"second", "created_at_ms":1_760_000_123_456_i64
            })
            .to_string(),
        };
        write_record_atomic(&old.history.join("memo-b-r1.rec"), &record).test_ok("history");
        migrate_history_state_v1_to_v2(root).test_ok("migrate");
        assert_migrated(root);
        let paths = WorkspaceLayout::for_workspace(root).test_ok("workspace layout");
        let record = read_record(&history_head_path(&paths, "memo-b")).test_ok("second head");
        let head: HistoryHead = serde_json::from_str(&record.payload.body_json).test_ok("head");
        let latest = read_history_revision(&paths, &head.head_revision_id).test_ok("latest");
        assert_eq!(latest.content, "another note");
        assert_eq!(latest.parent_ids, []);
        assert_eq!(latest.created_at_ms, 1_760_000_123_456);
    }

    #[test]
    fn an_empty_initialized_layout_can_receive_the_legacy_library() {
        let dir = tempdir().test_ok("library");
        let root = dir.path();
        legacy_library(root);
        WorkspaceLayout::for_workspace_with_layout(root, LomoLayoutVersion::V2)
            .ensure_layout()
            .test_ok("empty layout");
        migrate_history_state_v1_to_v2(root).test_ok("migrate");
        assert_migrated(root);
    }

    #[test]
    fn interrupted_conversion_keeps_v1_authoritative_and_can_be_retried() {
        let dir = tempdir().test_ok("library");
        let root = dir.path();
        let old = legacy_library(root);
        let original = fs::read(old.history.join("memo-a-r2.rec")).test_ok("v1");
        let next = WorkspaceLayout::for_workspace_with_layout(root, LomoLayoutVersion::V2);
        // A real filesystem failure publishing the state tree after staging.
        fs::write(&next.state, b"occupied").test_ok("obstruction");
        migrate_history_state_v1_to_v2(root).test_err("cannot publish");
        assert_eq!(
            WorkspaceLayout::for_workspace(root)
                .test_ok("workspace layout")
                .layout,
            LomoLayoutVersion::V1
        );
        assert_eq!(
            fs::read(old.history.join("memo-a-r2.rec")).test_ok("v1"),
            original
        );
        assert_documents(root);
        fs::remove_file(next.state).test_ok("allow publication");
        migrate_history_state_v1_to_v2(root).test_ok("retry");
        assert_migrated(root);
    }

    #[test]
    fn a_missing_or_corrupt_layout_head_never_discards_published_history() {
        for missing in [false, true] {
            let dir = tempdir().test_ok("library");
            let root = dir.path();
            let old = legacy_library(root);
            migrate_history_state_v1_to_v2(root).test_ok("migrate");
            let head = fs::read(&old.layout_head).test_ok("original layout");
            if missing {
                fs::remove_file(&old.layout_head).test_ok("lost authority");
            } else {
                fs::write(&old.layout_head, b"truncated").test_ok("damage");
            }
            let result = migrate_history_state_v1_to_v2(root);
            let evidence = fs::read(&old.layout_head);
            fs::write(&old.layout_head, head).test_ok("restore head");
            assert_migrated(root);
            result.test_err("existing records need an authoritative layout");
            if missing {
                assert_eq!(
                    evidence.test_err("the absent head was recreated").kind(),
                    std::io::ErrorKind::NotFound
                );
            } else {
                assert_eq!(evidence.test_ok("damaged head retained"), b"truncated");
            }
        }
    }

    #[test]
    fn neither_an_unrelated_record_nor_a_future_layout_can_retire_current_history() {
        for (id, body, expected) in [
            ("another", r#"{"layout":"v2"}"#, "invalid_workspace_layout"),
            (
                "layout",
                r#"{"layout":"v2","future":true}"#,
                "unsupported_workspace_layout",
            ),
        ] {
            let dir = tempdir().test_ok("library");
            let root = dir.path();
            let old = legacy_library(root);
            let path = old.history.join("memo-a-r2.rec");
            let original = fs::read(&path).test_ok("v1");
            write_record_atomic(
                &old.layout_head,
                &LomoPayload {
                    kind: LomoRecordKind::LayoutHead,
                    record_id: id.to_owned(),
                    body_json: body.to_owned(),
                },
            )
            .test_ok("foreign marker");
            assert_eq!(
                migrate_history_state_v1_to_v2(root)
                    .test_err("refuse")
                    .code(),
                expected
            );
            assert_eq!(fs::read(path).test_ok("v1 retained"), original);
        }
    }

    #[test]
    fn corrupt_legacy_history_cannot_publish_a_partial_generation() {
        let dir = tempdir().test_ok("library");
        let old = legacy_library(dir.path());
        write_record_atomic(
            &old.history.join("bad.rec"),
            &LomoPayload {
                kind: LomoRecordKind::History,
                record_id: "bad".to_owned(),
                body_json: "{}".to_owned(),
            },
        )
        .test_ok("invalid legacy record");
        let error = migrate_history_state_v1_to_v2(dir.path()).test_err("reject");
        assert_eq!(error.category(), ErrorCategory::Corruption);
        assert_eq!(error.code(), "migration_v1_history_payload_invalid");
        assert_eq!(
            WorkspaceLayout::for_workspace(dir.path())
                .test_ok("workspace layout")
                .layout,
            LomoLayoutVersion::V1
        );
        assert!(old.history.join("bad.rec").is_file());
        assert_documents(dir.path());
        fs::remove_file(old.history.join("bad.rec")).test_ok("remove invalid record");
        migrate_history_state_v1_to_v2(dir.path()).test_ok("retry");
        assert_migrated(dir.path());
    }
}
