#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use crate::support::{content_change, scan_page, state_change};
    use lomo_store::{
        SafProjectionMutation, SafProjectionMutationKind, ScannedMemoProjection, Store,
        StoreReader, database_path, fingerprint_content,
    };
    use tempfile::tempdir;

    fn projection(
        memo_id: &str,
        source_path: &str,
        body: &str,
        attachments: &[&str],
    ) -> ScannedMemoProjection {
        ScannedMemoProjection {
            memo_id: memo_id.to_owned(),
            source_path: source_path.to_owned(),
            time_part: "09:30:00".to_owned(),
            file_fingerprint: fingerprint_content(body),
            chronology_epoch_ms: 1_754_300_000_000,
            body: body.to_owned(),
            tags: Vec::new(),
            attachment_paths: attachments.iter().map(|path| (*path).to_owned()).collect(),
            has_todo: false,
            has_url: false,
            reminders: Vec::new(),
        }
    }

    #[test]
    fn projected_refs_cover_all_types_and_owner_trash_state() {
        let root = tempdir().expect("projection root");
        let live = projection(
            "2026-08-04_09:30:00_0",
            "2026-08-04.md",
            "live body",
            &["media/img/a.png", "media/voice/a.m4a"],
        );
        let doomed = projection(
            "2026-08-04_10:30:00_1",
            "2026-08-04.md",
            "trashed body",
            &["media/img/b.png"],
        );
        scan_page(root.path(), &[live.clone(), doomed.clone()]).expect("seed projection");
        let mut store = Store::open_projection(root.path()).expect("open projection");
        store
            .publish_document(&state_change(SafProjectionMutation {
                operation_id: "trash-b".to_owned(),
                kind: SafProjectionMutationKind::Delete,
                memo_id: doomed.memo_id.clone(),
                expected_revision: 1,
                expected_fingerprint: Some(doomed.file_fingerprint.clone()),
                projection: Some(doomed.clone()),
                trashed_at_ms: Some(1_754_300_100_000),
                batch_targets: Vec::new(),
            }))
            .expect("trash publication");

        let reader = StoreReader::open(root.path()).expect("reader");
        let refs = reader.list_projected_attachment_refs().expect("ref scan");

        assert_eq!(refs.len(), 3);
        let audio = refs
            .iter()
            .find(|item| item.relative_path == "media/voice/a.m4a")
            .expect("audio ref survives projection");
        assert_eq!(audio.memo_id, live.memo_id);
        assert!(!audio.is_trashed);
        let trashed = refs
            .iter()
            .find(|item| item.memo_id == doomed.memo_id)
            .expect("trashed memo keeps its refs");
        assert_eq!(trashed.relative_path, "media/img/b.png");
        assert!(trashed.is_trashed);
    }

    #[test]
    fn history_bodies_stay_inside_the_retention_window() {
        let root = tempdir().expect("projection root");
        let memo = projection("2026-08-04_09:30:00_0", "2026-08-04.md", "rev1", &[]);
        scan_page(root.path(), std::slice::from_ref(&memo)).expect("seed projection");
        let mut store = Store::open_projection(root.path()).expect("open projection");
        for (index, revision) in (2_u64..=4).enumerate() {
            let updated = projection(
                &memo.memo_id,
                &memo.source_path,
                &format!("rev{revision}"),
                &[],
            );
            store
                .publish_document(&content_change(
                    &format!("update-{index}"),
                    SafProjectionMutationKind::Update,
                    revision,
                    Some(fingerprint_content(&format!("rev{}", revision - 1))),
                    updated,
                ))
                .expect("update publication");
        }

        let reader = StoreReader::open(root.path()).expect("reader");
        let bodies = reader
            .list_history_revision_bodies(2)
            .expect("windowed bodies");

        let revisions: Vec<u64> = bodies.iter().map(|item| item.revision).collect();
        assert_eq!(revisions, vec![4, 3]);
        assert!(bodies.iter().all(|item| item.memo_id == memo.memo_id));
        let contents: Vec<&str> = bodies.iter().map(|item| item.content.as_str()).collect();
        assert_eq!(contents, vec!["rev4", "rev3"]);
    }

    #[test]
    fn missing_in_window_body_is_corruption_not_an_empty_set() {
        let root = tempdir().expect("projection root");
        let memo = projection("2026-08-04_09:30:00_0", "2026-08-04.md", "rev1", &[]);
        scan_page(root.path(), std::slice::from_ref(&memo)).expect("seed projection");
        let mut store = Store::open_projection(root.path()).expect("open projection");
        let updated = projection(&memo.memo_id, &memo.source_path, "rev2", &[]);
        store
            .publish_document(&content_change(
                "update-0",
                SafProjectionMutationKind::Update,
                2,
                Some(memo.file_fingerprint),
                updated,
            ))
            .expect("update publication");
        drop(store);

        // A pre-backfill projection leaves an in-window revision without a body.
        let connection = rusqlite::Connection::open(database_path(root.path()))
            .expect("raw projection connection");
        connection
            .execute(
                "UPDATE revision_index SET content = NULL WHERE revision = 2",
                [],
            )
            .expect("inject missing body");
        drop(connection);

        let reader = StoreReader::open(root.path()).expect("reader");
        let error = reader
            .list_history_revision_bodies(5)
            .expect_err("missing in-window body must fail closed");
        assert_eq!(error.code(), "history_revision_body_missing");
    }

    #[test]
    fn zero_retention_window_is_rejected() {
        let root = tempdir().expect("projection root");
        let memo = projection("2026-08-04_09:30:00_0", "2026-08-04.md", "rev1", &[]);
        scan_page(root.path(), std::slice::from_ref(&memo)).expect("seed projection");

        let reader = StoreReader::open(root.path()).expect("reader");
        let error = reader
            .list_history_revision_bodies(0)
            .expect_err("zero window must be rejected");
        assert_eq!(error.code(), "invalid_history_retention");
    }
}
