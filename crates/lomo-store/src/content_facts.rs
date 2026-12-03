//! Content-derived projection facts (tags / attachments) from the workspace render owner.
//!
//! Store projections must not invent a second Markdown tag/attachment scanner. Facts come from
//! `lomo_workspace::project_markdown_facts`; a body the render owner cannot project has unknown
//! attachment references and must fail closed rather than masquerade as an empty keep-set.

use sha2::{Digest, Sha256};

use lomo_core::LomoError;
use lomo_workspace::{
    MediaClass, MemoIdentity, SourceBytes, attachment_media_class, project_markdown_facts,
};

use crate::error::validation;

/// Projection facts derived from one memo body.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ContentFacts {
    pub has_todo: bool,
    pub has_open_todo: bool,
    pub has_url: bool,
    pub tags: Vec<String>,
    /// All attachment destinations (images + audio). Local workspace files are carried in
    /// canonical form; destinations that do not name a workspace file (external URLs, anchors)
    /// stay raw and are distinguishable via `is_external_attachment_destination`.
    pub attachment_paths: Vec<String>,
    /// Non-audio attachment destinations for list/gallery image URLs, classified by the
    /// workspace attachment-media owner — membership is the non-audio set; image-ness is
    /// judged fail-closed at render time.
    pub image_urls: Vec<String>,
}

/// Projects tags/attachments/todo/url flags from Markdown body.
///
/// # Errors
///
/// Fails closed when the workspace render owner cannot project the source: a memo whose
/// attachment references are unknown must surface an error rather than drop sweep protection
/// by pretending the reference list is empty.
pub fn project_content_facts(content: &str) -> Result<ContentFacts, LomoError> {
    if content.is_empty() {
        return Ok(ContentFacts::default());
    }
    let source = SourceBytes::try_from_str(content)?;
    let doc = project_markdown_facts(&source)?;
    let attachment_paths: Vec<String> = doc
        .attachment_destinations()
        .iter()
        .map(lomo_workspace::ImageDest::projected)
        .collect();
    let image_urls = attachment_paths
        .iter()
        .filter(|path| attachment_media_class(path) != MediaClass::Audio)
        .cloned()
        .collect();
    let mut tags = doc.tag_names().to_vec();
    tags.retain(|tag| !tag.is_empty() && tag.len() <= 128 && !tag.contains('\''));
    tags.sort();
    tags.dedup();
    let mut has_todo = false;
    let mut has_open_todo = false;
    for fact in doc.semantic_facts() {
        if fact.kind() == lomo_workspace::SemanticFactKind::TaskItem {
            has_todo = true;
            if source.slice(fact.source_span())? == "[ ]" {
                has_open_todo = true;
            }
        }
    }
    let has_url = content.contains("http://") || content.contains("https://");
    Ok(ContentFacts {
        has_todo,
        has_open_todo,
        has_url,
        tags,
        attachment_paths,
        image_urls,
    })
}

/// Projects the typed reminder references for one memo body using the workspace parser.
///
/// The document command and rebuild paths both use the same workspace parser.  A body passed by
/// the direct store writer normally has no header and therefore produces one plain-Markdown memo;
/// a full workspace document may contain headers, in which case the memo whose identity matches
/// `memo_id` is selected.  Ambiguous input is rejected instead of silently assigning reminders
/// from another memo to the current projection row.
///
/// # Errors
///
/// Returns validation when the source cannot be parsed, contains ambiguous memo identities, or
/// carries reminder facts for a non-canonical memo identity.
pub fn project_reminder_references(
    content: &str,
    memo_id: &str,
) -> Result<Vec<lomo_workspace::ReminderReference>, LomoError> {
    if content.trim().is_empty() {
        return Ok(Vec::new());
    }
    let source = SourceBytes::try_from_str(content)?;
    let document = lomo_workspace::parse_workspace_document(&source, memo_id)?;
    let selected = document
        .memos()
        .iter()
        .find(|memo| memo.identity().as_str() == memo_id)
        .or_else(|| {
            if document.memos().len() == 1 {
                document.memos().first()
            } else {
                None
            }
        });
    let Some(memo) = selected else {
        return Err(validation(
            "ambiguous_memo_reminder_projection",
            "document body contains multiple memo identities and none matches the target memo",
        ));
    };
    // Memo ids are opaque at the store command boundary: older Direct callers may use a stable
    // non-header id (for example an imported UUID). Keep the parse result as a first-class branch:
    // a canonical id is rebound to the parsed identity, while an opaque id deliberately retains
    // the parser's source-local identity. No validation error is silently erased.
    let canonical_identity = MemoIdentity::parse(memo_id);
    Ok(memo
        .reminders()
        .iter()
        .map(|reminder| {
            let rebound = match &canonical_identity {
                Ok(identity) => reminder.with_memo_identity(identity.clone()),
                Err(_opaque_identity) => reminder.clone(),
            };
            lomo_workspace::ReminderReference::from(&rebound)
        })
        .collect())
}

