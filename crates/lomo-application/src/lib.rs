#![deny(unsafe_code)]

pub mod archive_cmd;
mod archive_handoff;
pub use archive_cmd::restore_archive_volumes_with_control;
pub use lomo_archive::restore_volumes as restore_archive_volumes;
pub mod attachment_lookup;
pub mod calendar;
mod config;
pub mod csprng;
mod document_plan;
mod draft;
pub mod error;
mod exchange_io;
mod image_preview;
mod intent;
mod intent_payload;
mod legacy_migration;
pub mod library_transfer;
mod lifecycle;
mod lock;
pub mod media_index;
mod media_plan;
pub mod media_sweep;
mod paging;
mod private_io;
pub mod rebuild;
mod rebuild_incremental;
mod record_plan;
pub mod reminder_cmd;
mod resource;
mod review;
pub mod search;
pub mod search_excerpt;
mod session;
mod statistics;
mod stats_query;
mod storage_executor;
mod sync_media;
mod sysfs;
mod tasks;
mod transaction;
mod types;
mod workspace_io;
mod workspace_layout;
pub use workspace_layout::{
    WorkspaceLayoutDestination, WorkspaceLayoutHealth, WorkspaceLayoutMigrationPhase,
    WorkspaceLayoutMigrationProgress,
};
mod write_batch;
mod write_behind;
pub use write_behind::WriteConvergence;

pub use config::WorkspaceSessionConfig;
pub use draft::GuardedDraftBody;
pub use lifecycle::{
    EmptyTrashError, EmptyTrashRequest, EmptyTrashResult, PermanentDeleteManyRequest,
    PermanentDeleteManyResult, PermanentDeleteManyTarget, RestoreRevisionRequest, TrashAction,
    TrashMemoRequest,
};
pub use lomo_core::{
    CapabilityToken, ErrorCategory, LomoError, OperationId, PageSize, RelativeWorkspacePath,
};
pub use lomo_media::{ImagePreview, ImagePreviewTier};
pub use lomo_store::{
    GalleryPage, GalleryRow, MemoFilters, MemoPage, MemoQuery, MemoQueryStart, MemoSnapshot,
    MemoSort, MemoSortField, MemoSummary, MemoWindowSides, PageCursor, PlannedAlarm, ReminderPlan,
    SearchIndexStats, SortDirection, TagSelectionMode,
};
pub use lomo_workspace::{
    MemoId, WorkspaceGenerationId, WorkspaceRootId, load_or_mint_workspace_generation,
    load_workspace_generation,
};
pub use media_index::{AttachmentIndexStats, AttachmentObservation, DraftEvidenceStats};
pub use media_plan::ReceivedAttachment;
pub use paging::ProjectionQueryStats;
pub use search::{SearchHit, SearchMode, SearchOutcome, SearchPage, SearchRequest};
pub use session::{
    AcceptedCreate, MAX_PREVIEW_RENDER_BATCH_SIZE, MemoPreviewRenderOutcome,
    MemoPreviewRenderRequest, WithdrawnCreate, WorkspaceSession,
};
pub use statistics::{
    DayOfWeek, MemoStatistics, MemoTagCount, StatisticsError, StatisticsMemoFact,
    StatisticsSnapshot, calculate_statistics,
};
pub use storage_executor::WorkspaceStorageExecutor;
pub use tasks::{TaskItem, TaskPage, TaskTarget};
pub use types::{
    CreateMemoRequest, CreateMemoResult, DeleteMemoRequest, DeleteMemoResult, MemoVersion,
    PinMemoRequest, PinMemoResult, PinPolicy, SessionSyncSnapshot, SyncDocumentFact,
    UpdateMemoRequest, UpdateMemoResult,
};
