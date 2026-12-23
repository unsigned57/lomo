//! Portable Wiki links. A daily journal is a file and its native time identifies an entry.
//! A short file name survives yearly reorganization. The index resolves collisions explicitly.
use crate::{SourceBytes, WorkspaceRelativePath, limits::validation, project_markdown_facts};
use lomo_core::LomoError;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MemoReference {
    /// Exact Wiki target, excluding its optional display alias.
    pub target: String,
    /// Workspace path or short file name without the optional Markdown suffix.
    pub note: WorkspaceRelativePath,
    /// A file link has no time and can have more than one candidate.
    pub time: Option<String>,
}

impl MemoReference {
    #[must_use]
    pub(crate) fn parse(target: &str) -> Option<Self> {
        let (file, time) = match target.split_once('#') {
            Some((file, time)) if is_time(time) => (file, Some(time.to_owned())),
            Some(_) => return None,
            None => (target, None),
        };
        let name = note_stem(file).unwrap_or(file);
        if name.trim() != name || name.contains(['?', '%', ':', '[', ']', '|', '<', '>']) {
            return None;
        }
        let Ok(note) = WorkspaceRelativePath::parse(name) else {
            return None;
        };
        Some(Self {
            target: target.to_owned(),
            note,
            time,
        })
    }

    /// File and path spellings accepted for the same note. The short form is deliberately
    /// non-unique, so two folders containing the same journal never silently pick a winner.
    #[must_use]
    pub fn names(path: &str) -> Option<(&str, Option<&str>)> {
        let stem = note_stem(path)?;
        match stem.rsplit_once('/') {
            Some((_, file)) => Some((file, Some(stem))),
            None => Some((stem, None)),
        }
    }
}

fn note_stem(path: &str) -> Option<&str> {
    let (stem, suffix) = path.rsplit_once('.')?;
    suffix.eq_ignore_ascii_case("md").then_some(stem)
}

fn is_time(text: &str) -> bool {
    crate::header::match_supported_time(text) == Some(text.len())
}

#[derive(Clone, Copy)]
enum TextContext {
    Alias,
    Quote,
}

fn escape_text(text: &str, context: TextContext) -> String {
    let mut out = String::new();
    for (i, ch) in text.chars().enumerate() {
        if matches!(context, TextContext::Quote) && matches!(ch, '@' | '#') {
            out.push('`');
            out.push(ch);
            out.push('`');
            continue;
        }
        if (i == 0 && matches!(ch, '-' | '+')) || "\\[]()*_`~<>!|&".contains(ch) {
            out.push('\\');
        }
        out.push(ch);
    }
    out
}

/// Generates a Wiki link or a frozen quotation. The target file is never modified.
///
/// # Errors
/// Rejects invalid journal addresses and unrepresentable or empty selections.
pub fn format_memo_reference(
    target: &str,
    time: &str,
    body: &str,
    quote: bool,
    selected: Option<&str>,
) -> Result<String, LomoError> {
    WorkspaceRelativePath::parse(target)?;
    let (name, _) = MemoReference::names(target)
        .ok_or_else(|| validation("invalid_memo_reference", "expected a Markdown journal"))?;
    let (address, stamp) = if time.is_empty() {
        (name.to_owned(), name.to_owned())
    } else {
        (
            format!("{name}#{time}"),
            format!("{} {time}", name.replace('_', "-")),
        )
    };
    if MemoReference::parse(&address).is_none_or(|link| link.note.as_str() != name)
        || selected.is_some_and(|text| !quote || text.trim().is_empty())
    {
        return Err(validation(
            "invalid_memo_reference",
            "expected a Markdown file, an optional journal time and a valid selection",
        ));
    }
    let document = project_markdown_facts(&SourceBytes::try_from_str(body)?)?;
    let text = document.plain_text().trim();
    let label = if quote || text.is_empty() {
        stamp
    } else {
        let line = text
            .lines()
            .next()
            .ok_or_else(|| validation("invalid_memo_reference", "missing label"))?;
        let phrase = line
            .split_once(['，', '。', '；', '！', '？', '：', ';'])
            .map_or(line, |(first, _)| {
                if first.trim().is_empty() {
                    line
                } else {
                    first.trim()
                }
            });
        abbreviate(phrase, 24)
    };
    let link = format!("[[{address}|{}]]", escape_text(&label, TextContext::Alias));
    if !quote {
        return Ok(link);
    }
    let excerpt = selected.map_or_else(|| abbreviate(text, 80), str::to_owned);
    let mut result = String::new();
    for line in excerpt.lines() {
        result.push_str("> ");
        result.push_str(&escape_text(line, TextContext::Quote));
        result.push('\n');
    }
    if !excerpt.is_empty() {
        result.push_str(">\n");
    }
    result.push_str("> — ");
    result.push_str(&link);
    Ok(result)
}

fn abbreviate(text: &str, limit: usize) -> String {
    let mut chars = text.chars();
    let mut excerpt: String = chars.by_ref().take(limit).collect();
    if chars.next().is_some() {
        excerpt.push('…');
    }
    excerpt
}
