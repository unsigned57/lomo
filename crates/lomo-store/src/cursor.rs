//! `PageCursor` encoding: query fingerprint + sort key + high-water revision + tokenizer version.

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::error::validation;
use crate::schema::TOKENIZER_VERSION;

/// Opaque page cursor for bounded, stable pagination.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PageCursor {
    pub query_fingerprint: String,
    pub sort_rank_bits: Option<u64>,
    pub sort_pinned: bool,
    pub sort_primary_ms: i64,
    pub sort_created_at_ms: i64,
    pub sort_memo_id: String,
    pub high_water_revision: u64,
    pub tokenizer_version: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub position: Option<PagePosition>,
}

/// Zero-based position of the cursor row in the query snapshot.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct PagePosition {
    pub ordinal: u64,
    pub total: u64,
}

impl PagePosition {
    pub(crate) fn continuation_ranks(
        self,
        backward: bool,
        count: u64,
        limit: u64,
    ) -> Result<(u64, u64), lomo_core::LomoError> {
        let (before, available) = if backward {
            (self.ordinal.saturating_sub(count), self.ordinal)
        } else {
            let before = self.ordinal + 1;
            (before, self.total - before)
        };
        if count != available.min(limit) {
            return Err(validation(
                "invalid_page_cursor",
                "cursor position disagrees with its sort key",
            ));
        }
        Ok((before, self.total - before - count))
    }
}

impl PageCursor {
    /// Builds a cursor for the last row of a page under the given query fingerprint.
    #[must_use]
    pub fn new(
        query_fingerprint: String,
        sort_rank: Option<f64>,
        sort_pinned: bool,
        sort_primary_ms: i64,
        sort_created_at_ms: i64,
        sort_memo_id: String,
        high_water_revision: u64,
    ) -> Self {
        Self {
            query_fingerprint,
            sort_rank_bits: sort_rank.map(f64::to_bits),
            sort_pinned,
            sort_primary_ms,
            sort_created_at_ms,
            sort_memo_id,
            high_water_revision,
            tokenizer_version: TOKENIZER_VERSION,
            position: None,
        }
    }

    /// Resolves and validates the leading FTS sort key for this query shape.
    ///
    /// # Errors
    ///
    /// Rejects missing FTS rank, rank on a non-FTS cursor, and non-finite rank encodings.
    pub fn validated_sort_rank(
        &self,
        requires_rank: bool,
    ) -> Result<Option<f64>, lomo_core::LomoError> {
        let rank = self.sort_rank_bits.map(f64::from_bits);
        if rank.is_some_and(|value| !value.is_finite()) {
            return Err(validation(
                "invalid_page_cursor",
                "page cursor rank must be finite",
            ));
        }
        match (requires_rank, rank) {
            (true, None) => Err(validation(
                "invalid_page_cursor",
                "FTS page cursor must include rank",
            )),
            (false, Some(_)) => Err(validation(
                "invalid_page_cursor",
                "non-FTS page cursor must not include rank",
            )),
            (_, value) => Ok(value),
        }
    }

    /// Encodes the cursor as a compact JSON string (opaque to Kotlin consumers).
    ///
    /// # Errors
    ///
    /// Returns a validation error when serialization fails (should not happen for valid cursors).
    pub fn encode(&self) -> Result<String, lomo_core::LomoError> {
        serde_json::to_string(self).map_err(|err| {
            validation(
                "cursor_encode_failed",
                &format!("cannot encode page cursor: {err}"),
            )
        })
    }

    /// Decodes an opaque cursor.
    ///
    /// # Errors
    ///
    /// Fail closed on malformed input (no silent defaults).
    pub fn decode(raw: &str) -> Result<Self, lomo_core::LomoError> {
        serde_json::from_str(raw).map_err(|err| {
            validation(
                "invalid_page_cursor",
                &format!("cannot decode page cursor: {err}"),
            )
        })
    }

