//! Persistent SAF document handle cache (`saf_doc_cache`) in `store.db`.
//!
//! Stores `(tree_uri, parent_doc_id, display_name) -> document_id` and metadata hints inside
//! the rebuildable projection database, surviving process restarts and atomic store rebuilds.

#[cfg(unix)]
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

use lomo_core::LomoError;
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};

use crate::error::{corruption, from_sqlite, storage, validation};
use crate::open::{OpenedStore, open_store};

/// Cached SAF child handle metadata stored in `store.db::saf_doc_cache`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SafDocCacheEntry {
    /// Granted SAF tree URI string.
    pub tree_uri: String,
    /// Parent SAF document ID inside `tree_uri`.
    pub parent_doc_id: String,
    /// Provider-observed display name of the child document.
    pub display_name: String,
    /// Optional workspace-relative path hint.
    pub relative_path: String,
    /// Provider document ID of the child document.
    pub document_id: String,
    /// Last observed byte length (`0` for directories or unknown).
    pub size_bytes: u64,
    /// Provider last-modified timestamp in epoch milliseconds.
    pub last_modified_ms: i64,
    /// Cache insertion/update timestamp in epoch milliseconds.
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct DbFileIdentity {
    #[cfg(unix)]
    dev: u64,
    #[cfg(unix)]
    ino: u64,
    #[cfg(not(unix))]
    len: u64,
}

/// Process-local handle to `saf_doc_cache` inside `<projection_root>/.lomo-sqlite/store.db`.
///
/// Automatically detects atomic `store.db` replacement after `Store::rebuild` via file identity
/// and reopens the active database so cached lookups never read a unlinked stale inode.
#[derive(Debug)]
pub struct SafDocCacheStore {
    projection_root: PathBuf,
    db_path: PathBuf,
    opened: OpenedStore,
    db_identity: Option<DbFileIdentity>,
}

impl SafDocCacheStore {
    /// Discards incomplete image inventory scans before starting another observation.
    ///
    /// # Errors
    /// Surfaces projection open or SQLite failures.
    pub fn begin_media_location_scan(&mut self) -> Result<(), LomoError> {
        self.refresh_if_replaced()?;
        crate::media_index::begin_location_scan(&self.opened.connection)
    }

    /// Stages image path observations without changing the published inventory.
    ///
    /// # Errors
    /// Rejects invalid, duplicate or oversized pages and surfaces SQLite failures.
    pub fn append_media_locations(
        &mut self,
        scan: &str,
        rows: &[crate::MediaLocation],
    ) -> Result<(), LomoError> {
        self.refresh_if_replaced()?;
        crate::media_index::insert_location_page(&mut self.opened.connection, scan, rows)
    }

    /// Publishes the complete inventory if all observed rows reached the current database.
    ///
    /// # Errors
    /// Rejects an incomplete scan or surfaces SQLite failures.
    pub fn publish_media_location_scan(&mut self, scan: &str, count: u64) -> Result<(), LomoError> {
        self.refresh_if_replaced()?;
        crate::media_index::publish_location_scan(&mut self.opened.connection, scan, count)
    }

    /// Returns exact claims or up to two claims per basename, with their request positions.
    ///
    /// # Errors
    /// Surfaces projection open or query failures.
    pub fn lookup_media_locations(
        &mut self,
        scan: &str,
        paths: &[(&str, bool)],
    ) -> Result<Vec<(u32, crate::MediaLocation)>, LomoError> {
        self.refresh_if_replaced()?;
        crate::media_index::lookup_locations(&self.opened.connection, scan, paths)
    }

    /// Opens `saf_doc_cache` against `projection_root` (creating/upgrading `store.db` if needed).
    ///
    /// # Errors
    /// Returns [`LomoError`] if `projection_root` is empty or opening `store.db` fails.
    pub fn open(projection_root: &Path) -> Result<Self, LomoError> {
        if projection_root.as_os_str().is_empty() {
            return Err(validation(
                "invalid_projection_root",
                "projection root path is empty",
            ));
        }
        let opened = open_store(projection_root)?;
        let db_path = opened.database_path.clone();
        let db_identity = capture_db_identity(&db_path)?;
        Ok(Self {
            projection_root: projection_root.to_path_buf(),
            db_path,
            opened,
            db_identity,
        })
    }

