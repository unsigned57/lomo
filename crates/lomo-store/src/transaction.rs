//! Select referenced media and guard writes during projection rebuild.

use std::collections::{BTreeMap, BTreeSet};

use lomo_workspace::canonical_attachment_path;

use crate::content_facts::project_content_facts;
use crate::error::validation;

/// Selects the staged media facts that the Rust Markdown owner says belong to one memo body.
///
/// The host may have more than one staged file waiting (for example, an editor can stage an
/// image, then abandon that draft and start another one).  Passing a host-selected subset across
/// the FFI boundary makes the promote set a second, independently evolving Markdown parser.  The
/// command instead carries the complete candidate set and this function derives the set from the
/// same render projection used for `attachment_ref` and `has_attachment`.
///
/// Matching is exact on the owner-suggested/final relative path first and falls back to a basename
/// only when that basename identifies one candidate.  Ambiguous basename matches are rejected;
/// silently choosing one would turn a media reference into data loss.  External destinations are
/// never candidates for local promotion.
///
/// # Errors
///
/// Returns validation when a candidate path is malformed or one destination resolves to multiple
/// different staged digests, and content-projection errors from the Rust Markdown owner.
pub fn select_pending_promotes(
    content: &str,
    candidates: &[lomo_media::PromotePlan],
) -> Result<Vec<lomo_media::PromotePlan>, lomo_core::LomoError> {
    if candidates.is_empty() {
        return Ok(Vec::new());
    }

    let mut exact: BTreeMap<String, Vec<usize>> = BTreeMap::new();
    let mut basenames: BTreeMap<String, Vec<usize>> = BTreeMap::new();
    for (index, candidate) in candidates.iter().enumerate() {
        let suggested = canonical_attachment_path(&candidate.staged.suggested_final_relative_path)
            .ok_or_else(|| {
                validation(
                    "invalid_pending_promote_path",
                    "staged media suggested destination is empty or invalid",
                )
            })?;
        let final_path = canonical_attachment_path(candidate.final_relative_path.as_str())
            .ok_or_else(|| {
                validation(
                    "invalid_pending_promote_path",
                    "staged media final destination is empty or invalid",
                )
            })?;
        for key in [suggested, final_path] {
            exact.entry(key).or_default().push(index);
        }
        // Basename matching is intentionally a separate map: an exact path always wins over a
        // potentially ambiguous basename.
        for key in [
            basename_of(&candidate.staged.suggested_final_relative_path),
            basename_of(candidate.final_relative_path.as_str()),
        ]
        .into_iter()
        .flatten()
        {
            basenames.entry(key).or_default().push(index);
        }
    }

    let facts = project_content_facts(content)?;
    let mut selected = BTreeSet::new();
    for destination in facts.attachment_paths {
        // A destination that cannot name a workspace file (external/empty) promotes nothing.
        let Some(normalized) = canonical_attachment_path(&destination) else {
            continue;
        };
        let mut matches = exact.get(&normalized).cloned().unwrap_or_else(Vec::new);
        if matches.is_empty()
            && let Some(basename) = basename_of(&normalized)
        {
            matches = basenames.get(&basename).cloned().unwrap_or_else(Vec::new);
        }
        matches.sort_unstable();
        matches.dedup();
        if matches.len() > 1 {
            let first = matches.first().copied().ok_or_else(|| {
                validation(
                    "pending_promote_match_missing",
                    "media destination match set became empty while validating",
                )
            })?;
            let first_candidate = candidates.get(first).ok_or_else(|| {
                validation(
                    "pending_promote_candidate_missing",
                    "media destination match points outside the candidate set",
                )
            })?;
            let same_digest = matches
                .iter()
                .map(|index| candidates.get(*index))
                .collect::<Option<Vec<_>>>()
                .is_some_and(|matched| {
                    matched
                        .iter()
                        .all(|candidate| candidate.staged.digest == first_candidate.staged.digest)
                });
            if !same_digest {
                return Err(validation(
                    "ambiguous_pending_promote_destination",
                    "one Markdown attachment destination matches multiple staged media digests",
                ));
            }
        }
        selected.extend(matches);
    }

    selected
        .into_iter()
        .map(|index| {
            candidates.get(index).cloned().ok_or_else(|| {
                validation(
                    "pending_promote_candidate_missing",
                    "selected media candidate disappeared before promotion",
                )
            })
        })
        .collect::<Result<Vec<_>, _>>()
}

fn basename_of(raw: &str) -> Option<String> {
    let normalized = raw.trim().replace('\\', "/");
    normalized
        .rsplit('/')
        .next()
        .filter(|value| !value.is_empty())
        .map(str::to_owned)
}

/// Store write mode gate.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WriteGate {
    Ready,
    RebuildingReadOnly,
}
