use std::collections::BTreeMap;

use anyhow::{Context, Result, bail, ensure};
use quick_xml::{Reader, XmlVersion, events::Event};

#[derive(Debug, Default)]
pub struct Element {
    pub attributes: BTreeMap<String, String>,
    pub children: Vec<Self>,
}

/// Parses a single complete accessibility tree. Decode XML character references once, including
/// code points in multi-line text. A truncated page must never satisfy a negative assertion.
///
/// # Errors
/// Rejects malformed, empty, multi-root or incomplete hierarchy documents.
pub fn parse_hierarchy(xml: &str) -> Result<Element> {
    let mut reader = Reader::from_str(xml);
    reader.config_mut().expand_empty_elements = true;
    let mut stack = vec![Element::default()];
    loop {
        match reader.read_event().context("read Android hierarchy XML")? {
            Event::Start(element) => {
                ensure!(stack.len() <= 512, "Android hierarchy too deep");
                let mut node = Element::default();
                for attribute in element.attributes() {
                    let attr = attribute?;
                    node.attributes.insert(
                        attr.key.as_ref().to_owned(),
                        attr.normalized_value(XmlVersion::Implicit1_0)?.into_owned(),
                    );
                }
                stack.push(node);
            }
            Event::End(_) => {
                let child = stack.pop().context("unexpected Android XML closing tag")?;
                stack
                    .last_mut()
                    .context("missing Android XML parent")?
                    .children
                    .push(child);
            }
            Event::Eof => break,
            Event::Text(text) if text.as_ref().trim().is_empty() => {}
            Event::Comment(_) | Event::Decl(_) => {}
            Event::Text(_)
            | Event::Empty(_)
            | Event::CData(_)
            | Event::PI(_)
            | Event::DocType(_)
            | Event::GeneralRef(_) => bail!("unexpected content in the Android hierarchy"),
        }
    }
    ensure!(stack.len() == 1, "incomplete Android hierarchy");
    let mut document = stack.pop().context("missing Android hierarchy")?;
    ensure!(
        document.children.len() == 1,
        "expected one Android hierarchy"
    );
    document
        .children
        .pop()
        .context("missing Android hierarchy root")
}
