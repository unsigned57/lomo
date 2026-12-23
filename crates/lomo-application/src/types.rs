use lomo_core::{LomoError, OperationId, RelativeWorkspacePath};
use lomo_media::PromotePlan;
use lomo_store::SafProjectionCommitResult;
use lomo_workspace::{MemoId, ResourceBudget, SourceFingerprint};
use serde::Serialize;

use crate::calendar::{DateFormat, TimestampFormat, parse_time_token};
use crate::error::{conflict, validation};

/// A unique source document witnessed in the active session before synchronization.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct SyncDocumentFact {
    pub path: RelativeWorkspacePath,
    pub fingerprint: SourceFingerprint,
}

/// Documents and their durable workspace generation, without per-memo revision placeholders.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct SessionSyncSnapshot {
    pub generation: lomo_workspace::WorkspaceGenerationId,
    pub documents: Vec<SyncDocumentFact>,
}

/// A missing time token chooses the creation time at commit. A new document
/// can be created without a prior document fingerprint.
#[derive(Clone, Debug, Eq, PartialEq, Serialize)]
pub struct CreateMemoRequest {
    pub operation_id: OperationId,
    pub relative_path: Option<RelativeWorkspacePath>,
    pub time_token: Option<String>,
    pub content: String,
    pub expected_document_fingerprint: Option<String>,
    pub pinned: bool,
    pub pending_promotes: Vec<PromotePlan>,
    pub chronology_epoch_ms: Option<i64>,
    pub date_format: Option<DateFormat>,
    pub timestamp_format: Option<TimestampFormat>,
}

impl CreateMemoRequest {
    /// Validates the frozen command before it can be persisted or replayed.
    ///
    /// # Errors
    /// Resource-limit when the body exceeds the editable memo budget; validation when the time
    /// token, expected document fingerprint, or document path is malformed — including a path
    /// whose root segment enters a reserved namespace (`media/`, `.lomo/`, the media stage,
    /// trash, or delete-intent roots).
    pub fn validate(&self) -> Result<(), LomoError> {
        validate_memo_body(&self.content)?;
        if let Some(path) = &self.relative_path {
            validate_document_path(path)?;
        }
        if let Some(token) = &self.time_token {
            validate_time_token(token)?;
        }
        if let Some(fingerprint) = &self.expected_document_fingerprint {
            validate_document_fingerprint(fingerprint)?;
        }
        Ok(())
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct CreateMemoResult {
    pub memo_id: MemoId,
    pub commit_result: SafProjectionCommitResult,
}

/// The memo and document the caller actually observed. A document may return
/// to its old bytes after an edit, but the content revision still advances.
#[derive(Clone, Debug, Eq, Hash, Ord, PartialEq, PartialOrd, Serialize)]
pub struct MemoVersion {
    pub id: MemoId,
    pub revision: u64,
    pub fingerprint: String,
}

impl TryFrom<&lomo_store::MemoSummary> for MemoVersion {
    type Error = LomoError;

    fn try_from(summary: &lomo_store::MemoSummary) -> Result<Self, LomoError> {
        Ok(Self {
            id: MemoId::parse(&summary.memo_id)?,
            revision: summary.content_revision,
            fingerprint: summary.file_fingerprint.clone(),
        })
    }
}

impl TryFrom<&SafProjectionCommitResult> for MemoVersion {
    type Error = LomoError;

    fn try_from(receipt: &SafProjectionCommitResult) -> Result<Self, LomoError> {
        Ok(Self {
            id: MemoId::parse(&receipt.memo_id)?,
            revision: receipt.content_revision,
            fingerprint: receipt.file_fingerprint.clone(),
        })
    }
}

impl MemoVersion {
    pub(crate) fn validate(&self) -> Result<(), LomoError> {
        if self.revision == 0 {
            return Err(validation(
                "invalid_content_revision",
                "memo version must be committed",
            ));
        }
        validate_document_fingerprint(&self.fingerprint)
    }

    pub(crate) fn check_revision(
        &self,
        current: &lomo_store::MemoSummary,
    ) -> Result<(), LomoError> {
        if self.revision != current.content_revision || self.id.as_str() != current.memo_id {
            return Err(conflict(
                "stale_snapshot",
                "memo changed since it was displayed",
            ));
        }
        Ok(())
    }

    pub(crate) fn check_snapshot(
        &self,
        current: &lomo_store::MemoSummary,
    ) -> Result<(), LomoError> {
        self.check_revision(current)?;
        if self.fingerprint != current.file_fingerprint {
            return Err(conflict(
                "stale_snapshot",
                "document changed since it was displayed",
            ));
        }
        Ok(())
    }
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize)]
pub struct UpdateMemoRequest {
    pub operation_id: OperationId,
    pub version: MemoVersion,
    pub content: String,
    pub pending_promotes: Vec<PromotePlan>,
}

impl UpdateMemoRequest {
    pub(crate) fn validate(&self) -> Result<(), LomoError> {
        validate_memo_body(&self.content)?;
        self.version.validate()
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct UpdateMemoResult {
    pub commit_result: SafProjectionCommitResult,
    pub file_fingerprint: String,
    pub event_sequence: u64,
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize)]
pub struct DeleteMemoRequest {
    pub operation_id: OperationId,
    pub version: MemoVersion,
    pub trashed_at_ms: Option<i64>,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct DeleteMemoResult {
    pub commit_result: SafProjectionCommitResult,
    pub file_fingerprint: String,
    pub event_sequence: u64,
}

/// A pin timestamp is only meaningful when setting a pin.
#[derive(Clone, Debug, Eq, PartialEq, Serialize)]
#[serde(into = "PinMemoRequestJson")]
pub struct PinMemoRequest {
    operation_id: OperationId,
    memo_id: MemoId,
    pin: PinPolicy,
}

/// The closed pin state of one frozen command.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum PinPolicy {
    /// Clears the pin; no timestamp is meaningful.
    Unpinned,
    /// Sets the pin. `None` lets the session freeze the moment the command is applied.
    Pinned { at_ms: Option<i64> },
}

impl PinPolicy {
    /// Whether this policy sets a pin.
    #[must_use]
    pub const fn is_pinned(self) -> bool {
        matches!(self, Self::Pinned { .. })
    }
}

// Preserve the digest of committed pin commands across upgrades.
#[derive(Serialize)]
struct PinMemoRequestJson {
    operation_id: OperationId,
    memo_id: MemoId,
    pinned: bool,
    pinned_at_ms: Option<i64>,
}

impl From<PinMemoRequest> for PinMemoRequestJson {
    fn from(request: PinMemoRequest) -> Self {
        let (pinned, pinned_at_ms) = match request.pin {
            PinPolicy::Unpinned => (false, None),
            PinPolicy::Pinned { at_ms } => (true, at_ms),
        };
        Self {
            operation_id: request.operation_id,
            memo_id: request.memo_id,
            pinned,
            pinned_at_ms,
        }
    }
}

impl PinMemoRequest {
    /// Builds a pin command, rejecting a pin time the domain cannot represent.
    ///
    /// # Errors
    /// Validation when a pinned state carries a non-positive timestamp.
    pub fn new(
        operation_id: OperationId,
        memo_id: MemoId,
        pin: PinPolicy,
    ) -> Result<Self, LomoError> {
        let request = Self {
            operation_id,
            memo_id,
            pin,
        };
        request.validate()?;
        Ok(request)
    }

