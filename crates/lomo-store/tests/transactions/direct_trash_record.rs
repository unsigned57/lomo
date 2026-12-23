#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing durable facts"
)]
mod tests {
    use std::fs;

    use lomo_store::{Store, fingerprint_content, project_reminder_references};
    use lomo_workspace::{
        TrashRecordCreate, TrashRecordV1, encode_trash_record, trash_record_relative_path,
    };
    use tempfile::tempdir;

    const MEMO_ID: &str = "2026_09_04_12:00:00_0";
    const BODY: &str = "# work\n\n@2026-09-04-13:00x2";

    #[test]
    fn rebuild_indexes_seeded_workspace_trash_marker() {
        let root = tempdir().expect("workspace root");
        let reminders = project_reminder_references(BODY, MEMO_ID).expect("reminders");
        let record = TrashRecordV1::try_new(TrashRecordCreate {
            memo_id: MEMO_ID.to_owned(),
            source_path: format!("memos/{MEMO_ID}.md"),
            time_part: lomo_workspace::MemoIdentity::parse(MEMO_ID)
                .expect("seed identity")
                .time_part()
                .to_owned(),
            source_fingerprint: fingerprint_content(BODY),
            chronology_epoch_ms: 1_756_976_400_000,
            trashed_at_ms: 1_756_980_000_000,
            body: BODY.to_owned(),
            tags: vec!["work".to_owned()],
            attachments: Vec::new(),
            reminders,
            has_todo: false,
            has_url: false,
        })
        .expect("trash record");
        let relative = trash_record_relative_path(MEMO_ID, &format!("memos/{MEMO_ID}.md"))
            .expect("record path");
        let marker = root.path().join(relative.as_str());
        if let Some(parent) = marker.parent() {
            fs::create_dir_all(parent).expect("trash dir");
        }
        fs::write(&marker, encode_trash_record(&record).expect("encode")).expect("write marker");

        lomo_store::run_rebuild(root.path(), 4).expect("rebuild from marker");
        let rebuilt = Store::open(root.path()).expect("reopen rebuilt store");
        let summary = rebuilt
            .get_memo_projection(MEMO_ID)
            .expect("projection")
            .expect("marker memo");
        assert!(summary.is_trashed);
        assert_eq!(summary.file_fingerprint, fingerprint_content(BODY));
        assert!(
            marker.is_file(),
            "rebuild must not consume the durable trash record"
        );
    }
}
