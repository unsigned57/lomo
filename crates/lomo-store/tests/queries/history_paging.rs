#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use crate::support::publish_pin;
    use lomo_store::{
        SafProjectionRebuild, ScannedHistoryProjection, ScannedMemoProjection, Store, StoreReader,
        fingerprint_content,
    };
    use tempfile::tempdir;

    const MEMO: &str = "2026-08-04_09:30:00_0";
    const OTHER: &str = "2026-08-05_09:30:00_1";

    fn seed_library(root: &std::path::Path, second_head: &str) {
        let mut scan = SafProjectionRebuild::begin(root).expect("begin scan");
        let memos = [MEMO, OTHER].map(|id| ScannedMemoProjection {
            memo_id: id.to_owned(),
            source_path: format!("memos/{id}.md"),
            time_part: "09:30:00".to_owned(),
            file_fingerprint: fingerprint_content(id),
            chronology_epoch_ms: 1_754_300_000_000,
            body: id.to_owned(),
            tags: Vec::new(),
            attachment_paths: Vec::new(),
            has_todo: false,
            has_url: false,
            reminders: Vec::new(),
        });
        scan.append_page(&memos).expect("memo scan");
        let revisions = [
            (MEMO, 5, "rec-5a"),
            (MEMO, 5, second_head),
            (MEMO, 4, "rec-4"),
            (MEMO, 2, "rec-2"),
            (MEMO, 1, "rec-1"),
            (OTHER, 9, "other-rec"),
        ]
        .map(|(id, revision, record_id)| ScannedHistoryProjection {
            memo_id: id.to_owned(),
            revision,
            record_id: record_id.to_owned(),
            created_at_ms: 1_754_300_000_000,
            content: format!("body of {record_id}"),
            file_fingerprint: fingerprint_content(record_id),
        });
        scan.append_history_page(&revisions).expect("history scan");
        scan.finish().expect("publish history");
    }

    #[test]
    fn history_pages_preserve_ties_and_gaps_without_duplicate_records() {
        let root = tempdir().expect("projection root");
        seed_library(root.path(), "rec-5b");
        let reader = StoreReader::open(root.path()).expect("reader");
        for page_size in [1, 2, 3, 5, 10] {
            let mut cursor = None;
            let mut ids = Vec::new();
            loop {
                let page = reader
                    .list_memo_history(MEMO, cursor.as_deref(), page_size)
                    .expect("history");
                assert_ne!(page.items, []);
                assert!(page.items.len() <= page_size);
                ids.extend(page.items.into_iter().map(|item| item.record_id));
                assert!(ids.len() <= 5, "history repeated rows");
                cursor = page.next_cursor;
                if cursor.is_none() {
                    break;
                }
            }
            assert_eq!(ids, ["rec-5a", "rec-5b", "rec-4", "rec-2", "rec-1"]);
        }
    }

    #[test]
    fn history_cursor_fails_closed_after_a_newer_commit() {
        let root = tempdir().expect("projection root");
        seed_library(root.path(), "rec-5b");
        let reader = StoreReader::open(root.path()).expect("reader");
        let first = reader.list_memo_history(MEMO, None, 2).expect("first page");
        let cursor = first.next_cursor.expect("more history remains");

        let mut store = Store::open_projection(root.path()).expect("store");
        publish_pin(&mut store, MEMO, "pin-before-page-2");

        let error = reader
            .list_memo_history(MEMO, Some(&cursor), 2)
            .expect_err("a cursor minted under an older revision must not re-page");
        assert_eq!(error.code(), "stale_cursor");
    }

    #[test]
    fn history_cursor_is_bound_to_its_own_memo() {
        let root = tempdir().expect("projection root");
        seed_library(root.path(), "rec-5b");
        let reader = StoreReader::open(root.path()).expect("reader");
        let first = reader.list_memo_history(MEMO, None, 2).expect("first page");
        let cursor = first.next_cursor.expect("more history remains");

        let error = reader
            .list_memo_history(OTHER, Some(&cursor), 2)
            .expect_err("a cursor minted for one memo must not page another");
        assert_eq!(error.code(), "invalid_history_cursor");
    }

    #[test]
    fn history_cursor_rejects_malformed_and_legacy_offset_forms() {
        let root = tempdir().expect("projection root");
        seed_library(root.path(), "rec-5b");
        let reader = StoreReader::open(root.path()).expect("reader");

        for cursor in ["not-json", "2", ""] {
            let error = reader
                .list_memo_history(MEMO, Some(cursor), 2)
                .expect_err("malformed or legacy offset cursors must fail closed");
            assert_eq!(error.code(), "invalid_history_cursor", "cursor: {cursor}");
        }
    }

    #[test]
    fn history_cursor_rejects_a_bound_row_that_is_not_visible() {
        let root = tempdir().expect("projection root");
        seed_library(root.path(), "rec-5b");
        let other = tempdir().expect("other library");
        seed_library(other.path(), "rec-5c");
        let cursor = StoreReader::open(root.path())
            .expect("reader")
            .list_memo_history(MEMO, None, 2)
            .expect("first page")
            .next_cursor
            .expect("more");
        let error = StoreReader::open(other.path())
            .expect("other reader")
            .list_memo_history(MEMO, Some(&cursor), 2)
            .expect_err("a cursor for a missing bound must not restart the listing");
        assert_eq!(error.code(), "invalid_history_cursor");
    }
}
