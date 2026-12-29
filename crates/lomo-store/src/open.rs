//! `SQLite` open path: WAL / FK / busy / version / integrity / reject unknown schema.

use std::path::{Path, PathBuf};

use rusqlite::{Connection, OpenFlags, params};

use crate::error::{corruption, from_sqlite, storage, validation};
use crate::schema::{
    BUSY_TIMEOUT_MS, EXTERNAL_CONTENT_SCHEMA_VERSION, INCREMENTAL_STATS_DDL, MIGRATE_V1_TO_V2_DDL,
    MIGRATE_V2_TO_V3_DDL, MIGRATE_V3_TO_V4_DDL, MIGRATE_V4_TO_V5_DDL, MIGRATE_V5_TO_V6_DDL,
    MIGRATE_V6_TO_V7_DDL, MIGRATE_V7_TO_V8_DDL, MIGRATE_V8_TO_V9_DDL, MIGRATE_V9_TO_V10_DDL,
    MIGRATE_V10_TO_V11_DDL, MIGRATE_V11_TO_V12_DDL, MIGRATE_V12_TO_V13_DDL, MIGRATE_V13_TO_V14_DDL,
    MIGRATE_V14_TO_V15_DDL, MIGRATE_V16_TO_V17_DDL, MIGRATE_V17_TO_V18_DDL, MIGRATE_V18_TO_V19_DDL,
    MIGRATE_V19_TO_V20_DDL, MIGRATE_V21_TO_V22_DDL, MIGRATE_V22_TO_V23_DDL,
    MIGRATE_V22_TO_V23_REVISION_DDL, MIGRATE_V23_TO_V24_COLUMN_DDL, MIGRATE_V23_TO_V24_DDL,
    SEARCH_CHANGELOG_DDL, STORE_SCHEMA_VERSION, schema_v1_ddl,
};

/// Ordered migrations through the last schema using external FTS content.
const MIGRATIONS: &[&str] = &[
    MIGRATE_V1_TO_V2_DDL,
    MIGRATE_V2_TO_V3_DDL,
    MIGRATE_V3_TO_V4_DDL,
    MIGRATE_V4_TO_V5_DDL,
    MIGRATE_V5_TO_V6_DDL,
    MIGRATE_V6_TO_V7_DDL,
    MIGRATE_V7_TO_V8_DDL,
    MIGRATE_V8_TO_V9_DDL,
    MIGRATE_V9_TO_V10_DDL,
    MIGRATE_V10_TO_V11_DDL,
    MIGRATE_V11_TO_V12_DDL,
    MIGRATE_V12_TO_V13_DDL,
    MIGRATE_V13_TO_V14_DDL,
    MIGRATE_V14_TO_V15_DDL,
    INCREMENTAL_STATS_DDL,
    MIGRATE_V16_TO_V17_DDL,
    MIGRATE_V17_TO_V18_DDL,
    MIGRATE_V18_TO_V19_DDL,
    MIGRATE_V19_TO_V20_DDL,
];

/// Retained WAL space after SQLite resets a checkpointed log. Active transactions and
/// readers may temporarily need more space.
const RETAINED_WAL_BYTES: u32 = 1024 * 1024;

/// Relative directory for rebuildable `SQLite` files (must never live under `.lomo/`).
pub const SQLITE_DIR_NAME: &str = lomo_workspace::LOMO_SQLITE_ROOT_NAME;

/// Primary database file name inside the `SQLite` directory.
pub const SQLITE_FILE_NAME: &str = "store.db";

/// Relative directory inside `.lomo-sqlite/` holding derived Tantivy search generations.
pub const SEARCH_DIR_NAME: &str = "search";

/// Integrity verification depth enforced during [`open_store_with_integrity`].
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum OpenIntegrityMode {
    /// O(1) header/schema-root validation at open; full B-tree `PRAGMA quick_check` is deferred.
    Fast,
    /// Synchronous full-database `PRAGMA quick_check` before admitting the connection.
    FullQuickCheck,
}

