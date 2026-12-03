//! Resource limits for stage-5 durable sync surfaces (fail closed, never clamp).

/// Maximum path intents in one durable action page.
pub const MAX_ACTION_PAGE_ITEMS: usize = 512;

/// Maximum conflict records in one page.
pub const MAX_CONFLICT_PAGE_ITEMS: usize = 100;

/// Maximum UTF-8 bytes for a single sync path string.
pub const MAX_SYNC_PATH_BYTES: usize = 1_024;

/// Maximum durable session / baseline record body size (1 MiB).
pub const MAX_DURABLE_RECORD_BYTES: usize = 1_048_576;

/// Maximum conflict candidate artifact body (1 MiB host hermetic).
pub const MAX_CONFLICT_ARTIFACT_BYTES: usize = 1_048_576;

/// Baseline shard count (first byte of path digest).
pub const BASELINE_SHARD_COUNT: usize = 256;

/// Sync durable tree schema version.
pub const SYNC_DURABLE_SCHEMA: u32 = 1;

/// Maximum single object body streamed through the `WebDAV` adapter (32 MiB host slice).
pub const MAX_WEBDAV_OBJECT_BYTES: usize = 32 * 1_048_576;

/// Maximum directory nesting depth for recursive Depth=1 traversal.
pub const MAX_WEBDAV_TRAVERSAL_DEPTH: usize = 64;

/// Maximum remote entries collected into one hermetic snapshot pass.
pub const MAX_WEBDAV_SNAPSHOT_ENTRIES: usize = MAX_ACTION_PAGE_ITEMS;

/// Maximum single object body streamed through the S3 adapter (32 MiB host slice).
pub const MAX_S3_OBJECT_BYTES: usize = 32 * 1_048_576;

/// Maximum keys collected into one hermetic S3 snapshot pass.
pub const MAX_S3_SNAPSHOT_ENTRIES: usize = MAX_ACTION_PAGE_ITEMS;

/// Maximum `ListObjectsV2` response body (2 MiB).
pub const MAX_S3_LIST_BODY_BYTES: usize = 2 * 1_048_576;

/// Multipart part size default (8 MiB) for host hermetic resume slice.
pub const S3_MULTIPART_PART_BYTES: usize = 8 * 1_048_576;

/// Maximum concurrent multipart parts tracked for one object in host slice.
pub const MAX_S3_MULTIPART_PARTS: usize = 10_000;

/// Durable multipart session time-to-live (7 days).
///
/// A durable record older than this is expired: resume aborts the remote upload and
/// clears the record instead of reusing a stale `upload_id`.
pub const S3_MULTIPART_SESSION_TTL_MILLIS: u64 = 7 * 24 * 60 * 60 * 1_000;

/// Host scale contract path count (10k-class hermetic streaming).
pub const SCALE_HOST_PATH_COUNT: usize = 10_000;

/// Maximum intents in one whole-batch (Git tree/commit) publish.
///
/// A Git commit is one CAS of the whole tree. Per-path HTTP adapters page their actions
/// independently of this limit.
pub const MAX_WHOLE_BATCH_INTENTS: usize = 100_000;
