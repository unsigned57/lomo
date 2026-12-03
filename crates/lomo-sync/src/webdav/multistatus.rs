//! Fail-closed Multi-Status (207) XML parser for `WebDAV` `PROPFIND`, over `quick-xml`
//! (B-14 P-50).
//!
//! Retains one resource at a time and rejects malformed structure, entities and illegal hrefs.

use std::io::BufRead;

use crate::error::validation;
use crate::webdav::endpoint::WebDavEndpoint;
use crate::xml::{XmlElement, XmlNode, XmlWalker, read_element};
use lomo_core::LomoError;

/// One successful resource from a Multi-Status response.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct MultistatusResource {
    pub relative_path: String,
    pub is_directory: bool,
    pub etag: Option<String>,
    pub content_length: Option<u64>,
}

/// Visits successful resources in a Multi-Status response as they arrive.
pub fn visit_multistatus(
    endpoint: &WebDavEndpoint,
    body: impl BufRead,
    mut visit: impl FnMut(MultistatusResource) -> Result<(), LomoError>,
) -> Result<(), LomoError> {
    let malformed = || {
        validation(
            "webdav_multistatus_xml_malformed",
            "expected a WebDAV multistatus with response children",
        )
    };
    let mut walker = XmlWalker::new(
        body,
        "webdav_multistatus_xml_malformed",
        "webdav multi-status body is malformed XML",
        "webdav_xml_entities_forbidden",
        "webdav multi-status must not declare DTD or entities",
    );
    let mut root_open = false;
    let mut root_closed = false;
    while let Some(node) = walker.next()? {
        match node {
            XmlNode::Start(local) if !root_open && local.eq_ignore_ascii_case("multistatus") => {
                root_open = true;
            }
            XmlNode::Empty(local) if !root_open && local.eq_ignore_ascii_case("multistatus") => {
                root_closed = true;
            }
            XmlNode::Start(local) if root_open && !root_closed => {
                let is_response = local.eq_ignore_ascii_case("response");
                let element = read_element(&mut walker, local)?;
                if is_response && let Some(resource) = parse_response(endpoint, &element)? {
                    visit(resource)?;
                }
            }
            XmlNode::Empty(local)
                if root_open && !root_closed && !local.eq_ignore_ascii_case("response") => {}
            XmlNode::End(_) if root_open && !root_closed => root_closed = true,
            XmlNode::Text(text) if text.trim().is_empty() => {}
            XmlNode::Start(_) | XmlNode::Empty(_) | XmlNode::End(_) | XmlNode::Text(_) => {
                return Err(malformed());
            }
        }
    }
    if !root_closed {
        return Err(malformed());
    }
    Ok(())
}

fn parse_response(
    endpoint: &WebDavEndpoint,
    response_element: &XmlElement,
) -> Result<Option<MultistatusResource>, LomoError> {
    let Some(href_element) = response_element.find_first("href", true) else {
        return Err(validation(
            "webdav_response_missing_href",
            "webdav multi-status response is missing href",
        ));
    };
    let relative = match endpoint.relative_path_from_href(href_element.trimmed_text()) {
        Ok(path) => path,
        // Collection self-entry (href == root) is not a child path — skip it.
        Err(error) if error.code() == "webdav_href_is_root" => return Ok(None),
        Err(error) if error.code() == "webdav_href_empty" => return Ok(None),
        // Illegal / off-origin / traversal hrefs fail the whole snapshot closed.
        Err(error) => return Err(error),
    };
    let prop_element = first_successful_prop(response_element).ok_or_else(|| {
        validation(
            "webdav_listing_resource_unverified",
            "PROPFIND did not return a successful property set for this resource",
        )
    })?;
    let is_directory = prop_element.find_first("collection", true).is_some()
        || prop_element
            .find_first("resourcetype", true)
            .is_some_and(|element| element.text.to_ascii_lowercase().contains("collection"));
    let etag = prop_element
        .find_first("getetag", true)
        .map(XmlElement::trimmed_text)
        .filter(|value| !value.is_empty())
        .map(ToOwned::to_owned);
    let content_length = prop_element
        .find_first("getcontentlength", true)
        .map(XmlElement::trimmed_text)
        .and_then(optional_u64);
    Ok(Some(MultistatusResource {
        relative_path: relative,
        is_directory,
        etag,
        content_length,
    }))
}

/// Returns the `prop` element of the first `propstat` whose status carries a 2xx code.
/// A 2xx `propstat` without `prop` ends the search with `None`, like the old parser.
fn first_successful_prop(response_element: &XmlElement) -> Option<&XmlElement> {
    let mut propstats = Vec::new();
    response_element.find_all("propstat", true, &mut propstats);
    for propstat in propstats {
        let status = propstat
            .find_first("status", true)
            .map_or("", XmlElement::trimmed_text);
        if status_is_success(status) {
            return propstat.find_first("prop", true);
        }
    }
    None
}

fn status_is_success(status: &str) -> bool {
    status
        .split_whitespace()
        .any(|token| optional_u16(token).is_some_and(|code| (200..300).contains(&code)))
}

/// Optional integer parse: malformed values are absence, not a parse failure for Multi-Status props.
///
/// Workspace forbids [`Result::ok`] via `clippy::disallowed_methods`. This helper is the
/// intentional Option boundary rather than erasing errors at call sites with a bare `.ok()`.
#[expect(
    clippy::manual_ok_err,
    clippy::option_if_let_else,
    reason = "Result::ok is workspace-disallowed; optional property parse maps Err to None deliberately"
)]
fn optional_u64(value: &str) -> Option<u64> {
    match value.parse() {
        Ok(parsed) => Some(parsed),
        Err(_) => None,
    }
}

#[expect(
    clippy::manual_ok_err,
    clippy::option_if_let_else,
    reason = "Result::ok is workspace-disallowed; optional status token parse maps Err to None deliberately"
)]
fn optional_u16(value: &str) -> Option<u16> {
    match value.parse() {
        Ok(parsed) => Some(parsed),
        Err(_) => None,
    }
}