    /// Looks up one cached child entry by `(tree_uri, parent_doc_id, display_name)`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite error.
    pub fn get(
        &mut self,
        tree_uri: &str,
        parent_doc_id: &str,
        display_name: &str,
    ) -> Result<Option<SafDocCacheEntry>, LomoError> {
        self.refresh_if_replaced()?;
        get_saf_doc_cache(
            &self.opened.connection,
            tree_uri,
            parent_doc_id,
            display_name,
        )
    }

    /// Looks up one cached entry by `(tree_uri, relative_path)`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite error.
    pub fn get_by_rel_path(
        &mut self,
        tree_uri: &str,
        relative_path: &str,
    ) -> Result<Option<SafDocCacheEntry>, LomoError> {
        self.refresh_if_replaced()?;
        get_saf_doc_cache_by_rel_path(&self.opened.connection, tree_uri, relative_path)
    }

    /// Lists all cached children under `(tree_uri, parent_doc_id)` sorted by `display_name`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite error.
    pub fn list_children(
        &mut self,
        tree_uri: &str,
        parent_doc_id: &str,
    ) -> Result<Vec<SafDocCacheEntry>, LomoError> {
        self.refresh_if_replaced()?;
        list_saf_doc_cache_children(&self.opened.connection, tree_uri, parent_doc_id)
    }

    /// Inserts or updates a batch of SAF cache entries in one immediate transaction.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite error.
    pub fn upsert_batch(&mut self, entries: &[SafDocCacheEntry]) -> Result<(), LomoError> {
        self.refresh_if_replaced()?;
        upsert_saf_doc_cache_batch(&mut self.opened.connection, entries)
    }

    /// Deletes one entry keyed by `(tree_uri, parent_doc_id, display_name)`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite error.
    pub fn delete_entry(
        &mut self,
        tree_uri: &str,
        parent_doc_id: &str,
        display_name: &str,
    ) -> Result<(), LomoError> {
        self.refresh_if_replaced()?;
        delete_saf_doc_cache_entry(
            &self.opened.connection,
            tree_uri,
            parent_doc_id,
            display_name,
        )
    }

    /// Deletes any entry matching `document_id` or having `parent_doc_id == document_id`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite error.
    pub fn delete_subtree(&mut self, tree_uri: &str, document_id: &str) -> Result<(), LomoError> {
        self.refresh_if_replaced()?;
        delete_saf_doc_cache_subtree(&self.opened.connection, tree_uri, document_id)
    }

    /// Removes all cached handles belonging to `tree_uri`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite error.
    pub fn clear_tree(&mut self, tree_uri: &str) -> Result<(), LomoError> {
        self.refresh_if_replaced()?;
        clear_saf_doc_cache_for_tree(&self.opened.connection, tree_uri)
    }

    fn refresh_if_replaced(&mut self) -> Result<(), LomoError> {
        let current = capture_db_identity(&self.db_path)?;
        if current != self.db_identity {
            let reopened = open_store(&self.projection_root)?;
            self.db_path.clone_from(&reopened.database_path);
            self.db_identity = capture_db_identity(&self.db_path)?;
            self.opened = reopened;
        }
        Ok(())
    }
}

