#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing durable facts"
)]
mod tests {
    use std::fs::{self, File};
    use std::time::SystemTime;

    use lomo_store::Store;
    use lomo_workspace::{
        LomoLayoutVersion, LomoPayload, LomoRecordKind, WorkspaceLayout, write_record_atomic,
    };
    use tempfile::tempdir;

    #[test]
    fn opening_a_projection_only_retires_expired_committed_operation_records() {
        let dir = tempdir().expect("workspace");
        let layout = WorkspaceLayout::for_workspace_with_layout(dir.path(), LomoLayoutVersion::V1);
        let mut kept = Vec::new();
        for (id, status, kind, age) in [
            ("complete", "committed", LomoRecordKind::Operation, true),
            ("recent", "committed", LomoRecordKind::Operation, false),
            (
                "incomplete",
                "intent_appended",
                LomoRecordKind::Operation,
                true,
            ),
            (
                "partial",
                "projection_committed",
                LomoRecordKind::Operation,
                true,
            ),
            ("future", "unknown_status", LomoRecordKind::Operation, true),
            ("unrelated", "committed", LomoRecordKind::History, true),
            ("mismatch", "committed", LomoRecordKind::Operation, true),
            ("invalid", "committed", LomoRecordKind::Operation, true),
            ("damaged", "committed", LomoRecordKind::Operation, true),
        ] {
            let path = layout.operations.join(format!("{id}.rec"));
            let body = serde_json::json!({
                "operation_id": if id == "mismatch" { "different" } else { id },
                "command":"pin", "memo_id":"journal-memo",
                "expected_revision":1, "tags":[], "pin":true, "status":status,
                "content_revision_after":1, "file_fingerprint_after":"fp"
            });
            let payload = LomoPayload {
                kind,
                record_id: id.to_owned(),
                body_json: if id == "invalid" {
                    "{}".to_owned()
                } else {
                    body.to_string()
                },
            };
            write_record_atomic(&path, &payload).expect("old journal record");
            if id == "damaged" {
                fs::write(&path, b"partial data").expect("broken frame");
            }
            if age {
                File::open(&path)
                    .expect("record")
                    .set_modified(SystemTime::UNIX_EPOCH)
                    .expect("age record");
            }
            if id != "complete" {
                kept.push((id, fs::read(&path).expect("original bytes"), path));
            }
        }

        let _store = Store::open_projection(dir.path()).expect("open projection");

        assert!(!layout.operations.join("complete.rec").exists());
        for (id, original, path) in kept {
            assert_eq!(fs::read(path).expect(id), original, "{id}");
        }
    }
}