    /// Validates the frozen command before it can be persisted or replayed.
    ///
    /// # Errors
    /// Validation when a pinned state carries a non-positive timestamp.
    pub fn validate(&self) -> Result<(), LomoError> {
        if let PinPolicy::Pinned { at_ms: Some(at_ms) } = self.pin
            && at_ms <= 0
        {
            return Err(validation(
                "invalid_pin_timestamp",
                "pin timestamp must be positive",
            ));
        }
        Ok(())
    }

    /// Consumes the command into its verified parts.
    pub(crate) fn into_parts(self) -> (OperationId, MemoId, PinPolicy) {
        (self.operation_id, self.memo_id, self.pin)
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct PinMemoResult {
    pub commit_result: SafProjectionCommitResult,
}

/// Applies the shared editable-memo budget to a command body.
fn validate_memo_body(content: &str) -> Result<(), LomoError> {
    ResourceBudget::check_editable_memo_chars(content.chars().count())
}

/// Rejects a time token the calendar owner cannot resolve.
fn validate_time_token(token: &str) -> Result<(), LomoError> {
    parse_time_token(token)?;
    Ok(())
}

/// Rejects an expected document fingerprint that is not a SHA-256 digest.
fn validate_document_fingerprint(fingerprint: &str) -> Result<(), LomoError> {
    SourceFingerprint::parse(fingerprint)?;
    Ok(())
}

/// Workspace roots a memo document may never occupy: the committed-attachments namespace, the
/// `.lomo` internal tree (trash records, state, journals), and the media lifecycle roots.
const RESERVED_DOCUMENT_ROOTS: [&str; 5] = [
    lomo_workspace::LOMO_DIR_NAME,
    lomo_workspace::GIT_ROOT_NAME,
    lomo_media::STAGE_DIR_NAME,
    lomo_media::MEDIA_TRASH_DIR_NAME,
    lomo_media::MEDIA_DELETE_INTENT_DIR_NAME,
];

pub(crate) fn is_attachment_namespace(path: &str) -> bool {
    lomo_workspace::layout::is_year_media(path)
        || path.split('/').next().is_some_and(|root| {
            matches!(
                root,
                lomo_workspace::MEDIA_ROOT_NAME
                    | lomo_workspace::IMAGES_ROOT_NAME
                    | lomo_workspace::VOICE_ROOT_NAME
            )
        })
}

/// Rejects a memo document path inside a reserved non-document namespace.
///
/// `RelativeWorkspacePath` is already canonical (no empty, `.`, or `..` segments), so the
/// root segment alone identifies the namespace. The error code matches the established
/// document-path contract enforced by `document_plan` downstream — validation here just
/// rejects the same class before any mutation or I/O.
pub(crate) fn validate_document_path(path: &RelativeWorkspacePath) -> Result<(), LomoError> {
    let reserved = path
        .as_str()
        .split('/')
        .next()
        .is_some_and(|root| RESERVED_DOCUMENT_ROOTS.contains(&root));
    let markdown = path
        .as_str()
        .rsplit_once('.')
        .is_some_and(|(_, extension)| extension.eq_ignore_ascii_case("md"));
    if reserved || is_attachment_namespace(path.as_str()) || !markdown {
        return Err(validation(
            "invalid_memo_document_path",
            "memo commands require a Markdown path outside control directories",
        ));
    }
    Ok(())
}
