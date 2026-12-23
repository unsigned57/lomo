#[cfg(test)]
#[path = "support/result_failure.rs"]
mod result_failure;
#[cfg(test)]
#[path = "support/result_success.rs"]
mod result_success;

#[cfg(test)]
mod tests {
    use super::result_failure::ResultFailureTestExt;
    use super::result_success::ResultTestExt;
    use std::fs;
    use std::path::{Path, PathBuf};

    use lomo_core::ErrorCategory;
    use lomo_workspace::{
        ByteSpan, MAX_INLINE_RENDER_UTF8_BYTES, MAX_RENDER_DOCUMENT_NODES,
        MAX_SEMANTIC_NESTING_DEPTH, RENDER_DOCUMENT_SCHEMA_V1, RenderBlock, RenderDocumentV1,
        RenderInline, ResourceBudget, SemanticFactKind, SourceBytes, TableAlignment,
        parse_workspace_document, render_markdown,
    };
    use serde::Deserialize;
    use sha2::{Digest, Sha256};

    #[test]
    fn generated_alias_is_a_short_phrase_while_a_quote_keeps_its_context() {
        use lomo_workspace::format_memo_reference;
        let body = "晨跑路线，沿着河堤到东桥，往返五公里。";
        let link =
            format_memo_reference("2026_12_22.md", "06:15", body, false, None).test_ok("link");
        assert_eq!(link, "[[2026_12_22#06:15|晨跑路线]]");
        let quote =
            format_memo_reference("2026_12_22.md", "06:15", body, true, None).test_ok("quote");
        assert!(quote.starts_with(&format!("> {body}\n")));
    }

    #[test]
    fn file_only_and_punctuated_wiki_labels_round_trip_without_extra_metadata() {
        use lomo_workspace::format_memo_reference;
        let body = r"同步 @小李 #计划 A | B \[新\]";
        let markdown = format_memo_reference("笔记/项目 A.md", "", body, false, None)
            .test_ok("untimed notebook");
        assert!(
            markdown.starts_with("[[项目 A|同步 @小李 #计划"),
            "{markdown}"
        );
        let doc = render_markdown(&SourceBytes::try_from_str(&markdown).test_ok("source"))
            .test_ok("render");
        assert_eq!(doc.plain_text(), "同步 @小李 #计划 A | B [新]");
        let [fact] = doc.semantic_facts() else {
            panic!(
                "a Wiki alias should not manufacture metadata: {:?}",
                doc.semantic_facts()
            )
        };
        let Some(link) = fact.memo_reference() else {
            panic!("expected file link")
        };
        assert_eq!(link.note.as_str(), "项目 A");
        assert!(link.time.is_none());
        assert_eq!(
            format_memo_reference("notes/项目 A.md", "", "发布", true, None).test_ok("source"),
            "> 发布\n>\n> — [[项目 A|项目 A]]"
        );
    }

    #[test]
    fn portable_references_round_trip_across_year_folders_and_freeze_only_visible_text() {
        use lomo_workspace::format_memo_reference;
        let target = "2025/2025_12_31.md";
        let body = format!("**晨跑** {}", "🏃".repeat(90));
        for selected in [
            None,
            Some("a [link](unsafe)\n- [ ] test\n@2026-07-18-09:00"),
        ] {
            let markdown =
                format_memo_reference(target, "9:30", &body, true, selected).test_ok("quote");
            assert!(
                markdown.contains("[[2025_12_31#9:30|2025-12-31 9:30]]"),
                "{markdown}"
            );
            let doc = render_markdown(&SourceBytes::try_from_str(&markdown).test_ok("source"))
                .test_ok("render");
            let links = doc
                .semantic_facts()
                .iter()
                .filter_map(lomo_workspace::SemanticFact::memo_reference)
                .collect::<Vec<_>>();
            let [link] = links.as_slice() else {
                panic!("expected exactly one source: {links:?}")
            };
            assert_eq!(link.note.as_str(), "2025_12_31");
            assert_eq!(link.time.as_deref(), Some("9:30"));
            assert!(
                doc.semantic_facts()
                    .iter()
                    .all(|fact| fact.kind() == SemanticFactKind::WikiReference),
                "{markdown} {:?}",
                doc.semantic_facts()
            );
            if let Some(text) = selected {
                assert!(doc.plain_text().contains(text));
            } else {
                assert!(
                    doc.plain_text()
                        .starts_with(&format!("晨跑 {}…", "🏃".repeat(77)))
                );
            }
        }
        let selection = "摘".repeat(100);
        assert!(
            format_memo_reference(target, "09:30:01", &body, true, Some(&selection))
                .test_ok("selected")
                .contains(&selection)
        );
        assert_eq!(
            format_memo_reference("yesterday.md", "09:30:01", "**run**", false, None)
                .test_ok("inline"),
            "[[yesterday#09:30:01|run]]"
        );
        let error =
            format_memo_reference(target, "25:00", &body, false, None).test_err("invalid hour");
        assert_eq!(error.code(), "invalid_memo_reference");
    }