/// Looks up one cached child entry by `(tree_uri, parent_doc_id, display_name)`.
///
/// # Errors
/// Returns [`LomoError`] on validation, SQLite query failure, or negative stored size.
pub fn get_saf_doc_cache(
    connection: &Connection,
    tree_uri: &str,
    parent_doc_id: &str,
    display_name: &str,
) -> Result<Option<SafDocCacheEntry>, LomoError> {
    validate_cache_key_part(tree_uri, "invalid_saf_tree_uri")?;
    validate_cache_key_part(parent_doc_id, "invalid_saf_parent_doc_id")?;
    validate_cache_key_part(display_name, "invalid_saf_display_name")?;
    let row = connection
        .query_row(
            "SELECT tree_uri, parent_doc_id, display_name, relative_path, document_id,
                    size_bytes, last_modified_ms, updated_at_ms
             FROM saf_doc_cache
             WHERE tree_uri = ?1 AND parent_doc_id = ?2 AND display_name = ?3",
            params![tree_uri, parent_doc_id, display_name],
            read_row_tuple,
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?;
    row.map(decode_entry_tuple).transpose()
}

/// Looks up one cached entry by `(tree_uri, relative_path)`.
///
/// # Errors
/// Returns [`LomoError`] on validation, SQLite query failure, or negative stored size.
pub fn get_saf_doc_cache_by_rel_path(
    connection: &Connection,
    tree_uri: &str,
    relative_path: &str,
) -> Result<Option<SafDocCacheEntry>, LomoError> {
    validate_cache_key_part(tree_uri, "invalid_saf_tree_uri")?;
    validate_cache_key_part(relative_path, "invalid_saf_relative_path")?;
    let row = connection
        .query_row(
            "SELECT tree_uri, parent_doc_id, display_name, relative_path, document_id,
                    size_bytes, last_modified_ms, updated_at_ms
             FROM saf_doc_cache
             WHERE tree_uri = ?1 AND relative_path = ?2
             LIMIT 1",
            params![tree_uri, relative_path],
            read_row_tuple,
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?;
    row.map(decode_entry_tuple).transpose()
}

/// Lists all cached children under `(tree_uri, parent_doc_id)` sorted by `display_name`.
///
/// # Errors
/// Returns [`LomoError`] on validation, SQLite query failure, or negative stored size.
pub fn list_saf_doc_cache_children(
    connection: &Connection,
    tree_uri: &str,
    parent_doc_id: &str,
) -> Result<Vec<SafDocCacheEntry>, LomoError> {
    validate_cache_key_part(tree_uri, "invalid_saf_tree_uri")?;
    validate_cache_key_part(parent_doc_id, "invalid_saf_parent_doc_id")?;
    let tuples = {
        let mut stmt = connection
            .prepare(
                "SELECT tree_uri, parent_doc_id, display_name, relative_path, document_id,
                        size_bytes, last_modified_ms, updated_at_ms
                 FROM saf_doc_cache
                 WHERE tree_uri = ?1 AND parent_doc_id = ?2
                 ORDER BY display_name ASC",
            )
            .map_err(|error| from_sqlite(&error))?;
        let rows = stmt
            .query_map(params![tree_uri, parent_doc_id], read_row_tuple)
            .map_err(|error| from_sqlite(&error))?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|error| from_sqlite(&error))?
    };
    tuples.into_iter().map(decode_entry_tuple).collect()
}

/// Inserts or updates a batch of SAF document handle entries atomically.
///
/// # Errors
/// Returns [`LomoError`] on validation or SQLite write failure.
pub fn upsert_saf_doc_cache_batch(
    connection: &mut Connection,
    entries: &[SafDocCacheEntry],
) -> Result<(), LomoError> {
    if entries.is_empty() {
        return Ok(());
    }
    for entry in entries {
        validate_cache_key_part(&entry.tree_uri, "invalid_saf_tree_uri")?;
        validate_cache_key_part(&entry.parent_doc_id, "invalid_saf_parent_doc_id")?;
        validate_cache_key_part(&entry.display_name, "invalid_saf_display_name")?;
        validate_cache_key_part(&entry.document_id, "invalid_saf_document_id")?;
        let _size: i64 = i64::try_from(entry.size_bytes).map_err(|_error| {
            validation(
                "saf_doc_cache_size_out_of_range",
                "SAF cache size_bytes overflows SQLite INTEGER",
            )
        })?;
    }
    let tx = connection
        .transaction_with_behavior(TransactionBehavior::Immediate)
        .map_err(|error| from_sqlite(&error))?;
    {
        let mut stmt = tx
            .prepare(
                "INSERT INTO saf_doc_cache (
                     tree_uri, parent_doc_id, display_name, relative_path, document_id,
                     size_bytes, last_modified_ms, updated_at_ms
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
                 ON CONFLICT(tree_uri, parent_doc_id, display_name) DO UPDATE SET
                     relative_path = excluded.relative_path,
                     document_id = excluded.document_id,
                     size_bytes = excluded.size_bytes,
                     last_modified_ms = excluded.last_modified_ms,
                     updated_at_ms = excluded.updated_at_ms
                 WHERE relative_path IS NOT excluded.relative_path
                    OR document_id IS NOT excluded.document_id
                    OR size_bytes IS NOT excluded.size_bytes
                    OR last_modified_ms IS NOT excluded.last_modified_ms",
            )
            .map_err(|error| from_sqlite(&error))?;
        for entry in entries {
            let size_i64 = i64::try_from(entry.size_bytes).map_err(|_error| {
                validation(
                    "saf_doc_cache_size_out_of_range",
                    "SAF cache size_bytes overflows SQLite INTEGER",
                )
            })?;
            stmt.execute(params![
                entry.tree_uri,
                entry.parent_doc_id,
                entry.display_name,
                entry.relative_path,
                entry.document_id,
                size_i64,
                entry.last_modified_ms,
                entry.updated_at_ms,
            ])
            .map_err(|error| from_sqlite(&error))?;
        }
    }
    tx.commit().map_err(|error| from_sqlite(&error))
}

/// Deletes one entry keyed by `(tree_uri, parent_doc_id, display_name)`.
///
/// # Errors
/// Returns [`LomoError`] on validation or SQLite write failure.
pub fn delete_saf_doc_cache_entry(
    connection: &Connection,
    tree_uri: &str,
    parent_doc_id: &str,
    display_name: &str,
) -> Result<(), LomoError> {
    validate_cache_key_part(tree_uri, "invalid_saf_tree_uri")?;
    validate_cache_key_part(parent_doc_id, "invalid_saf_parent_doc_id")?;
    validate_cache_key_part(display_name, "invalid_saf_display_name")?;
    connection
        .execute(
            "DELETE FROM saf_doc_cache
             WHERE tree_uri = ?1 AND parent_doc_id = ?2 AND display_name = ?3",
            params![tree_uri, parent_doc_id, display_name],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

/// Deletes any entry matching `document_id` or having `parent_doc_id == document_id`.
///
/// # Errors
/// Returns [`LomoError`] on validation or SQLite write failure.
pub fn delete_saf_doc_cache_subtree(
    connection: &Connection,
    tree_uri: &str,
    document_id: &str,
) -> Result<(), LomoError> {
    validate_cache_key_part(tree_uri, "invalid_saf_tree_uri")?;
    validate_cache_key_part(document_id, "invalid_saf_document_id")?;
    connection
        .execute(
            "DELETE FROM saf_doc_cache
             WHERE tree_uri = ?1 AND (document_id = ?2 OR parent_doc_id = ?2)",
            params![tree_uri, document_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

/// Deletes all cached handles for `tree_uri`.
///
/// # Errors
/// Returns [`LomoError`] on validation or SQLite write failure.
pub fn clear_saf_doc_cache_for_tree(
    connection: &Connection,
    tree_uri: &str,
) -> Result<(), LomoError> {
    validate_cache_key_part(tree_uri, "invalid_saf_tree_uri")?;
    connection
        .execute("DELETE FROM saf_doc_cache WHERE tree_uri = ?1", [tree_uri])
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

type RawRowTuple = (String, String, String, String, String, i64, i64, i64);

fn read_row_tuple(row: &rusqlite::Row<'_>) -> rusqlite::Result<RawRowTuple> {
    Ok((
        row.get(0)?,
        row.get(1)?,
        row.get(2)?,
        row.get(3)?,
        row.get(4)?,
        row.get(5)?,
        row.get(6)?,
        row.get(7)?,
    ))
}

fn decode_entry_tuple(row: RawRowTuple) -> Result<SafDocCacheEntry, LomoError> {
    let (
        tree_uri,
        parent_doc_id,
        display_name,
        relative_path,
        document_id,
        size_bytes_i64,
        last_modified_ms,
        updated_at_ms,
    ) = row;
    let size_bytes = u64::try_from(size_bytes_i64).map_err(|_error| {
        corruption(
            "invalid_saf_doc_cache_size",
            &format!("negative saf_doc_cache size_bytes for {document_id}"),
        )
    })?;
    Ok(SafDocCacheEntry {
        tree_uri,
        parent_doc_id,
        display_name,
        relative_path,
        document_id,
        size_bytes,
        last_modified_ms,
        updated_at_ms,
    })
}

fn validate_cache_key_part(value: &str, code: &str) -> Result<(), LomoError> {
    if value.is_empty() || value.chars().any(|ch| ch == '\0') {
        return Err(validation(
            code,
            "SAF document cache key component must be non-empty without NUL bytes",
        ));
    }
    Ok(())
}

fn capture_db_identity(db_path: &Path) -> Result<Option<DbFileIdentity>, LomoError> {
    match std::fs::metadata(db_path) {
        Ok(meta) => {
            #[cfg(unix)]
            {
                Ok(Some(DbFileIdentity {
                    dev: meta.dev(),
                    ino: meta.ino(),
                }))
            }
            #[cfg(not(unix))]
            {
                Ok(Some(DbFileIdentity { len: meta.len() }))
            }
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(storage(
            "saf_doc_cache_stat_failed",
            &format!("stat {}: {error}", db_path.display()),
        )),
    }
}
