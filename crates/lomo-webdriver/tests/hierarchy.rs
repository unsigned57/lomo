#[cfg(test)]
mod tests {
    use anyhow::{Result, ensure};
    use lomo_webdriver::parse_hierarchy;

    #[test]
    fn preserves_multiline_unicode_and_xml_special_characters() -> Result<()> {
        let page = parse_hierarchy(
            r#"<hierarchy><node text='开会&#10;📝 &amp;#10; &gt; 2' content-desc="2 > 1"/></hierarchy>"#,
        )?;
        let node = page
            .children
            .first()
            .ok_or_else(|| anyhow::anyhow!("missing node"))?;
        ensure!(
            node.attributes
                .get("text")
                .is_some_and(|s| s == "开会\n📝 &#10; > 2")
        );
        ensure!(
            node.attributes
                .get("content-desc")
                .is_some_and(|s| s == "2 > 1")
        );
        Ok(())
    }

    #[test]
    fn rejects_incomplete_or_ambiguous_hierarchies() -> Result<()> {
        for xml in [
            "",
            "<a>",
            "<a></b>",
            "<a/><b/>",
            "<a/>partial",
            "<a text='&unknown;'/>",
            "<a text='1' text='2'/>",
        ] {
            ensure!(parse_hierarchy(xml).is_err(), "accepted {xml}");
        }
        Ok(())
    }
}