    #[test]
    fn only_authored_wikilinks_are_references_and_wiki_images_remain_attachments() {
        let markdown = r#"[[日记]] [[2026/note/清单.md#09:30|项目]] [[day#9:05:01]] [[day#25:00]] [[../private]] [[https://x.org]] \[[escaped]] `[[literal]]` ![[clip.mp4|demo]] [ordinary](other.md "10:15")"#;
        let doc = render_markdown(&SourceBytes::try_from_str(markdown).test_ok("source"))
            .test_ok("wiki render");
        let targets = doc
            .semantic_facts()
            .iter()
            .filter(|fact| fact.memo_reference().is_some())
            .map(lomo_workspace::SemanticFact::value)
            .collect::<Vec<_>>();
        assert_eq!(targets, ["日记", "2026/note/清单.md#09:30", "day#9:05:01"]);
        assert_eq!(doc.attachment_destinations().len(), 1);
        assert_eq!(
            doc.attachment_destinations()
                .first()
                .map(lomo_workspace::ImageDest::raw),
            Some("clip.mp4")
        );
    }

    #[test]
    fn toolbar_underline_has_visible_text_without_html_delimiters() {
        let document = render_markdown(
            &SourceBytes::try_from_str("before <u>**focus**</u> after").test_ok("source"),
        )
        .test_ok("render underline");
        assert_eq!(document.plain_text(), "before focus after");
    }

    #[test]
    fn underline_preserves_nested_markdown_and_does_not_reinterpret_code_or_unbalanced_html() {
        for (markdown, visible) in [
            ("<u>outer <u>inner</u></u>", "outer inner"),
            ("**<u>bold</u>**", "bold"),
            ("`<u>code</u>`", "<u>code</u>"),
            ("before <u>unfinished", "before <u>unfinished"),
            ("before </u>unopened", "before </u>unopened"),
        ] {
            let source = SourceBytes::try_from_str(markdown).test_ok("source");
            let document = render_markdown(&source).test_ok("render");
            assert_eq!(document.plain_text(), visible, "{markdown}");
        }
    }

    #[derive(Debug, Deserialize)]
    struct UiSemanticGolden {
        fixture: String,
        block_count: usize,
        block_kinds: Vec<String>,
        heading_count: usize,
        list_count: usize,
        table_count: usize,
        code_block_count: usize,
        quote_count: usize,
        link_count: usize,
        image_count: usize,
        task_checked: usize,
        task_unchecked: usize,
        plain_text_fingerprint: String,
    }

