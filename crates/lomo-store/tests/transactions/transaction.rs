#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use lomo_core::ErrorCategory;
    use lomo_media::{MediaSource, PromotePlan, stage_media, suggest_human_relative_path};
    use lomo_store::{Store, select_pending_promotes};
    use lomo_workspace::write_layout_head_v2;
    use tempfile::tempdir;

    const PNG_1X1: &[u8] = &[
        0x89, b'P', b'N', b'G', b'\r', b'\n', 0x1a, b'\n', 0x00, 0x00, 0x00, 0x0d, b'I', b'H',
        b'D', b'R', 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02, 0x00, 0x00, 0x00,
        0x90, 0x77, 0x53, 0xde, 0x00, 0x00, 0x00, 0x0c, b'I', b'D', b'A', b'T', 0x08, 0xd7, 0x63,
        0xf8, 0xcf, 0xc0, 0x00, 0x00, 0x03, 0x01, 0x01, 0x00, 0x18, 0xdd, 0x8d, 0xb4, 0x00, 0x00,
        0x00, 0x00, b'I', b'E', b'N', b'D', 0xae, 0x42, 0x60, 0x82,
    ];

    #[test]
    fn rust_selects_only_body_referenced_staged_media() {
        let dir = tempdir().expect("tempdir");
        let root = dir.path();
        let first_source = root.join("unused.png");
        let second_source = root.join("used.png");
        std::fs::write(&first_source, PNG_1X1).expect("write first");
        let mut second_bytes = PNG_1X1.to_vec();
        second_bytes.push(1);
        std::fs::write(&second_source, &second_bytes).expect("write second");
        let first = stage_media(
            root,
            MediaSource::DirectPath { path: first_source },
            "unused.png",
        )
        .expect("stage first");
        let second = stage_media(
            root,
            MediaSource::DirectPath {
                path: second_source,
            },
            "used.png",
        )
        .expect("stage second");
        let first_path = suggest_human_relative_path("unused", first.mime).expect("first path");
        let second_path = suggest_human_relative_path("used", second.mime).expect("second path");
        let candidates = vec![
            PromotePlan {
                operation_id: "op-select-media".into(),
                staged: first,
                final_relative_path: first_path.clone(),
            },
            PromotePlan {
                operation_id: "op-select-media".into(),
                staged: second,
                final_relative_path: second_path.clone(),
            },
        ];
        let body = format!(
            "```md\n![example]({})\n```\n\n![used]({})",
            first_path.as_str(),
            second_path.as_str()
        );
        let selected = select_pending_promotes(&body, &candidates).expect("select");
        assert_eq!(selected.len(), 1);
        assert_eq!(
            selected
                .first()
                .map(|plan| plan.final_relative_path.clone()),
            Some(second_path),
        );
    }

    #[test]
    fn a_damaged_version_marker_cannot_unlock_a_legacy_writer() {
        let dir = tempdir().expect("tempdir");
        write_layout_head_v2(dir.path()).expect("v2");
        let marker = dir
            .path()
            .join(lomo_workspace::layout::relative::LAYOUT_HEAD);
        std::fs::write(&marker, b"torn write").expect("damaged marker");
        let Err(error) = Store::open(dir.path()) else {
            panic!("a broken marker cannot authorize writing the old format");
        };
        assert_eq!(error.code(), "lomo_record_truncated");
        assert_eq!(
            std::fs::read(marker).expect("original bytes"),
            b"torn write"
        );
    }

    #[test]
    fn a_v2_workspace_cannot_be_opened_by_the_legacy_writer() {
        let dir = tempdir().expect("tempdir");
        write_layout_head_v2(dir.path()).expect("layout head v2");

        let open_err = match Store::open(dir.path()) {
            Ok(_store) => panic!("open must refuse layout V2"),
            Err(error) => error,
        };
        assert_eq!(open_err.code(), "layout_v2_requires_v2_writers");
        assert_eq!(open_err.category(), ErrorCategory::Validation);
    }
}