    /// Validates this cursor against the current query/revision/tokenizer.
    ///
    /// # Errors
    ///
    /// Returns `stale_cursor` on fingerprint, high-water revision, or tokenizer mismatch.
    /// Never falls back to offset full-table scan.
    pub fn validate_against(
        &self,
        query_fingerprint: &str,
        high_water_revision: u64,
    ) -> Result<(), lomo_core::LomoError> {
        if self.tokenizer_version != TOKENIZER_VERSION {
            return Err(validation(
                "stale_cursor",
                "page cursor tokenizer_version does not match current tokenizer",
            ));
        }
        if self.query_fingerprint != query_fingerprint {
            return Err(validation(
                "stale_cursor",
                "page cursor query fingerprint does not match current query or index snapshot",
            ));
        }
        if self.high_water_revision != high_water_revision {
            return Err(validation(
                "stale_cursor",
                "page cursor high_water_revision does not match store revision",
            ));
        }
        if self
            .position
            .is_some_and(|position| position.ordinal >= position.total)
        {
            return Err(validation(
                "invalid_page_cursor",
                "page cursor position exceeds the query total",
            ));
        }
        Ok(())
    }
}

/// Opaque history cursor: the last emitted row's keyset bound under
/// `revision DESC, history_record_id ASC`, bound to one memo and one store high-water.
///
/// The bound is positional evidence, not an offset — a page re-enters exactly after
/// `(last_revision, last_history_record_id)` without re-scanning skipped rows. Any memo or
/// high-water mismatch fails closed because the ordering context the bound names is gone.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HistoryPageCursor {
    /// Memo identity this cursor was minted for.
    pub memo_id: String,
    /// `revision` of the last row on the previous page.
    pub last_revision: u64,
    /// `history_record_id` of the last row on the previous page.
    pub last_history_record_id: String,
    /// Store high-water revision the bound was minted under.
    pub high_water_revision: u64,
}

impl HistoryPageCursor {
    /// Builds a cursor for the last row of a history page.
    #[must_use]
    pub const fn new(
        memo_id: String,
        last_revision: u64,
        last_history_record_id: String,
        high_water_revision: u64,
    ) -> Self {
        Self {
            memo_id,
            last_revision,
            last_history_record_id,
            high_water_revision,
        }
    }

    /// Encodes the cursor as compact JSON (opaque to callers).
    ///
    /// # Errors
    ///
    /// Returns a validation error when serialization fails (should not happen for valid cursors).
    pub fn encode(&self) -> Result<String, lomo_core::LomoError> {
        serde_json::to_string(self).map_err(|err| {
            validation(
                "cursor_encode_failed",
                &format!("cannot encode history cursor: {err}"),
            )
        })
    }

    /// Decodes an opaque history cursor.
    ///
    /// # Errors
    ///
    /// Fails closed on malformed input — including the retired decimal-offset form.
    pub fn decode(raw: &str) -> Result<Self, lomo_core::LomoError> {
        serde_json::from_str(raw).map_err(|err| {
            validation(
                "invalid_history_cursor",
                &format!("cannot decode history cursor: {err}"),
            )
        })
    }

    /// Validates this cursor against the memo being paged and the current store revision.
    ///
    /// # Errors
    ///
    /// `invalid_history_cursor` when the cursor binds a different memo; `stale_cursor` when the
    /// store moved past the revision the bound was minted under. Never falls back to OFFSET.
    pub fn validate_against(
        &self,
        memo_id: &str,
        high_water_revision: u64,
    ) -> Result<(), lomo_core::LomoError> {
        if self.memo_id != memo_id {
            return Err(validation(
                "invalid_history_cursor",
                "history cursor belongs to a different memo",
            ));
        }
        if self.last_history_record_id.is_empty() {
            return Err(validation(
                "invalid_history_cursor",
                "history cursor bound has no record id",
            ));
        }
        if self.high_water_revision != high_water_revision {
            return Err(validation(
                "stale_cursor",
                "history cursor high_water_revision does not match store revision",
            ));
        }
        Ok(())
    }
}

/// Stable fingerprint of a query plan + filter set for cursor coupling.
#[must_use]
pub fn fingerprint_query(
    match_expr: Option<&str>,
    filter_fingerprint: &str,
    tokenizer_version: u32,
) -> String {
    let mut hasher = Sha256::new();
    hasher.update(tokenizer_version.to_le_bytes());
    hasher.update(b"|");
    hasher.update(match_expr.unwrap_or("").as_bytes());
    hasher.update(b"|");
    hasher.update(filter_fingerprint.as_bytes());
    let digest = hasher.finalize();
    lomo_core::hex_encode(&digest)
}
