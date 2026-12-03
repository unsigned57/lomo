//! Workspace document model for stage-2 / stage-5 identity surfaces.
//!
//! Owns constrained source types (P2-01), the unified Lomo/Thino/plain Markdown document parse
//! (P2-02), `RenderDocumentV1` projection (P2-03), pure document patch planning (P2-04),
//! multi-phase scan/document engine job drivers (P2-05), and stage-5 durable identity / codec /
//! history-state v2 / one-shot migration (P5-01). Production dual-stack switch remains P2-09 /
//! P5-13 respectively.

#![deny(unsafe_code)]

mod attachment_lookup;
mod attachment_remap;
mod attachments;
mod conflict_merge;
mod document;
pub mod header;
mod history_v2;
mod identity;
pub mod jobs;
pub mod layout;
mod limits;
mod lomo_record;
mod memo_identity;
mod memo_locator;
mod migration_v2;
mod parse;
mod patch;
mod reminder;
mod render;
mod source;
mod tags;
mod trash;
mod types;

pub use attachment_lookup::{
    ATTACHMENT_LOOKUP_DIRS, AttachmentResolution, resolve_attachment_listing,
};
pub use attachment_remap::{
    AttachmentBasename, AttachmentDestinationLookup, AttachmentDestinationMapping,
    normalize_attachment_reference, remap_attachment_destinations, rewrite_with_attachment_lookup,
};
pub use attachments::{
    ImageDest, MediaClass, Url, attachment_media_class, canonical_attachment_keys,
    canonical_attachment_path, is_audio_attachment_destination, is_external_attachment_destination,
    projected_attachment_destination,
};
pub use conflict_merge::merge_memo_shard_by_identity;
pub use document::{DocumentFormat, WorkspaceDocument, WorkspaceMemo};
pub use history_v2::{
    HISTORY_RETENTION_REVISIONS, HistoryHead, HistoryRevisionV2, HistoryTombstone, RevisionId,
    StateHead, StateRevisionCreate, StateRevisionV2, history_head_path, history_revision_path,
    history_tombstone_path, migrate_memo_history_chain, order_v1_history_for_migration,
    prune_history_with_tombstones, read_history_revision, retention_keep_set, revisions_to_prune,
    state_head_path, state_revision_path, validate_parent_closure, workspace_history_root,
    write_history_head, write_history_revision, write_history_tombstone, write_state_head,
    write_state_revision,
};
pub use identity::{
    RemoteDatasetId, RemoteIdentityDigest, WORKSPACE_GENERATION_ID_BYTES, WorkspaceGenerationId,
    load_or_mint_workspace_generation, load_workspace_generation, mint_new_workspace_generation,
    mint_reminder_embedded_id, persist_workspace_generation,
};
pub use layout::{
    GIT_ROOT_NAME, IMAGES_ROOT_NAME, LEGACY_TRASH_ROOT_NAME, LOMO_DIR_NAME, LOMO_REMOTE_ROOT_NAME,
    LOMO_SQLITE_ROOT_NAME, LomoLayoutVersion, MEDIA_ROOT_NAME, MEMO_ROOT_NAME, SessionLayout,
    SessionStateLayout, VOICE_ROOT_NAME, WorkspaceLayout, WorkspaceLayoutMode,
    write_layout_head_v2,
};
pub use limits::{
    MAX_EDITABLE_MEMO_UTF8_CHARS, MAX_INLINE_RENDER_UTF8_BYTES, MAX_IR_STRING_UTF8_BYTES,
    MAX_RENDER_DOCUMENT_NODES, MAX_SEMANTIC_NESTING_DEPTH, MAX_WORKSPACE_SCAN_PAGE_SIZE,
    ResourceBudget,
};
pub use lomo_core::hex_encode;
pub use lomo_record::{
    HistorySnapshotV1, LOMO_CODEC_SCHEMA, LOMO_MAGIC, LOMO_MAX_PAYLOAD_BYTES,
    LOMO_MAX_RECORD_BYTES, LomoPayload, LomoRecord, LomoRecordKind, decode_record, encode_record,
    history_record_filename, isolate_corrupt_record, read_record, write_record_atomic,
};
pub use memo_identity::{
    IdentityPatchOutcome, MAX_RETAINED_OPERATIONS, MemoBinding, MemoIdentityChange,
    MemoIdentityConflict, MemoIdentityMap, MemoIdentityOperation, memo_identity_record_path,
};
pub use memo_locator::{MemoId, MemoLocator, WorkspaceRootId};
pub use migration_v2::{
    MigrationAction, MigrationCrashPoint, MigrationResult, all_migration_actions,
    migrate_history_state_v1_to_v2, migrate_history_state_v1_to_v2_with_crash,
    write_v1_history_for_test, write_v1_state_for_test,
};
pub use parse::{extract_memo_body_from_raw, parse_workspace_document};
pub use patch::{DocumentPatchCommand, DocumentPatchPlan, plan_document_patch};
pub use reminder::{ReminderRef, ReminderReference};
pub use render::{
    DEFAULT_REMINDER_INTERVAL_MINUTES, RENDER_DOCUMENT_SCHEMA_V1, ReminderRecurrence,
    ReminderTokenFacts, ReminderTokenMutation, RenderBlock, RenderDocumentV1, RenderInline,
    RenderListItem, RenderTableCell, SemanticFact, SemanticFactKind, TableAlignment,
    build_reminder_token, plan_reminder_token_mutation, project_markdown_facts,
    reminder_token_facts, render_markdown,
};
pub use source::{
    BomKind, ByteSpan, DominantNewline, NewlineKind, SourceBytes, SourceFingerprint,
    SourceTextState, TrailingState,
};
pub use trash::{
    TRASH_RECORD_DIRECTORY, TRASH_RECORD_SCHEMA_VERSION, TrashRecordCreate, TrashRecordV1,
    decode_trash_record, encode_trash_record, is_trash_record_path, read_trash_record,
    trash_record_path_matches_identity, trash_record_relative_path, write_trash_record_atomic,
};
pub use types::{MemoIdentity, WorkspaceRelativePath};

pub use jobs::{
    DOCUMENT_COMMAND_DRIVER_KIND, DocumentCommandDriver, DocumentCommandKind,
    DocumentCommandRequest, DocumentCommandResult, DocumentExpectedState, DocumentHistoryWrite,
    DocumentMemoFacts, HISTORY_SCAN_DRIVER_KIND, HistoryRevisionSummary, HistoryScanDriver,
    HistoryScanPage, HistoryScanRequest, SCAN_DRIVER_KIND, ScanDriver, TRASH_COMMAND_DRIVER_KIND,
    TRASH_SCAN_DRIVER_KIND, TrashCommandDriver, TrashCommandKind, TrashCommandRequest,
    TrashCommandResult, TrashMemoSummary, TrashScanDriver, TrashScanPage, TrashScanRequest,
    WorkspaceMemoContentReference, WorkspaceMemoSummary, WorkspaceScanPage, WorkspaceScanRequest,
    workspace_driver_registry,
};