/// Opened store connection with observed pragma state (for contract assertions).
#[derive(Debug)]
pub struct OpenedStore {
    pub connection: Connection,
    pub database_path: PathBuf,
    pub foreign_keys: bool,
    pub journal_mode: String,
    pub user_version: u32,
    pub busy_timeout_ms: u32,
    pub integrity_ok: bool,
    pub full_integrity_checked: bool,
}

/// Resolves the canonical `SQLite` path for a workspace root.
#[must_use]
pub fn database_path(workspace_root: &Path) -> PathBuf {
    workspace_root.join(SQLITE_DIR_NAME).join(SQLITE_FILE_NAME)
}

/// Resolves the derived Tantivy search root for a workspace / projection root.
#[must_use]
pub fn search_dir(workspace_root: &Path) -> PathBuf {
    workspace_root.join(SQLITE_DIR_NAME).join(SEARCH_DIR_NAME)
}

/// Opens or creates the store database with the live schema contract using [`OpenIntegrityMode::Fast`].
///
/// # Errors
///
/// - `unknown_schema_version` when `user_version` is higher than this crate's schema (fail closed;
///   no destructive downgrade).
/// - migration/storage errors when an older supported schema cannot be upgraded atomically.
/// - storage/corruption errors for I/O or integrity failures.
pub fn open_store(workspace_root: &Path) -> Result<OpenedStore, lomo_core::LomoError> {
    open_store_with_integrity(workspace_root, OpenIntegrityMode::Fast)
}

/// Opens or creates the store database with an explicit [`OpenIntegrityMode`].
///
/// # Errors
///
/// - `unknown_schema_version` when `user_version` is higher than this crate's schema (fail closed;
///   no destructive downgrade).
/// - migration/storage errors when an older supported schema cannot be upgraded atomically.
/// - storage/corruption errors for I/O or integrity failures.
pub fn open_store_with_integrity(
    workspace_root: &Path,
    integrity_mode: OpenIntegrityMode,
) -> Result<OpenedStore, lomo_core::LomoError> {
    let db_path = database_path(workspace_root);
    if let Some(parent) = db_path.parent() {
        std::fs::create_dir_all(parent).map_err(|err| {
            storage(
                "sqlite_dir_create_failed",
                &format!("cannot create sqlite directory: {err}"),
            )
        })?;
    }

    let created = !db_path.exists();
    let connection = Connection::open_with_flags(
        &db_path,
        OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE,
    )
    .map_err(|err| from_sqlite(&err))?;

    configure_connection(&connection)?;

    let user_version = read_user_version(&connection)?;
    if user_version > STORE_SCHEMA_VERSION {
        return Err(validation(
            "unknown_schema_version",
            &format!(
                "database schema {user_version} is newer than supported {STORE_SCHEMA_VERSION}; refusing destructive downgrade"
            ),
        ));
    }
    // The v20 upgrade replaces derived search data atomically. Keep the backup
    // contract for the older migrations that also modify projected domain rows.
    if !created && user_version > 0 && user_version < EXTERNAL_CONTENT_SCHEMA_VERSION {
        backup_before_upgrade(&connection, &db_path, user_version)?;
    }
    open_content_writer(&connection, &db_path, user_version)?;
    admit_schema(&connection, created, user_version)?;

    sweep_stale_pending_creates(&connection)?;

    let full_integrity_checked = match integrity_mode {
        OpenIntegrityMode::Fast => {
            // O(1) schema-root probe so corrupt headers/page-1 fail closed without an O(N) scan.
            let _schema_entries: i64 = connection
                .query_row("SELECT COUNT(*) FROM sqlite_master", [], |row| row.get(0))
                .map_err(|err| from_sqlite(&err))?;
            false
        }
        OpenIntegrityMode::FullQuickCheck => {
            if !quick_integrity(&connection)? {
                return Err(corruption(
                    "sqlite_integrity_failed",
                    "PRAGMA quick_check did not return ok",
                ));
            }
            true
        }
    };

    let foreign_keys = read_foreign_keys(&connection)?;
    let journal_mode = read_journal_mode(&connection)?;
    let final_version = read_user_version(&connection)?;

    Ok(OpenedStore {
        connection,
        database_path: db_path,
        foreign_keys,
        journal_mode,
        user_version: final_version,
        busy_timeout_ms: BUSY_TIMEOUT_MS,
        integrity_ok: true,
        full_integrity_checked,
    })
}

