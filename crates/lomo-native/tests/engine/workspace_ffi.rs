#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract/harness tests fail closed with panics on missing facts"
)]
mod tests {
    use crate::option_success::OptionTestExt;
    use crate::result_failure::ResultFailureTestExt;
    use crate::result_success::ResultTestExt;
    use lomo_native::{
        EngineConfig, LomoEngine, RenderNodeKind, RenderRequest, attachment_classification_limits,
        attachment_media_class, classify_attachment_names,
    };
    use std::fs;
    use tempfile::tempdir;

    #[test]
    fn render_markdown_is_conversion_only_and_projects_tags() {
        let temporary = tempdir().test_ok("temp");
        let control = temporary.path().join("control");
        let exchange = temporary.path().join("exchange");
        fs::create_dir_all(&control).test_ok("control");
        fs::create_dir_all(&exchange).test_ok("exchange");
        let engine = LomoEngine::open(EngineConfig {
            control_root: control.display().to_string(),
            exchange_root: exchange.display().to_string(),
            workspace: None,
            bootstrap_deadline_millis: 30_000,
        })
        .test_ok("open");
        let document = engine
            .render_markdown(RenderRequest {
                content: "hello #tag and more".to_owned(),
                schema_version: 1,
            })
            .test_ok("render");
        assert_eq!(document.schema_version, 1);
        assert!(document.plain_text.contains("hello"));
        assert!(document.tag_names.iter().any(|tag| tag == "tag"));
        assert!(document.node_count > 0);
        let tag = document
            .nodes
            .iter()
            .find(|node| matches!(node.kind, RenderNodeKind::Tag))
            .test_ok("typed tag node");
        assert_eq!(tag.text.as_deref(), Some("tag"));
        assert!(tag.source_end > tag.source_start);
    }

    #[test]
    fn attachment_names_classify_in_request_order_like_the_single_name_entry() {
        let names = [
            "images/z.png",
            "voice/memo.m4a",
            "媒体/片段.mp4",
            "notes/readme.txt",
            "IMAGES/UPPER.JPG",
            "no-extension",
            "https://example.com/remote.webp",
        ];
        let batch =
            classify_attachment_names(names.iter().map(|name| (*name).to_owned()).collect())
                .test_ok("classify batch");
        assert_eq!(
            format!("{batch:?}"),
            "[Image, Audio, Video, File, Image, File, Image]"
        );
        let singles: Vec<_> = names
            .iter()
            .map(|name| attachment_media_class((*name).to_owned()))
            .collect();
        assert_eq!(format!("{batch:?}"), format!("{singles:?}"));
        assert!(
            classify_attachment_names(Vec::new())
                .test_ok("empty batch")
                .is_empty()
        );
    }

    #[test]
    fn attachment_classification_rejects_batches_over_the_published_limits() {
        let limits = attachment_classification_limits();
        let max_names = usize::try_from(limits.max_names).expect("name limit fits usize");
        let max_bytes = usize::try_from(limits.max_utf8_bytes).expect("byte limit fits usize");

        let full = vec!["a.png".to_owned(); max_names];
        assert_eq!(
            classify_attachment_names(full.clone())
                .test_ok("batch at the name limit")
                .len(),
            max_names
        );
        let mut over_count = full;
        over_count.push("b.png".to_owned());
        let error = classify_attachment_names(over_count).test_err("batch over the name limit");
        assert_eq!(error.category(), "resource_limit");
        assert_eq!(error.code(), "attachment_classification_too_many_names");

        // Multi-byte names are budgeted by encoded bytes, not characters.
        let wide = "图".repeat(max_bytes / "图".len());
        let padding = "x".repeat(max_bytes - wide.len());
        assert_eq!(
            classify_attachment_names(vec![wide.clone(), padding.clone()])
                .test_ok("batch at the byte limit")
                .len(),
            2
        );
        let error = classify_attachment_names(vec![wide, padding, "y".to_owned()])
            .test_err("batch over the byte limit");
        assert_eq!(error.category(), "resource_limit");
        assert_eq!(error.code(), "attachment_classification_names_too_large");
    }
}
