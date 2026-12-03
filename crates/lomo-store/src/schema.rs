//! Schema constants and DDL for the rebuildable `SQLite` projection.

/// Durable `SQLite` schema version (`PRAGMA user_version` and owner identity).
pub const STORE_SCHEMA_VERSION: u32 = 32;

pub const EXTERNAL_CONTENT_SCHEMA_VERSION: u32 = 20;

/// Transactional search-changelog table and triggers that record dirty `memo_id` values
/// inside every SQLite projection mutation without touching Tantivy at write time.
pub const SEARCH_CHANGELOG_DDL: &str = r"
CREATE TABLE IF NOT EXISTS search_changelog (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    memo_id TEXT NOT NULL
);
CREATE TRIGGER IF NOT EXISTS memo_search_changelog_insert AFTER INSERT ON memo BEGIN
    INSERT INTO search_changelog(memo_id) VALUES (NEW.memo_id);
END;
CREATE TRIGGER IF NOT EXISTS memo_search_changelog_delete AFTER DELETE ON memo BEGIN
    INSERT INTO search_changelog(memo_id) VALUES (OLD.memo_id);
END;
CREATE TRIGGER IF NOT EXISTS memo_search_changelog_update AFTER UPDATE OF
    source_path, has_todo, has_url, has_attachment,
    is_pinned, is_trashed, created_at_ms, updated_at_ms, body, pending_operation_id
ON memo BEGIN
    INSERT INTO search_changelog(memo_id) VALUES (NEW.memo_id);
END;
CREATE TRIGGER IF NOT EXISTS memo_tag_search_changelog_insert AFTER INSERT ON memo_tag BEGIN
    INSERT INTO search_changelog(memo_id) VALUES (NEW.memo_id);
END;
CREATE TRIGGER IF NOT EXISTS memo_tag_search_changelog_delete AFTER DELETE ON memo_tag BEGIN
    INSERT INTO search_changelog(memo_id) VALUES (OLD.memo_id);
END;
";

/// Tokenizer version embedded in Tantivy watermarks and `PageCursor`.
pub const TOKENIZER_VERSION: u32 = 2;

/// Default busy timeout applied on every open.
pub const BUSY_TIMEOUT_MS: u32 = 5_000;

/// Logical table names owned solely by this crate.
pub mod tables {
    pub const MEMO: &str = "memo";
    pub const TAG: &str = "tag";
    pub const MEMO_TAG: &str = "memo_tag";
    pub const ATTACHMENT_REF: &str = "attachment_ref";
    pub const MEMO_PIN: &str = "memo_pin";
    pub const MEMO_TRASH: &str = "memo_trash";
    pub const REVISION_INDEX: &str = "revision_index";
    pub const STATS: &str = "stats";
    pub const REBUILD_CHECKPOINT: &str = "rebuild_checkpoint";
    pub const ENGINE_DIAGNOSTIC: &str = "engine_diagnostic";
    pub const LOCAL_JOB: &str = "local_job";
    pub const STORE_META: &str = "store_meta";
    pub const SAF_MUTATION_OPERATION: &str = "saf_mutation_operation";
    pub const FILE_LISTING: &str = "file_listing";
    pub const HISTORY_ATTACHMENT_REF: &str = "history_attachment_ref";
    pub const PURGED_MEMO: &str = "purged_memo";
    pub const SEARCH_CHANGELOG: &str = "search_changelog";
    pub const SAF_DOC_CACHE: &str = "saf_doc_cache";
}

/// Full live schema DDL for an empty projection.
#[must_use]
pub fn schema_v1_ddl() -> String {
    schema_tables_ddl() + &projection_indexes_and_triggers_ddl()
}