pub fn admit_schema(
    connection: &Connection,
    created: bool,
    user_version: u32,
) -> Result<(), lomo_core::LomoError> {
    if created || user_version == 0 {
        connection
            .execute_batch(&schema_v1_ddl())
            .map_err(|err| from_sqlite(&err))?;
        mint_search_generation(connection)?;
        connection
            .pragma_update(None, "user_version", STORE_SCHEMA_VERSION)
            .map_err(|err| from_sqlite(&err))?;
    } else if user_version < STORE_SCHEMA_VERSION {
        let transaction = rusqlite::Transaction::new_unchecked(
            connection,
            rusqlite::TransactionBehavior::Immediate,
        )
        .map_err(|err| from_sqlite(&err))?;
        if user_version < EXTERNAL_CONTENT_SCHEMA_VERSION {
            let start = usize::try_from(user_version - 1).map_err(|_overflow| {
                validation(
                    "unknown_schema_version",
                    "database schema cannot be upgraded to the supported version",
                )
            })?;
            let ddl = MIGRATIONS.get(start..).ok_or_else(|| {
                validation(
                    "unknown_schema_version",
                    "database schema cannot be upgraded to the supported version",
                )
            })?;
            transaction
                .execute_batch(&ddl.concat())
                .map_err(|err| from_sqlite(&err))?;
            if user_version < 15 {
                migrate_render_projections(&transaction)?;
            }
            if user_version < 19 {
                migrate_image_urls(&transaction)?;
            }
        }
        if user_version <= EXTERNAL_CONTENT_SCHEMA_VERSION {
            drop_legacy_search_content(&transaction)?;
        }
        if user_version < 22 {
            transaction
                .execute_batch(MIGRATE_V21_TO_V22_DDL)
                .map_err(|err| from_sqlite(&err))?;
            transaction
                .execute_batch(SEARCH_CHANGELOG_DDL)
                .map_err(|err| from_sqlite(&err))?;
            mint_search_generation(&transaction)?;
        }
        migrate_projection_indexes(&transaction, user_version)?;
        if user_version < 31 {
            crate::content_db::with_batch(&transaction, || migrate_inline_content(&transaction))?;
        }
        if user_version < 34 {
            crate::memo_reference::migrate(&transaction)?;
        }
        if user_version < 35 && has_history_table(&transaction)? {
            crate::rebuild::backfill_edit_times(&transaction)?;
        }
        transaction
            .pragma_update(None, "user_version", STORE_SCHEMA_VERSION)
            .map_err(|err| from_sqlite(&err))?;
        transaction.commit().map_err(|err| from_sqlite(&err))?;
        reclaim_inline_body_pages(connection)?;
    } else if user_version > STORE_SCHEMA_VERSION {
        return Err(validation(
            "unknown_schema_version",
            "database schema cannot be upgraded to the supported version",
        ));
    }

    Ok(())
}