    fn repository_root() -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../..")
            .canonicalize()
            .test_ok("repository root")
    }

    fn fixtures_markdown() -> PathBuf {
        repository_root().join("fixtures/markdown")
    }

    fn fixtures_semantic_ui() -> PathBuf {
        repository_root().join("fixtures/characterization/semantic-ui")
    }

    fn read_ui_golden(name: &str) -> UiSemanticGolden {
        let path = fixtures_semantic_ui().join(name);
        let text = fs::read_to_string(&path).unwrap_or_else(|error| {
            panic!("failed to read ui golden {}: {error}", path.display());
        });
        serde_json::from_str(&text).unwrap_or_else(|error| {
            panic!("failed to decode ui golden {}: {error}", path.display());
        })
    }

    fn render_fixture(fixture_name: &str) -> RenderDocumentV1 {
        let bytes = fs::read(fixtures_markdown().join(fixture_name)).test_ok("fixture bytes");
        let source = SourceBytes::try_from_bytes(bytes).test_ok("utf-8 fixture");
        render_markdown(&source).unwrap_or_else(|error| panic!("render failed: {error:?}"))
    }

    fn kind_name(block: &RenderBlock) -> &'static str {
        match block {
            RenderBlock::Paragraph { .. } => "paragraph",
            RenderBlock::Heading { .. } => "heading",
            RenderBlock::BlockQuote { .. } => "quote",
            RenderBlock::List { .. } => "list",
            RenderBlock::CodeBlock { .. } => "code_block",
            RenderBlock::ThematicBreak { .. } => "thematic_break",
            RenderBlock::Table { .. } => "table",
            RenderBlock::HtmlBlock { .. } => "html",
        }
    }

    /// String view of the typed destination list — the same `projected()` strings
    /// storage projections carry, so the render-vs-storage comparison stays one authority.
    fn attachment_keys(document: &RenderDocumentV1) -> Vec<String> {
        document
            .attachment_destinations()
            .iter()
            .map(lomo_workspace::ImageDest::projected)
            .collect()
    }

    fn count_inlines(inlines: &[RenderInline], links: &mut usize, images: &mut usize) {
        for inline in inlines {
            match inline {
                RenderInline::Link { children, .. } => {
                    *links += 1;
                    count_inlines(children, links, images);
                }
                RenderInline::Image { .. } => *images += 1,
                RenderInline::Strong { children, .. }
                | RenderInline::Emphasis { children, .. }
                | RenderInline::Strikethrough { children, .. }
                | RenderInline::Underline { children, .. }
                | RenderInline::Highlight { children, .. }
                | RenderInline::WikiReference { children, .. } => {
                    count_inlines(children, links, images);
                }
                RenderInline::Tag { .. }
                | RenderInline::Reminder { .. }
                | RenderInline::Text { .. }
                | RenderInline::Code { .. }
                | RenderInline::SoftBreak { .. }
                | RenderInline::HardBreak { .. }
                | RenderInline::HtmlInline { .. } => {}
            }
        }
    }

    fn walk_blocks(
        blocks: &[RenderBlock],
        links: &mut usize,
        images: &mut usize,
        task_checked: &mut usize,
        task_unchecked: &mut usize,
    ) {
        for block in blocks {
            match block {
                RenderBlock::Paragraph { inlines, .. } | RenderBlock::Heading { inlines, .. } => {
                    count_inlines(inlines, links, images);
                }
                RenderBlock::BlockQuote { blocks, .. } => {
                    walk_blocks(blocks, links, images, task_checked, task_unchecked);
                }
                RenderBlock::List { items, .. } => {
                    for item in items {
                        count_task_state(item.checked, task_checked, task_unchecked);
                        walk_blocks(&item.blocks, links, images, task_checked, task_unchecked);
                    }
                }
                RenderBlock::Table { header, rows, .. } => {
                    for cell in header.iter().chain(rows.iter().flatten()) {
                        count_inlines(&cell.inlines, links, images);
                    }
                }
                RenderBlock::CodeBlock { .. }
                | RenderBlock::ThematicBreak { .. }
                | RenderBlock::HtmlBlock { .. } => {}
            }
        }
    }

    fn count_task_state(
        checked: Option<bool>,
        task_checked: &mut usize,
        task_unchecked: &mut usize,
    ) {
        if let Some(checked) = checked {
            *task_checked += usize::from(checked);
            *task_unchecked += usize::from(!checked);
        }
    }

    fn sha256_hex(text: &str) -> String {
        let digest = Sha256::digest(text.as_bytes());
        lomo_core::hex_encode(&digest)
    }

    #[test]
    fn render_document_schema_and_double_render_are_deterministic() {
        let document = render_fixture("gfm-extensions.md");
        assert_eq!(document.schema_version(), RENDER_DOCUMENT_SCHEMA_V1);
        assert_ne!(document.blocks(), []);
        assert!(document.node_count() > 0);
        assert!(document.node_count() <= MAX_RENDER_DOCUMENT_NODES);

        let again = render_fixture("gfm-extensions.md");
        assert_eq!(document, again);
    }

    #[test]
    fn ui_semantic_goldens_match_render_document_projection() {
        let corpus = [
            "empty.json",
            "plain.json",
            "gfm-extensions.json",
            "lomo-basic.json",
            "thino-basic.json",
            "long-line.json",
            "cjk-emoji.json",
            "bom-newline.json",
            "duplicate-timestamps.json",
            "dst-edge.json",
        ];
        for golden_name in corpus {
            let golden = read_ui_golden(golden_name);
            let document = render_fixture(&golden.fixture);
            let kinds: Vec<_> = document
                .blocks()
                .iter()
                .map(kind_name)
                .map(str::to_owned)
                .collect();
            assert_eq!(kinds.len(), golden.block_count, "{golden_name} block_count");
            assert_eq!(kinds, golden.block_kinds, "{golden_name} block_kinds");
            assert_eq!(
                kinds.iter().filter(|k| *k == "heading").count(),
                golden.heading_count,
                "{golden_name} heading_count"
            );
            assert_eq!(
                kinds.iter().filter(|k| *k == "list").count(),
                golden.list_count,
                "{golden_name} list_count"
            );
            assert_eq!(
                kinds.iter().filter(|k| *k == "table").count(),
                golden.table_count,
                "{golden_name} table_count"
            );
            assert_eq!(
                kinds.iter().filter(|k| *k == "code_block").count(),
                golden.code_block_count,
                "{golden_name} code_block_count"
            );
            assert_eq!(
                kinds.iter().filter(|k| *k == "quote").count(),
                golden.quote_count,
                "{golden_name} quote_count"
            );

            let mut links = 0usize;
            let mut images = 0usize;
            let mut task_checked = 0usize;
            let mut task_unchecked = 0usize;
            walk_blocks(
                document.blocks(),
                &mut links,
                &mut images,
                &mut task_checked,
                &mut task_unchecked,
            );
            assert_eq!(links, golden.link_count, "{golden_name} link_count");
            assert_eq!(images, golden.image_count, "{golden_name} image_count");
            assert_eq!(
                task_checked, golden.task_checked,
                "{golden_name} task_checked"
            );
            assert_eq!(
                task_unchecked, golden.task_unchecked,
                "{golden_name} task_unchecked"
            );
            assert_eq!(
                sha256_hex(document.plain_text()),
                golden.plain_text_fingerprint,
                "{golden_name} plain_text_fingerprint; plain={:?}",
                document.plain_text()
            );
        }
    }

    #[test]
    fn parsing_a_journal_keeps_the_heading_audio_attachment_and_original_bytes() {
        let bytes = fs::read(fixtures_markdown().join("gfm-extensions.md")).test_ok("fixture");
        let source = SourceBytes::try_from_bytes(bytes.clone()).test_ok("utf-8");
        let workspace = parse_workspace_document(&source, "2024-06-08").test_ok("parse");
        let [memo] = workspace.memos() else {
            panic!("expected a single journal entry");
        };
        assert_eq!(workspace.serialize_unedited(), bytes);
        assert_eq!(memo.attachments(), &["media/voice/a.m4a"]);
        let render = workspace.render_document();
        assert_eq!(attachment_keys(render), ["media/voice/a.m4a"]);
        assert!(
            render
                .blocks()
                .iter()
                .any(|block| matches!(block, RenderBlock::Heading { level: 2, .. }))
        );
        assert!(render.plain_text().contains("Heading"));
    }

    #[test]
    fn searchable_tags_and_attachments_match_visible_markdown() {
        let cases = [
            (
                "tags_in_code",
                "Visible #real_tag and hidden ` #not_a_tag ` plus\n```\n#code_only\n```\n",
                &["real_tag"][..],
                &[][..],
            ),
            (
                "nested_markup_tags",
                "See **bold #inner_tag** and *em #em_tag* then plain #outer",
                &["inner_tag", "em_tag", "outer"][..],
                &[][..],
            ),
            (
                "wiki_image_vs_markdown_image",
                "Shot ![cam](media/img/a.jpg) and wiki ![[media/img/b.png|alt]] plus [[Note Title]]",
                &[][..],
                &["media/img/a.jpg", "media/img/b.png"][..],
            ),
            (
                "header_only_noise",
                "- 10:00:00\n#only_body_tag and ![a](media/a.jpg)\n",
                &["only_body_tag"][..],
                &["media/a.jpg"][..],
            ),
        ];

        for (name, markdown, expected_tags, expected_attachments) in cases {
            let source = SourceBytes::try_from_str(markdown).test_ok("utf-8");
            let workspace = parse_workspace_document(&source, "2024-06-01").test_ok("parse");
            let [memo] = workspace.memos() else {
                panic!("{name}: expected a single memo");
            };
            assert_eq!(memo.tags(), expected_tags, "{name} stored tags");
            assert_eq!(
                memo.attachments(),
                expected_attachments,
                "{name} stored attachments"
            );
            let standalone = render_markdown(&source).test_ok("inline render");
            for render in [workspace.render_document(), &standalone] {
                assert_eq!(render.tag_names(), expected_tags, "{name} visible tags");
                assert_eq!(
                    attachment_keys(render),
                    expected_attachments,
                    "{name} visible attachments"
                );
            }
        }
    }

    #[test]
    fn lomo_extensions_project_typed_inlines_not_raw_markup_only() {
        fn walk(
            inlines: &[RenderInline],
            saw_tag: &mut bool,
            saw_highlight: &mut bool,
            saw_wiki: &mut bool,
            saw_reminder: &mut bool,
            saw_html: &mut bool,
        ) {
            for inline in inlines {
                match inline {
                    RenderInline::Tag { name, .. } if name == "life/note" => *saw_tag = true,
                    RenderInline::Highlight { children, .. } => {
                        *saw_highlight = true;
                        walk(
                            children,
                            saw_tag,
                            saw_highlight,
                            saw_wiki,
                            saw_reminder,
                            saw_html,
                        );
                    }
                    RenderInline::WikiReference {
                        target, children, ..
                    } if target == "Note Title" => {
                        *saw_wiki = true;
                        walk(
                            children,
                            saw_tag,
                            saw_highlight,
                            saw_wiki,
                            saw_reminder,
                            saw_html,
                        );
                    }
                    RenderInline::Reminder { token, .. }
                        if token.starts_with("@2026-07-18-09:00") =>
                    {
                        *saw_reminder = true;
                    }
                    RenderInline::HtmlInline { text, .. } if text.contains("<b>") => {
                        *saw_html = true;
                    }
                    RenderInline::Strong { children, .. }
                    | RenderInline::Emphasis { children, .. }
                    | RenderInline::Strikethrough { children, .. }
                    | RenderInline::Underline { children, .. }
                    | RenderInline::Link { children, .. }
                    | RenderInline::WikiReference { children, .. } => walk(
                        children,
                        saw_tag,
                        saw_highlight,
                        saw_wiki,
                        saw_reminder,
                        saw_html,
                    ),
                    RenderInline::Text { .. }
                    | RenderInline::Code { .. }
                    | RenderInline::Image { .. }
                    | RenderInline::Tag { .. }
                    | RenderInline::Reminder { .. }
                    | RenderInline::SoftBreak { .. }
                    | RenderInline::HardBreak { .. }
                    | RenderInline::HtmlInline { .. } => {}
                }
            }
        }

        let source = SourceBytes::try_from_str(
            "Hello #life/note and ==glow== and [[Note Title]] and @2026-07-18-09:00 raw <b>x</b>.",
        )
        .test_ok("source");
        let document = render_markdown(&source).test_ok("render");
        let mut saw_tag = false;
        let mut saw_highlight = false;
        let mut saw_wiki = false;
        let mut saw_reminder = false;
        let mut saw_html = false;

        for block in document.blocks() {
            if let RenderBlock::Paragraph { inlines, .. } = block {
                walk(
                    inlines,
                    &mut saw_tag,
                    &mut saw_highlight,
                    &mut saw_wiki,
                    &mut saw_reminder,
                    &mut saw_html,
                );
            }
        }

        assert!(saw_tag, "tag must be typed");
        assert!(saw_highlight, "highlight must be typed");
        assert!(saw_wiki, "wiki reference must be typed");
        assert!(saw_reminder, "reminder must be typed");
        assert!(saw_html, "raw HTML text must be typed");
        // Plain projection keeps typed tag/reminder/html source text (semantic-ui lock) while wiki
        // projects the target and highlight projects children only.
        assert_eq!(
            document.plain_text(),
            "Hello #life/note and glow and Note Title and @2026-07-18-09:00 raw <b>x</b>."
        );
    }

    #[test]
    fn resource_limits_fail_closed_without_truncated_ir() {
        ResourceBudget::check_inline_render_bytes(MAX_INLINE_RENDER_UTF8_BYTES + 1)
            .test_err("over-size inline");
        let huge = "a".repeat(MAX_INLINE_RENDER_UTF8_BYTES + 1);
        let source = SourceBytes::try_from_str(&huge).test_ok("utf-8");
        let error = render_markdown(&source).test_err("must reject oversize");
        assert_eq!(error.category(), ErrorCategory::ResourceLimit);
        assert_eq!(error.code(), "inline_render_too_large");

        // Nesting depth is checked against semantic structure; build deep blockquotes.
        let mut nested = String::new();
        for _ in 0..=MAX_SEMANTIC_NESTING_DEPTH {
            nested.push('>');
            nested.push(' ');
        }
        nested.push_str("deep");
        let deep = SourceBytes::try_from_str(&nested).test_ok("utf-8");
        let deep_err = render_markdown(&deep).test_err("must reject deep nesting");
        assert_eq!(deep_err.category(), ErrorCategory::ResourceLimit);
        assert_eq!(deep_err.code(), "semantic_nesting_too_deep");
    }

    fn inline_span(inline: &RenderInline) -> ByteSpan {
        match inline {
            RenderInline::Text { source_span, .. }
            | RenderInline::Strong { source_span, .. }
            | RenderInline::Emphasis { source_span, .. }
            | RenderInline::Strikethrough { source_span, .. }
            | RenderInline::Underline { source_span, .. }
            | RenderInline::Highlight { source_span, .. }
            | RenderInline::Code { source_span, .. }
            | RenderInline::Link { source_span, .. }
            | RenderInline::Image { source_span, .. }
            | RenderInline::Tag { source_span, .. }
            | RenderInline::Reminder { source_span, .. }
            | RenderInline::WikiReference { source_span, .. }
            | RenderInline::SoftBreak { source_span }
            | RenderInline::HardBreak { source_span }
            | RenderInline::HtmlInline { source_span, .. } => *source_span,
        }
    }

    fn inline_children(inline: &RenderInline) -> &[RenderInline] {
        match inline {
            RenderInline::Strong { children, .. }
            | RenderInline::Emphasis { children, .. }
            | RenderInline::Strikethrough { children, .. }
            | RenderInline::Underline { children, .. }
            | RenderInline::Highlight { children, .. }
            | RenderInline::Link { children, .. }
            | RenderInline::WikiReference { children, .. } => children,
            RenderInline::Text { .. }
            | RenderInline::Code { .. }
            | RenderInline::Image { .. }
            | RenderInline::Tag { .. }
            | RenderInline::Reminder { .. }
            | RenderInline::SoftBreak { .. }
            | RenderInline::HardBreak { .. }
            | RenderInline::HtmlInline { .. } => &[],
        }
    }

    fn contained(child: ByteSpan, parent: ByteSpan) -> bool {
        parent.start() <= child.start() && child.end() <= parent.end()
    }

    fn uncontained_inlines(inlines: &[RenderInline], parent: ByteSpan, out: &mut Vec<String>) {
        for inline in inlines {
            let span = inline_span(inline);
            if !contained(span, parent) {
                out.push(format!("{inline:?} outside {parent:?}"));
            }
            uncontained_inlines(inline_children(inline), span, out);
        }
    }

    fn uncontained_blocks(blocks: &[RenderBlock], parent: Option<ByteSpan>, out: &mut Vec<String>) {
        for block in blocks {
            let span = match block {
                RenderBlock::Paragraph { source_span, .. }
                | RenderBlock::Heading { source_span, .. }
                | RenderBlock::BlockQuote { source_span, .. }
                | RenderBlock::List { source_span, .. }
                | RenderBlock::CodeBlock { source_span, .. }
                | RenderBlock::ThematicBreak { source_span }
                | RenderBlock::Table { source_span, .. }
                | RenderBlock::HtmlBlock { source_span, .. } => *source_span,
            };
            if parent.is_some_and(|parent| !contained(span, parent)) {
                out.push(format!("block {span:?} outside {parent:?}"));
            }
            match block {
                RenderBlock::Paragraph { inlines, .. } | RenderBlock::Heading { inlines, .. } => {
                    uncontained_inlines(inlines, span, out);
                }
                RenderBlock::BlockQuote { blocks, .. } => {
                    uncontained_blocks(blocks, Some(span), out);
                }
                RenderBlock::List { items, .. } => {
                    for item in items {
                        if !contained(item.source_span, span) {
                            out.push(format!("item {:?} outside {span:?}", item.source_span));
                        }
                        uncontained_blocks(&item.blocks, Some(item.source_span), out);
                    }
                }
                RenderBlock::Table { header, rows, .. } => {
                    for cell in header.iter().chain(rows.iter().flatten()) {
                        if !contained(cell.source_span, span) {
                            out.push(format!("cell {:?} outside {span:?}", cell.source_span));
                        }
                        uncontained_inlines(&cell.inlines, cell.source_span, out);
                    }
                }
                RenderBlock::CodeBlock { .. }
                | RenderBlock::ThematicBreak { .. }
                | RenderBlock::HtmlBlock { .. } => {}
            }
        }
    }

    #[test]
    fn every_render_node_span_is_contained_by_its_parent_span() {
        let sources = [
            "## 本周计划\n- [ ] 完成 M3E 改造方案\n- [x] 修复同步冲突对话框\n- [ ] 整理读书笔记\n- [ ] 给猫预约疫苗\n#工作 #todo",
            "- item one\n#tag",
            "- [ ] task\n  continuation #tag\n",
            "> quote #tag\nlazy line #other",
            "1. first\n2. second #tag\n#trailing",
        ];
        for text in sources {
            let source = SourceBytes::try_from_str(text).test_ok("utf-8");
            let document = render_markdown(&source).test_ok("render");
            let mut violations = Vec::new();
            uncontained_blocks(document.blocks(), None, &mut violations);
            assert!(violations.is_empty(), "source {text:?}: {violations:#?}");
        }
    }

    #[test]
    fn task_markers_in_tight_and_loose_lists_produce_task_facts() {
        for text in [
            "- [ ] a\n- [x] b\n",
            "- [ ] a\n\n- [x] b\n",
            "- 09:30:00\n## plan\n- [ ] task one\n- [x] task two\n\n- 12:00:00\nother memo\n",
        ] {
            let source = SourceBytes::try_from_str(text).test_ok("utf-8");
            let document = render_markdown(&source).test_ok("render");
            let facts: Vec<_> = document
                .semantic_facts()
                .iter()
                .filter(|fact| fact.kind() == SemanticFactKind::TaskItem)
                .collect();
            assert_eq!(facts.len(), 2, "source {text:?}: {facts:#?}");
            for fact in facts {
                let sliced = source.slice(fact.source_span()).test_ok("task span");
                assert_eq!(sliced, fact.value(), "source {text:?} fact {fact:?}");
            }
        }
    }

    #[test]
    fn gfm_table_preserves_column_alignments() {
        let source = SourceBytes::try_from_str(
            "| left | center | right | none |\n| :--- | :---: | ---: | --- |\n| a | b | c | d |\n",
        )
        .test_ok("utf-8");
        let document = render_markdown(&source).test_ok("render table");
        let Some(RenderBlock::Table { alignments, .. }) = document.blocks().first() else {
            panic!("expected table block: {:?}", document.blocks());
        };
        assert_eq!(
            alignments,
            &[
                TableAlignment::Left,
                TableAlignment::Center,
                TableAlignment::Right,
                TableAlignment::None,
            ]
        );
    }

    #[test]
    fn wiki_reference_preserves_target_and_projects_alias_text() {
        let source =
            SourceBytes::try_from_str("See [[Project Notes|项目笔记]] and [[Plain Target]].")
                .test_ok("utf-8");
        let document = render_markdown(&source).test_ok("render wiki");
        assert_eq!(document.plain_text(), "See 项目笔记 and Plain Target.");
        let Some(RenderBlock::Paragraph { inlines, .. }) = document.blocks().first() else {
            panic!("expected paragraph");
        };
        let refs: Vec<_> = inlines
            .iter()
            .filter_map(|inline| {
                if let RenderInline::WikiReference {
                    target, children, ..
                } = inline
                {
                    Some((target.as_str(), children.as_slice()))
                } else {
                    None
                }
            })
            .collect();
        let [first, second] = refs.as_slice() else {
            panic!("expected 2 wiki references: {refs:?}");
        };
        assert_eq!(first.0, "Project Notes");
        assert!(matches!(
            first.1,
            [RenderInline::Text { text, .. }] if text == "项目笔记"
        ));
        assert_eq!(second.0, "Plain Target");
        assert!(matches!(
            second.1,
            [RenderInline::Text { text, .. }] if text == "Plain Target"
        ));
    }

    #[test]
    fn unknown_schema_is_rejected_at_boundary() {
        let error = RenderDocumentV1::reject_unknown_schema(99).test_err("unknown schema");
        assert_eq!(error.category(), ErrorCategory::Validation);
        assert_eq!(error.code(), "unknown_render_schema");
        RenderDocumentV1::reject_unknown_schema(RENDER_DOCUMENT_SCHEMA_V1).test_ok("v1 ok");
    }
}