/// Tables and primary keys required while importing a replacement projection.
#[expect(clippy::too_many_lines, reason = "DDL is a single schema document")]
pub fn schema_tables_ddl() -> String {
    format!(
        r"
CREATE TABLE {memo} (
    rowid INTEGER PRIMARY KEY NOT NULL,
    memo_id TEXT NOT NULL UNIQUE,
    source_path TEXT NOT NULL,
    time_part TEXT NOT NULL DEFAULT '',
    source_start INTEGER NOT NULL DEFAULT 0,
    source_end INTEGER NOT NULL DEFAULT 0,
    file_fingerprint TEXT NOT NULL,
    has_todo INTEGER NOT NULL DEFAULT 0,
    has_open_todo INTEGER NOT NULL DEFAULT 0,
    has_url INTEGER NOT NULL DEFAULT 0,
    has_attachment INTEGER NOT NULL DEFAULT 0,
    -- Materialized lifecycle bits.  The companion tables retain timestamps/history, while these
    -- columns are the indexed read projection used by every bounded query.
    is_pinned INTEGER NOT NULL DEFAULT 0,
    is_trashed INTEGER NOT NULL DEFAULT 0,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL,
    body_preview TEXT NOT NULL DEFAULT '',
    review_hash INTEGER NOT NULL DEFAULT 0,
    body BLOB,
    word_count INTEGER NOT NULL DEFAULT 0,
    char_count INTEGER NOT NULL DEFAULT 0,
    reminders_json TEXT NOT NULL DEFAULT '[]',
    image_urls_json TEXT NOT NULL DEFAULT '[]',
    content_revision INTEGER NOT NULL DEFAULT 0,
    pending_operation_id TEXT
);

CREATE TABLE {tag} (
    id INTEGER PRIMARY KEY NOT NULL,
    name TEXT NOT NULL UNIQUE
);

CREATE TABLE {memo_tag} (
    memo_id TEXT NOT NULL REFERENCES {memo}(memo_id) ON DELETE CASCADE,
    tag_id INTEGER NOT NULL REFERENCES {tag}(id) ON DELETE CASCADE,
    PRIMARY KEY (memo_id, tag_id)
);

CREATE TABLE {attachment_ref} (
    id INTEGER PRIMARY KEY NOT NULL,
    memo_id TEXT NOT NULL REFERENCES {memo}(memo_id) ON DELETE CASCADE,
    relative_path TEXT NOT NULL,
    UNIQUE (memo_id, relative_path)
);

CREATE TABLE {memo_pin} (
    memo_id TEXT PRIMARY KEY NOT NULL REFERENCES {memo}(memo_id) ON DELETE CASCADE,
    pinned_at_ms INTEGER NOT NULL
);

CREATE TABLE {memo_trash} (
    memo_id TEXT PRIMARY KEY NOT NULL REFERENCES {memo}(memo_id) ON DELETE CASCADE,
    trashed_at_ms INTEGER NOT NULL,
    -- Canonical digest over the durable record's recoverable facts (body, claimed
    -- fingerprint, chronology, tags, body-extracted attachment keys, flags, reminders,
    -- timestamp). The reconcile gate compares it so a rewritten record can never
    -- certify as unchanged under a stable claimed fingerprint.
    record_digest TEXT NOT NULL DEFAULT ''
);

CREATE TABLE {revision_index} (
    memo_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    history_record_id TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL,
    content BLOB,
    file_fingerprint TEXT,
    PRIMARY KEY (memo_id, history_record_id)
);

CREATE TABLE {stats} (
    key TEXT PRIMARY KEY NOT NULL,
    value_i64 INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE {rebuild_checkpoint} (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    phase TEXT NOT NULL,
    scanned INTEGER NOT NULL DEFAULT 0,
    total_hint INTEGER NOT NULL DEFAULT 0,
    payload_json TEXT NOT NULL DEFAULT '{{}}',
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE {engine_diagnostic} (
    id INTEGER PRIMARY KEY NOT NULL,
    code TEXT NOT NULL,
    detail TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL
);

CREATE TABLE {local_job} (
    job_id TEXT PRIMARY KEY NOT NULL,
    kind TEXT NOT NULL,
    state TEXT NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE {store_meta} (
    key TEXT PRIMARY KEY NOT NULL,
    value TEXT NOT NULL
);

CREATE TABLE {saf_mutation_operation} (
    operation_id TEXT PRIMARY KEY NOT NULL,
    mutation_digest TEXT NOT NULL,
    memo_id TEXT NOT NULL,
    core_revision INTEGER NOT NULL,
    event_sequence INTEGER NOT NULL,
    content_revision INTEGER NOT NULL,
    file_fingerprint TEXT NOT NULL,
    -- Present for batch permanent-delete operations; NULL means the operation predates the
    -- replay-facts contract and must not be replayed as if it had an empty reminder set.
    reminder_ids_json TEXT
);

-- Verified listing rows committed alongside the projection facts they describe. The next
-- reconcile diffs the current listing against this snapshot to scope work to changed paths.
CREATE TABLE {file_listing} (
    path TEXT PRIMARY KEY NOT NULL,
    digest TEXT NOT NULL
);

-- Attachment references materialized from durable history revisions. Orphan protection reads
-- these rows instead of re-parsing retained revision bodies on every observation.
CREATE TABLE {history_attachment_ref} (
    memo_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    relative_path TEXT NOT NULL,
    PRIMARY KEY (memo_id, revision, relative_path)
);

-- Durable purge tombstones admit trash-record suppression and owner resolution without decoding
-- every `.lomo/purged` record on each reconcile.
CREATE TABLE {purged_memo} (
    memo_id TEXT PRIMARY KEY NOT NULL
);

INSERT INTO {stats}(key, value_i64) VALUES
    ('memo_count', 0),
    ('pinned_count', 0),
    ('trashed_count', 0),
    ('tag_count', 0);

INSERT INTO {store_meta}(key, value) VALUES
    ('tokenizer_version', '{tokenizer_version}'),
    ('high_water_revision', '0'),
    ('event_sequence', '0');
",
        memo = tables::MEMO,
        tag = tables::TAG,
        memo_tag = tables::MEMO_TAG,
        attachment_ref = tables::ATTACHMENT_REF,
        memo_pin = tables::MEMO_PIN,
        memo_trash = tables::MEMO_TRASH,
        revision_index = tables::REVISION_INDEX,
        stats = tables::STATS,
        rebuild_checkpoint = tables::REBUILD_CHECKPOINT,
        engine_diagnostic = tables::ENGINE_DIAGNOSTIC,
        local_job = tables::LOCAL_JOB,
        store_meta = tables::STORE_META,
        saf_mutation_operation = tables::SAF_MUTATION_OPERATION,
        file_listing = tables::FILE_LISTING,
        history_attachment_ref = tables::HISTORY_ATTACHMENT_REF,
        purged_memo = tables::PURGED_MEMO,
        tokenizer_version = TOKENIZER_VERSION,
    ) + MIGRATE_V23_TO_V24_DDL
        + crate::media_index::MEDIA_INDEX_DDL
        + crate::listing_watermark::DIR_WATERMARK_DDL
        + crate::sync_file_cache::SYNC_FILE_DIGEST_DDL
}

pub fn projection_indexes_and_triggers_ddl() -> String {
    String::from(
        r"
-- Query order and lifecycle predicates are served by the projection itself.  Keeping the
-- lifecycle bit first lets SQLite seek the active/pinned run before applying the keyset bound.
CREATE INDEX idx_memo_active_pinned_created
    ON memo(is_trashed, is_pinned DESC, created_at_ms DESC, memo_id DESC);
CREATE INDEX idx_memo_active_pinned_updated
    ON memo(is_trashed, is_pinned DESC, updated_at_ms DESC, created_at_ms DESC, memo_id DESC);
CREATE INDEX idx_memo_source_path ON memo(source_path, memo_id);
CREATE INDEX idx_memo_created ON memo(created_at_ms, memo_id);
CREATE INDEX idx_memo_updated ON memo(updated_at_ms, memo_id);
CREATE INDEX idx_memo_gallery
    ON memo(is_pinned DESC, created_at_ms DESC, memo_id DESC)
    WHERE is_trashed = 0 AND has_attachment = 1 AND image_urls_json <> '[]';
CREATE INDEX idx_memo_empty_time_part
    ON memo(memo_id)
    WHERE time_part = '';
CREATE INDEX idx_revision_record ON revision_index(history_record_id);

",
    ) + INCREMENTAL_STATS_DDL
        + MIGRATE_V16_TO_V17_DDL
        + SEARCH_CHANGELOG_DDL
        + MIGRATE_V22_TO_V23_REVISION_DDL
        + MIGRATE_V22_TO_V23_DDL
        + crate::statistics_projection::STATISTICS_PROJECTION_DDL
        + REVIEW_INDEX_DDL
        + ATTACHMENT_PAGE_INDEX_DDL
}

/// Additive v1 -> v2 migration for durable SAF projection mutation replay.
pub const MIGRATE_V1_TO_V2_DDL: &str = r"
CREATE TABLE saf_mutation_operation (
    operation_id TEXT PRIMARY KEY NOT NULL,
    mutation_digest TEXT NOT NULL,
    memo_id TEXT NOT NULL,
    core_revision INTEGER NOT NULL,
    event_sequence INTEGER NOT NULL,
    content_revision INTEGER NOT NULL,
    file_fingerprint TEXT NOT NULL
);
PRAGMA user_version = 2;
";

/// Additive v2 -> v3 migration for Rust-parsed reminder projection facts.
pub const MIGRATE_V2_TO_V3_DDL: &str = r"
ALTER TABLE memo ADD COLUMN reminders_json TEXT NOT NULL DEFAULT '[]';
PRAGMA user_version = 3;
";

/// Additive v3 -> v4 migration for complete app-private SAF memo snapshots.
///
/// Existing rows deliberately remain `NULL`: the old schema never persisted the source bytes, so
/// inventing an empty body would turn an incomplete projection into false readable state. Resetting
/// the projection revision to zero prevents read admission until the next verified SAF rebuild
/// fills every row and publishes one complete revision.
pub const MIGRATE_V3_TO_V4_DDL: &str = r"
ALTER TABLE memo ADD COLUMN body TEXT;
UPDATE store_meta SET value = '0' WHERE key = 'high_water_revision';
PRAGMA user_version = 4;
";

/// Additive v4 -> v5 migration for complete bounded history pages from the local projection.
/// Existing rows stay incomplete instead of inventing an empty revision body.
pub const MIGRATE_V4_TO_V5_DDL: &str = r"
ALTER TABLE revision_index ADD COLUMN content TEXT;
ALTER TABLE revision_index ADD COLUMN file_fingerprint TEXT;
PRAGMA user_version = 5;
";

/// Additive v5 -> v6 migration for pending create projections published before durable I/O.
///
/// `pending_operation_id` marks a memo row whose workspace bytes are not yet durable. It is owned
/// by the begin/complete/rollback lifecycle and is swept on open, so the column carries no durable
/// facts and needs no backfill.
pub const MIGRATE_V5_TO_V6_DDL: &str = r"
ALTER TABLE memo ADD COLUMN pending_operation_id TEXT;
PRAGMA user_version = 6;
";

/// Additive v6 -> v7 migration for materialized memo word/character statistics.
///
/// Existing rows cannot invent counts from bodies the row no longer holds, so the columns default
/// to zero and `high_water_revision` resets to force one verified rebuild that backfills every row
/// before the projection is admitted again (same contract as the v3 -> v4 body backfill).
pub const MIGRATE_V6_TO_V7_DDL: &str = r"
ALTER TABLE memo ADD COLUMN word_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE memo ADD COLUMN char_count INTEGER NOT NULL DEFAULT 0;
UPDATE store_meta SET value = '0' WHERE key = 'high_water_revision';
PRAGMA user_version = 7;
";

/// Additive v7 -> v8 migration for indexed lifecycle projection bits.
///
/// The pin/trash relation tables remain durable timestamp records; their membership is copied into
/// the memo row so query predicates and ordering never execute per-row correlated EXISTS clauses.
/// Resetting the high-water revision forces a verified rebuild if a partially migrated database is
/// encountered before the backfill completes.
pub const MIGRATE_V7_TO_V8_DDL: &str = r"
ALTER TABLE memo ADD COLUMN is_pinned INTEGER NOT NULL DEFAULT 0;
ALTER TABLE memo ADD COLUMN is_trashed INTEGER NOT NULL DEFAULT 0;
UPDATE memo SET is_pinned = CASE WHEN EXISTS(SELECT 1 FROM memo_pin WHERE memo_pin.memo_id = memo.memo_id) THEN 1 ELSE 0 END;
UPDATE memo SET is_trashed = CASE WHEN EXISTS(SELECT 1 FROM memo_trash WHERE memo_trash.memo_id = memo.memo_id) THEN 1 ELSE 0 END;
CREATE INDEX idx_memo_active_pinned_created
    ON memo(is_trashed, is_pinned DESC, created_at_ms DESC, memo_id DESC);
CREATE INDEX idx_memo_active_pinned_updated
    ON memo(is_trashed, is_pinned DESC, updated_at_ms DESC, created_at_ms DESC, memo_id DESC);
CREATE INDEX idx_memo_source_path ON memo(source_path, memo_id);
CREATE INDEX idx_memo_created ON memo(created_at_ms, memo_id);
CREATE INDEX idx_memo_updated ON memo(updated_at_ms, memo_id);
PRAGMA user_version = 8;
";

/// Additive v8 -> v9 migration for durable batch-delete reminder replay facts.
///
/// Historical SAF operation rows remain `NULL`: their reminder set was never persisted, so a
/// replay cannot safely claim that no alarms need cancellation. New batch rows always write a
/// structured JSON array before the projection transaction commits.
pub const MIGRATE_V8_TO_V9_DDL: &str = r"
ALTER TABLE saf_mutation_operation ADD COLUMN reminder_ids_json TEXT;
PRAGMA user_version = 9;
";

/// History generations order revisions; content-addressed IDs distinguish concurrent branches.
pub const MIGRATE_V9_TO_V10_DDL: &str = r"
ALTER TABLE revision_index RENAME TO revision_index_v9;
CREATE TABLE revision_index (
    memo_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    history_record_id TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL,
    content TEXT,
    file_fingerprint TEXT,
    PRIMARY KEY (memo_id, history_record_id)
);
INSERT INTO revision_index SELECT * FROM revision_index_v9;
DROP TABLE revision_index_v9;
PRAGMA user_version = 10;
";

/// Additive v10 -> v11 migration for reconcile-scoping derived tables.
///
/// `file_listing` snapshots start empty on upgraded databases, so the persisted listing digest
/// is discarded: the next reconcile must rescan once to repopulate the snapshot rather than
/// diffing an unchanged listing against a baseline that does not exist.
pub const MIGRATE_V10_TO_V11_DDL: &str = r"
CREATE TABLE file_listing (
    path TEXT PRIMARY KEY NOT NULL,
    digest TEXT NOT NULL
);
CREATE TABLE history_attachment_ref (
    memo_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    relative_path TEXT NOT NULL,
    PRIMARY KEY (memo_id, revision, relative_path)
);
CREATE TABLE purged_memo (
    memo_id TEXT PRIMARY KEY NOT NULL
);
CREATE INDEX idx_revision_record ON revision_index(history_record_id);
DELETE FROM store_meta WHERE key = 'workspace_listing_digest';
PRAGMA user_version = 11;
";

/// Additive v11 -> v12 migration for trash-record content attestation.
///
/// Existing `memo_trash` rows predate the digest column and keep `''`: the reconcile gate's
/// attestation compare can never match an empty digest, so the next gated pass materializes
/// once and repopulates the real digest — a certified stale membership row is impossible.
pub const MIGRATE_V11_TO_V12_DDL: &str = r"
ALTER TABLE memo_trash ADD COLUMN record_digest TEXT NOT NULL DEFAULT '';
PRAGMA user_version = 12;
";

/// Additive v12 -> v13 migration: re-verification of every committed state-head listing row.
///
/// `file_listing` rows under the state-heads directory are dropped — not just rows that can
/// be proven non-canonical, because the committed table stores path and digest only, never
/// the head body's claimed identity. Every head therefore re-diffs once and passes the
/// naming-authority gate the reconcile now enforces: a duplicate head an older build
/// absorbed into the baseline is evicted instead of staying invisible after the tip it
/// shadows moves. The persisted listing digest goes with them so the next reconcile cannot
/// short-circuit on a baseline whose rows are no longer there.
pub const MIGRATE_V12_TO_V13_DDL: &str = r"
DELETE FROM file_listing WHERE path LIKE '.lomo/state/v2/heads/%';
DELETE FROM store_meta WHERE key = 'workspace_listing_digest';
PRAGMA user_version = 13;
";

/// Additive v13 -> v14 migration: heal `has_todo` false negatives.
///
/// Builds whose renderer dropped `TaskListMarker` events inside loose lists (the dated-file
/// shape, where blank-line-separated memos share one loose list) committed `has_todo = 0`
/// for task-bearing memos. The reconcile gate certifies on
/// `(memo_id, file_fingerprint, is_trashed)` only, so those rows persist across
/// content-identical mounts. The persisted `body` is the committed fact source: one pass
/// re-derives the flag with the exact marker spellings `project_content_facts` recognizes.
/// Only 0 -> 1 repairs are possible — a `NULL` legacy body stays unreadable rather than
/// inventing facts, and unmarked rows are untouched.
pub const MIGRATE_V13_TO_V14_DDL: &str = r"
UPDATE memo SET has_todo = 1
WHERE has_todo = 0 AND body IS NOT NULL
  AND (instr(body, '- [ ]') > 0 OR instr(body, '- [x]') > 0);
PRAGMA user_version = 14;
";

/// v14 -> v15 reprojects preview and link facts from persisted bodies inside the upgrade transaction.
/// The Rust migration uses the canonical preview/render owners instead of duplicating parsers in SQL.
pub const MIGRATE_V14_TO_V15_DDL: &str = "PRAGMA user_version = 15;";

/// Row-local aggregate maintenance shared by fresh projections and the v16 migration.
/// Trigger effects share the publication transaction, including rollback and cascaded deletes.
pub const INCREMENTAL_STATS_DDL: &str = r"
UPDATE stats SET value_i64 = (SELECT COUNT(*) FROM memo) WHERE key='memo_count';
UPDATE stats SET value_i64 = (SELECT COUNT(*) FROM memo WHERE is_pinned=1) WHERE key='pinned_count';
UPDATE stats SET value_i64 = (SELECT COUNT(*) FROM memo WHERE is_trashed=1) WHERE key='trashed_count';
UPDATE stats SET value_i64 = (SELECT COUNT(*) FROM tag) WHERE key='tag_count';
CREATE TRIGGER memo_stats_insert AFTER INSERT ON memo BEGIN
    UPDATE stats SET value_i64=value_i64+1 WHERE key='memo_count';
    UPDATE stats SET value_i64=value_i64+NEW.is_pinned WHERE key='pinned_count';
    UPDATE stats SET value_i64=value_i64+NEW.is_trashed WHERE key='trashed_count';
END;
CREATE TRIGGER memo_stats_delete AFTER DELETE ON memo BEGIN
    UPDATE stats SET value_i64=value_i64-1 WHERE key='memo_count';
    UPDATE stats SET value_i64=value_i64-OLD.is_pinned WHERE key='pinned_count';
    UPDATE stats SET value_i64=value_i64-OLD.is_trashed WHERE key='trashed_count';
END;
CREATE TRIGGER memo_stats_update AFTER UPDATE OF is_pinned, is_trashed ON memo BEGIN
    UPDATE stats SET value_i64=value_i64+NEW.is_pinned-OLD.is_pinned WHERE key='pinned_count';
    UPDATE stats SET value_i64=value_i64+NEW.is_trashed-OLD.is_trashed WHERE key='trashed_count';
END;
CREATE TRIGGER tag_stats_insert AFTER INSERT ON tag BEGIN
    UPDATE stats SET value_i64=value_i64+1 WHERE key='tag_count';
END;
CREATE TRIGGER tag_stats_delete AFTER DELETE ON tag BEGIN
    UPDATE stats SET value_i64=value_i64-1 WHERE key='tag_count';
END;
PRAGMA user_version = 16;
";

/// Narrow partitions keep startup recovery and reminder planning independent of library size.
pub const MIGRATE_V16_TO_V17_DDL: &str = r"
CREATE INDEX idx_memo_pending_operation ON memo(pending_operation_id)
    WHERE pending_operation_id IS NOT NULL;
CREATE INDEX idx_memo_reminders ON memo(memo_id, reminders_json)
    WHERE is_trashed=0 AND pending_operation_id IS NULL AND reminders_json!='[]';
PRAGMA user_version = 17;
";

/// Additive v17 -> v18 migration: persist file-native header `time_part` per memo and force one
/// verified rebuild so existing rows populate `time_part` from workspace Markdown headers.
pub const MIGRATE_V17_TO_V18_DDL: &str = r"
ALTER TABLE memo ADD COLUMN time_part TEXT NOT NULL DEFAULT '';
UPDATE store_meta SET value = '0' WHERE key = 'high_water_revision';
DELETE FROM store_meta WHERE key = 'workspace_listing_digest';
PRAGMA user_version = 18;
";

/// Additive v18 -> v19 migration: materialize ordered `image_urls_json` per memo and create
/// the partial gallery index. Row values are backfilled from persisted bodies in the same
/// upgrade transaction without forcing a workspace rescan.
pub const MIGRATE_V18_TO_V19_DDL: &str = r"
ALTER TABLE memo ADD COLUMN image_urls_json TEXT NOT NULL DEFAULT '[]';
CREATE INDEX IF NOT EXISTS idx_memo_gallery
    ON memo(is_pinned DESC, created_at_ms DESC, memo_id DESC)
    WHERE is_trashed = 0 AND has_attachment = 1 AND image_urls_json <> '[]';
PRAGMA user_version = 19;
";

/// Additive v19 -> v20 migration: index empty `time_part` rows for O(1) startup completeness
/// checks and invalidate projections left with empty `time_part` by v17 -> v18 upgrades whose
/// unchanged `file_listing` snapshot bypassed rescanning.
pub const MIGRATE_V19_TO_V20_DDL: &str = r"
CREATE INDEX IF NOT EXISTS idx_memo_empty_time_part ON memo(memo_id)
    WHERE time_part = '';
UPDATE store_meta SET value = '0'
WHERE key = 'high_water_revision'
  AND EXISTS(SELECT 1 FROM memo WHERE time_part = '');
DELETE FROM store_meta
WHERE key = 'workspace_listing_digest'
  AND EXISTS(SELECT 1 FROM memo WHERE time_part = '');
PRAGMA user_version = 20;
";

/// Additive v21 -> v22 migration: retire SQLite `memo_fts` in favor of lazy Tantivy search
/// backed by transactional `search_changelog` triggers and `search_generation` in `store_meta`.
pub const MIGRATE_V21_TO_V22_DDL: &str = r"
DROP TRIGGER IF EXISTS memo_fts_delete;
DROP TABLE IF EXISTS memo_fts;
INSERT OR REPLACE INTO store_meta(key, value) VALUES ('tokenizer_version', '2');
PRAGMA user_version = 22;
";

/// Optional v22 -> v23 index on `revision_index` when the table is present.
pub const MIGRATE_V22_TO_V23_REVISION_DDL: &str = r"
CREATE INDEX IF NOT EXISTS idx_revision_memo_rev ON revision_index(memo_id, revision DESC, history_record_id ASC);
";

/// Additive v22 -> v23 migration: covering & reverse-lookup indexes for 50-year query scales.
pub const MIGRATE_V22_TO_V23_DDL: &str = r"
CREATE INDEX IF NOT EXISTS idx_memo_tag_tag_id ON memo_tag(tag_id, memo_id);
CREATE INDEX IF NOT EXISTS idx_memo_source_fingerprint ON memo(source_path, file_fingerprint) WHERE pending_operation_id IS NULL;
CREATE INDEX IF NOT EXISTS idx_memo_active_todo ON memo(is_pinned DESC, created_at_ms DESC, memo_id DESC) WHERE is_trashed = 0 AND has_todo = 1;
CREATE INDEX IF NOT EXISTS idx_memo_stats_cover ON memo(is_trashed, memo_id, created_at_ms, word_count, char_count);
PRAGMA user_version = 23;
";

/// Additive v23 -> v24 column for bounded active-task queries (`has_open_todo`).
pub const MIGRATE_V23_TO_V24_COLUMN_DDL: &str = r"
ALTER TABLE memo ADD COLUMN has_open_todo INTEGER NOT NULL DEFAULT 0;
";

/// Additive v23 -> v24 migration: partial index for open tasks and persistent `saf_doc_cache`.
pub const MIGRATE_V23_TO_V24_DDL: &str = r"
CREATE INDEX IF NOT EXISTS idx_memo_active_open_todo
    ON memo(is_pinned DESC, created_at_ms DESC, memo_id DESC)
    WHERE is_trashed = 0 AND has_open_todo = 1;
CREATE TABLE IF NOT EXISTS saf_doc_cache (
    tree_uri TEXT NOT NULL,
    parent_doc_id TEXT NOT NULL,
    display_name TEXT NOT NULL,
    relative_path TEXT NOT NULL DEFAULT '',
    document_id TEXT NOT NULL,
    size_bytes INTEGER NOT NULL DEFAULT 0,
    last_modified_ms INTEGER NOT NULL DEFAULT 0,
    updated_at_ms INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (tree_uri, parent_doc_id, display_name)
);
CREATE INDEX IF NOT EXISTS idx_saf_doc_cache_doc_id ON saf_doc_cache(tree_uri, document_id);
CREATE INDEX IF NOT EXISTS idx_saf_doc_cache_rel_path ON saf_doc_cache(tree_uri, relative_path);
PRAGMA user_version = 24;
";

pub const REVIEW_INDEX_DDL: &str = r"
CREATE INDEX IF NOT EXISTS idx_memo_review_hash ON memo(is_trashed, review_hash, created_at_ms, memo_id);
";

pub const ATTACHMENT_PAGE_INDEX_DDL: &str = "
CREATE INDEX IF NOT EXISTS idx_attachment_ref_path
    ON attachment_ref(relative_path, memo_id);
CREATE INDEX IF NOT EXISTS idx_history_attachment_ref_path
    ON history_attachment_ref(relative_path, memo_id, revision);
";