/// Merges explicit command tags with content-derived tags (stable unique order).
///
/// # Errors
///
/// Returns validation when a tag is empty, longer than 128 bytes, or contains `'`.
pub fn merge_tags(
    command_tags: &[String],
    content_tags: &[String],
) -> Result<Vec<String>, LomoError> {
    let mut out = Vec::with_capacity(command_tags.len() + content_tags.len());
    for tag in command_tags.iter().chain(content_tags.iter()) {
        if tag.is_empty() || tag.len() > 128 || tag.contains('\'') {
            return Err(validation(
                "invalid_tag",
                "tag is empty, too long, or contains disallowed characters",
            ));
        }
        if !out.iter().any(|existing| existing == tag) {
            out.push(tag.clone());
        }
    }
    Ok(out)
}

/// Hex SHA-256 of content bytes (memo file fingerprint authority).
#[must_use]
pub fn fingerprint_content(content: &str) -> String {
    lomo_core::hex_encode(&Sha256::digest(content.as_bytes()))
}

/// Maximum character budget for the list-row body preview.
pub const BODY_PREVIEW_MAX_CHARS: usize = 1_200;

/// Card-preview raw material for list rows.
///
/// The preview is the only body bytes a list row carries, and the app renders it as a standalone
/// Markdown document. Prefer a block/line boundary in the latter half of the budget; otherwise
/// retain the bounded prefix. `CommonMark` closes an open code fence at EOF, so removing an entire
/// code block would discard visible content and can produce a completely empty card.
#[must_use]
pub fn body_preview(content: &str) -> String {
    if content.chars().count() <= BODY_PREVIEW_MAX_CHARS {
        return content.to_owned();
    }
    let head: String = content.chars().take(BODY_PREVIEW_MAX_CHARS).collect();
    let minimum_cut = head
        .char_indices()
        .nth(BODY_PREVIEW_MAX_CHARS / 2)
        .map_or(head.len(), |(offset, _)| offset);
    let cut = last_block_boundary(&head)
        .filter(|offset| *offset >= minimum_cut)
        .unwrap_or(head.len());
    // Boundaries come from this UTF-8 string; split_at_checked keeps that contract explicit.
    head.split_at_checked(cut)
        .map_or(head.as_str(), |(prefix, _)| prefix)
        .trim_end()
        .to_owned()
}

/// Materialized word count matching the statistics contract: maximal non-whitespace character runs.
#[must_use]
pub fn count_words(content: &str) -> i64 {
    let mut count = 0i64;
    let mut in_word = false;
    for ch in content.chars() {
        if ch.is_whitespace() {
            in_word = false;
        } else if !in_word {
            in_word = true;
            count += 1;
        }
    }
    count
}

/// Materialized character count in UTF-16 code units, matching the Kotlin statistics `String.length`.
#[must_use]
pub fn count_characters(content: &str) -> i64 {
    i64::try_from(content.encode_utf16().count()).unwrap_or(i64::MAX)
}

fn last_block_boundary(head: &str) -> Option<usize> {
    let blank = head
        .rfind("\n\n")
        .map(|index| index + 1)
        .or_else(|| head.rfind("\r\n\r\n").map(|index| index + 2));
    blank.or_else(|| {
        head.rfind('\n')
            .map(|index| index + 1)
            .or_else(|| head.rfind('\r').map(|index| index + 1))
    })
}

/// Incremental digest for a sequence of sorted path/identity and fingerprint pairs.
#[derive(Default)]
pub struct ProjectionDigest(Sha256);

impl ProjectionDigest {
    /// Adds the next pair in canonical order.
    pub fn update(&mut self, identity: &str, fingerprint: &str) {
        self.0.update(identity.as_bytes());
        self.0.update([0u8]);
        self.0.update(fingerprint.as_bytes());
        self.0.update(b"\n");
    }

    /// Returns the digest in the persisted hexadecimal format.
    #[must_use]
    pub fn finish(self) -> String {
        lomo_core::hex_encode(&self.0.finalize())
    }
}

/// Aggregate digest over sorted `(memo_id, fingerprint)` pairs for cutover compare.
#[must_use]
pub fn aggregate_memo_digest(pairs: &[(String, String)]) -> String {
    let mut digest = ProjectionDigest::default();
    for (memo_id, fingerprint) in pairs {
        digest.update(memo_id, fingerprint);
    }
    digest.finish()
}