fn reclaim_inline_body_pages(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    let free: i64 = connection
        .pragma_query_value(None, "freelist_count", |row| row.get(0))
        .map_err(|error| from_sqlite(&error))?;
    let total: i64 = connection
        .pragma_query_value(None, "page_count", |row| row.get(0))
        .map_err(|error| from_sqlite(&error))?;
    if free >= 128 && free >= total / 4 {
        // A one-time copy after migrating inline bodies. Keep the new database usable if
        // a crash interrupts VACUUM after its schema transaction has already committed.
        connection
            .execute_batch("VACUUM")
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn open_content_writer(
    connection: &Connection,
    db_path: &Path,
    user_version: u32,
) -> Result<(), lomo_core::LomoError> {
    use crate::content_db::{FILE_NAME, register_writer};

    if user_version < 31 {
        return register_writer(connection, db_path, true);
    }
    let present = db_path
        .with_file_name(FILE_NAME)
        .try_exists()
        .map_err(|error| storage("content_database_metadata", &error.to_string()))?;
    if present {
        return register_writer(connection, db_path, false);
    }
    // Platform caches may be cleared independently. Withdraw the verified projection before
    // recreating its content lane so a crash at either step still forces a workspace rebuild.
    let tx =
        rusqlite::Transaction::new_unchecked(connection, rusqlite::TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
    crate::write_meta_u64(&tx, "high_water_revision", 0)?;
    tx.execute(
        "DELETE FROM store_meta WHERE key = 'workspace_listing_digest'",
        [],
    )
    .map_err(|error| from_sqlite(&error))?;
    tx.commit().map_err(|error| from_sqlite(&error))?;
    register_writer(connection, db_path, true)
}

fn has_history_table(connection: &Connection) -> Result<bool, lomo_core::LomoError> {
    connection.query_row(
        "SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE name = 'revision_index' AND type = 'table')",
        [],
        |row| row.get(0),
    ).map_err(|error| from_sqlite(&error))
}

fn migrate_inline_content(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    connection
        .execute_batch("UPDATE memo SET body = lomo_stage_body(body) WHERE body IS NOT NULL")
        .map_err(|error| from_sqlite(&error))?;
    if has_history_table(connection)? {
        connection
            .execute_batch("UPDATE revision_index SET content = lomo_stage_body(content) WHERE content IS NOT NULL")
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn migrate_projection_indexes(
    connection: &Connection,
    user_version: u32,
) -> Result<(), lomo_core::LomoError> {
    if user_version < 23 {
        if has_history_table(connection)? {
            connection
                .execute_batch(MIGRATE_V22_TO_V23_REVISION_DDL)
                .map_err(|err| from_sqlite(&err))?;
        }
        connection
            .execute_batch(MIGRATE_V22_TO_V23_DDL)
            .map_err(|err| from_sqlite(&err))?;
    }
    if user_version < 24 {
        let has_open_todo_column: i64 = connection
            .query_row(
                "SELECT COUNT(*) FROM pragma_table_info('memo') WHERE name = 'has_open_todo'",
                [],
                |row| row.get(0),
            )
            .map_err(|err| from_sqlite(&err))?;
        if has_open_todo_column == 0 {
            connection
                .execute_batch(MIGRATE_V23_TO_V24_COLUMN_DDL)
                .map_err(|err| from_sqlite(&err))?;
        }
        connection
            .execute_batch(MIGRATE_V23_TO_V24_DDL)
            .map_err(|err| from_sqlite(&err))?;
        migrate_open_todo(connection)?;
    }
    if user_version < 26 {
        migrate_media_index(connection)?;
    }
    if user_version < 27 {
        connection
            .execute_batch(crate::listing_watermark::DIR_WATERMARK_DDL)
            .and_then(|()| connection.execute_batch(crate::sync_file_cache::SYNC_FILE_DIGEST_DDL))
            .map_err(|error| from_sqlite(&error))?;
    }
    if user_version < 28 {
        connection
            .execute_batch(crate::statistics_projection::STATISTICS_PROJECTION_DDL)
            .map_err(|error| from_sqlite(&error))?;
    }
    if user_version < 29 {
        migrate_review_hashes(connection)?;
    }
    if user_version < 30 {
        connection
            .execute_batch(crate::schema::ATTACHMENT_PAGE_INDEX_DDL)
            .map_err(|error| from_sqlite(&error))?;
    }
    if user_version < 32 {
        connection
            .execute_batch(
                "DROP TABLE IF EXISTS media_thumbnail;
             DROP TABLE IF EXISTS media_thumbnail_quota;",
            )
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn migrate_review_hashes(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    let column_exists: bool = connection
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM pragma_table_info('memo') WHERE name = 'review_hash')",
            [],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))?;
    if !column_exists {
        connection
            .execute_batch("ALTER TABLE memo ADD COLUMN review_hash INTEGER NOT NULL DEFAULT 0")
            .map_err(|error| from_sqlite(&error))?;
    }
    let mut list = connection
        .prepare("SELECT rowid, memo_id FROM memo ORDER BY rowid")
        .map_err(|error| from_sqlite(&error))?;
    let mut rows = list.query([]).map_err(|error| from_sqlite(&error))?;
    let mut update = connection
        .prepare("UPDATE memo SET review_hash = ?1 WHERE rowid = ?2")
        .map_err(|error| from_sqlite(&error))?;
    while let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? {
        let row_id: i64 = row.get(0).map_err(|error| from_sqlite(&error))?;
        let memo_id: String = row.get(1).map_err(|error| from_sqlite(&error))?;
        update
            .execute(params![
                crate::search::collector::memo_review_hash(&memo_id),
                row_id
            ])
            .map_err(|error| from_sqlite(&error))?;
    }
    connection
        .execute_batch(crate::schema::REVIEW_INDEX_DDL)
        .map_err(|error| from_sqlite(&error))
}

fn migrate_media_index(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    connection
        .execute_batch("DROP TABLE IF EXISTS media_index; DROP TABLE IF EXISTS media_index_quota;")
        .and_then(|()| connection.execute_batch(crate::media_index::MEDIA_INDEX_DDL))
        .map_err(|error| from_sqlite(&error))
}

/// Mints a random 128-bit `search_generation` in `store_meta` so fresh or rebuilt databases
/// never alias an older Tantivy index directory.
pub fn mint_search_generation(connection: &Connection) -> Result<String, lomo_core::LomoError> {
    let mut bytes = [0_u8; 16];
    getrandom::fill(&mut bytes).map_err(|error| {
        storage(
            "search_generation_entropy_failed",
            &format!("cannot mint search_generation: {error}"),
        )
    })?;
    let generation = lomo_core::hex_encode(&bytes);
    connection
        .execute(
            "INSERT OR REPLACE INTO store_meta(key, value) VALUES ('search_generation', ?1)",
            params![&generation],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(generation)
}

/// Drops obsolete SQLite FTS5 tables and legacy `memo.search_content` column during v20/pre-v20 upgrades.
fn drop_legacy_search_content(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    connection
        .execute_batch(
            "DROP TRIGGER IF EXISTS memo_fts_delete;
             DROP TABLE IF EXISTS memo_fts;",
        )
        .map_err(|error| from_sqlite(&error))?;
    let has_search_content: i64 = connection
        .query_row(
            "SELECT COUNT(*) FROM pragma_table_info('memo') WHERE name = 'search_content'",
            [],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))?;
    if has_search_content > 0 {
        connection
            .execute_batch("ALTER TABLE memo DROP COLUMN search_content;")
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

/// Retires older `search_changelog` rows strictly below `synced_seq`, keeping the highest sequence
/// row intact so `COALESCE(MAX(seq), 0)` never drops backwards.
pub fn compact_search_changelog(
    connection: &Connection,
    synced_seq: u64,
) -> Result<(), lomo_core::LomoError> {
    if synced_seq <= 1 {
        return Ok(());
    }
    let bound = i64::try_from(synced_seq).map_err(|_overflow| {
        validation(
            "invalid_changelog_seq",
            "search_changelog sequence exceeds i64",
        )
    })?;
    connection
        .execute(
            "DELETE FROM search_changelog WHERE seq < ?1",
            params![bound],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

/// Stream one persisted body at a time; the migration never accumulates a workspace in memory.
fn migrate_render_projections(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    let mut statement = connection
        .prepare("SELECT rowid, body FROM memo WHERE body IS NOT NULL ORDER BY rowid")
        .map_err(|err| from_sqlite(&err))?;
    let mut rows = statement.query([]).map_err(|err| from_sqlite(&err))?;
    while let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? {
        let row_id: i64 = row.get(0).map_err(|err| from_sqlite(&err))?;
        let body: String = row.get(1).map_err(|err| from_sqlite(&err))?;
        let preview = crate::body_preview(&body);
        let has_url = crate::project_content_facts(&body)?.has_url;
        connection
            .execute(
                "UPDATE memo SET body_preview=?1, has_url=?2 WHERE rowid=?3",
                params![preview, has_url, row_id],
            )
            .map_err(|err| from_sqlite(&err))?;
    }
    Ok(())
}

/// Stream one persisted body at a time to materialize ordered `image_urls_json` during v19 upgrade.
fn migrate_image_urls(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    let mut statement = connection
        .prepare("SELECT rowid, body FROM memo WHERE body IS NOT NULL ORDER BY rowid")
        .map_err(|err| from_sqlite(&err))?;
    let mut rows = statement.query([]).map_err(|err| from_sqlite(&err))?;
    while let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? {
        let row_id: i64 = row.get(0).map_err(|err| from_sqlite(&err))?;
        let body: String = row.get(1).map_err(|err| from_sqlite(&err))?;
        let image_urls = crate::project_content_facts(&body)?.image_urls;
        let image_urls_json = serde_json::to_string(&image_urls)
            .map_err(|error| validation("invalid_image_urls_projection", &error.to_string()))?;
        connection
            .execute(
                "UPDATE memo SET image_urls_json=?1 WHERE rowid=?2",
                params![image_urls_json, row_id],
            )
            .map_err(|err| from_sqlite(&err))?;
    }
    Ok(())
}

/// Stream one persisted todo body at a time to materialize `has_open_todo` during v24 upgrade.
fn migrate_open_todo(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    let mut statement = connection
        .prepare(
            "SELECT rowid, body FROM memo WHERE has_todo = 1 AND body IS NOT NULL ORDER BY rowid",
        )
        .map_err(|err| from_sqlite(&err))?;
    let mut rows = statement.query([]).map_err(|err| from_sqlite(&err))?;
    while let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? {
        let row_id: i64 = row.get(0).map_err(|err| from_sqlite(&err))?;
        let body: String = row.get(1).map_err(|err| from_sqlite(&err))?;
        let has_open_todo = crate::project_content_facts(&body)?.has_open_todo;
        connection
            .execute(
                "UPDATE memo SET has_open_todo = ?1 WHERE rowid = ?2",
                params![i64::from(has_open_todo), row_id],
            )
            .map_err(|err| from_sqlite(&err))?;
    }
    Ok(())
}

fn backup_before_upgrade(
    connection: &Connection,
    database: &Path,
    version: u32,
) -> Result<(), lomo_core::LomoError> {
    let directory = database
        .parent()
        .ok_or_else(|| validation("invalid_database_path", "database has no parent"))?
        .join("upgrade-backups");
    std::fs::create_dir_all(&directory)
        .map_err(|error| storage("upgrade_backup_directory_failed", &error.to_string()))?;
    let temporary = tempfile::Builder::new()
        .prefix(&format!("schema-v{version}-"))
        .suffix(".db")
        .tempfile_in(&directory)
        .map_err(|error| storage("upgrade_backup_create_failed", &error.to_string()))?;
    connection
        .backup(
            rusqlite::MAIN_DB,
            temporary.path(),
            None::<fn(rusqlite::backup::Progress)>,
        )
        .map_err(|error| from_sqlite(&error))?;
    temporary
        .as_file()
        .sync_all()
        .map_err(|error| storage("upgrade_backup_sync_failed", &error.to_string()))?;
    let (file, _path) = temporary
        .keep()
        .map_err(|error| storage("upgrade_backup_keep_failed", &error.to_string()))?;
    drop(file);
    std::fs::File::open(directory)
        .and_then(|file| file.sync_all())
        .map_err(|error| storage("upgrade_backup_sync_failed", &error.to_string()))
}

/// Creates a fresh empty database file with schema v1 (rebuild temp DB).
pub fn create_schema_db(path: &Path) -> Result<Connection, lomo_core::LomoError> {
    create_projection_database(path, &schema_v1_ddl())
}

pub fn create_bulk_projection_db(path: &Path) -> Result<Connection, lomo_core::LomoError> {
    create_projection_database(path, &crate::schema::schema_tables_ddl())
}

pub fn finish_bulk_projection_schema(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    connection
        .execute_batch(&crate::schema::projection_indexes_and_triggers_ddl())
        .map_err(|error| from_sqlite(&error))?;
    connection
        .pragma_update(None, "user_version", STORE_SCHEMA_VERSION)
        .map_err(|error| from_sqlite(&error))
}

fn create_projection_database(
    path: &Path,
    schema: &str,
) -> Result<Connection, lomo_core::LomoError> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(|err| {
            storage(
                "sqlite_dir_create_failed",
                &format!("cannot create sqlite directory: {err}"),
            )
        })?;
    }
    if path.exists() {
        std::fs::remove_file(path).map_err(|err| {
            storage(
                "sqlite_temp_remove_failed",
                &format!("cannot remove temp db: {err}"),
            )
        })?;
    }
    let connection = Connection::open_with_flags(
        path,
        OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE,
    )
    .map_err(|err| from_sqlite(&err))?;
    configure_connection(&connection)?;
    crate::content_db::register_writer(&connection, path, true)?;
    connection
        .execute_batch(schema)
        .map_err(|err| from_sqlite(&err))?;
    mint_search_generation(&connection)?;
    connection
        .pragma_update(None, "user_version", STORE_SCHEMA_VERSION)
        .map_err(|err| from_sqlite(&err))?;
    Ok(connection)
}

fn configure_connection(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    connection
        .pragma_update(None, "foreign_keys", "ON")
        .map_err(|err| from_sqlite(&err))?;
    connection
        .busy_timeout(std::time::Duration::from_millis(u64::from(BUSY_TIMEOUT_MS)))
        .map_err(|err| from_sqlite(&err))?;
    let _mode: String = connection
        .pragma_update_and_check(None, "journal_mode", "WAL", |row| row.get(0))
        .map_err(|err| from_sqlite(&err))?;
    connection
        .pragma_update(None, "journal_size_limit", RETAINED_WAL_BYTES)
        .map_err(|err| from_sqlite(&err))?;
    connection
        .pragma_update(None, "synchronous", "NORMAL")
        .map_err(|err| from_sqlite(&err))?;
    connection
        .pragma_update(None, "wal_autocheckpoint", 4000_i32)
        .map_err(|err| from_sqlite(&err))?;
    connection
        .pragma_update(None, "temp_store", "MEMORY")
        .map_err(|err| from_sqlite(&err))?;
    connection
        .pragma_update(None, "cache_size", -16_384_i32)
        .map_err(|err| from_sqlite(&err))?;
    connection
        .pragma_update(None, "mmap_size", 67_108_864_i64)
        .map_err(|err| from_sqlite(&err))?;
    Ok(())
}

fn read_user_version(connection: &Connection) -> Result<u32, lomo_core::LomoError> {
    let version: i64 = connection
        .query_row("PRAGMA user_version", [], |row| row.get(0))
        .map_err(|err| from_sqlite(&err))?;
    u32::try_from(version)
        .map_err(|_overflow| validation("invalid_user_version", "user_version out of u32"))
}

fn read_foreign_keys(connection: &Connection) -> Result<bool, lomo_core::LomoError> {
    let value: i64 = connection
        .query_row("PRAGMA foreign_keys", [], |row| row.get(0))
        .map_err(|err| from_sqlite(&err))?;
    Ok(value == 1)
}

fn read_journal_mode(connection: &Connection) -> Result<String, lomo_core::LomoError> {
    let mode: String = connection
        .query_row("PRAGMA journal_mode", [], |row| row.get(0))
        .map_err(|err| from_sqlite(&err))?;
    Ok(mode.to_ascii_lowercase())
}

pub fn quick_integrity(connection: &Connection) -> Result<bool, lomo_core::LomoError> {
    let result: String = connection
        .query_row("PRAGMA quick_check", [], |row| row.get(0))
        .map_err(|err| from_sqlite(&err))?;
    Ok(result.eq_ignore_ascii_case("ok"))
}

/// Removes pending create rows whose operation never reached a projection commit.
///
/// Pending rows are volatile visibility state published before durable platform I/O; a process
/// that died between begin and commit leaves no authoritative fact behind. The workspace truth is
/// recovered by the next rebuild (a written document becomes a real memo) or by the user retrying
/// the send, so sweeping at open can never lose a durable memo. Publication is the mount reanchor
/// that follows session open — this function does not emit a second invalidation.
fn sweep_stale_pending_creates(connection: &Connection) -> Result<(), lomo_core::LomoError> {
    connection
        .execute(
            "DELETE FROM memo WHERE pending_operation_id IS NOT NULL",
            [],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}
