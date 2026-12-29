//! A session and its SAF provider callbacks share one SQLite writer per projection.
//! The registry never guards I/O. Do not dispatch platform actions from a store closure.

#[cfg(unix)]
use std::os::unix::fs::MetadataExt;
use std::{
    collections::HashMap,
    fmt, fs,
    path::{Path, PathBuf},
    sync::{Arc, LazyLock, Mutex, MutexGuard, TryLockError, Weak},
};

use lomo_core::LomoError;
use rusqlite::Connection;

use crate::{
    PreparedSafRebuildReplace, RebuildResult, Store, database_path,
    error::{storage, validation},
};

static WRITERS: LazyLock<Mutex<HashMap<PathBuf, Weak<ProjectionWriter>>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// Serializes publication, handle-cache updates and replacement on the same connection.
/// Query and search pools continue to read independent WAL snapshots.
pub struct ProjectionWriter {
    root: PathBuf,
    live: Mutex<Option<LiveProjection>>,
}

impl fmt::Debug for ProjectionWriter {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ProjectionWriter").finish_non_exhaustive()
    }
}

struct LiveProjection {
    store: Store,
    identity: DbFileIdentity,
}

impl LiveProjection {
    fn open(root: &Path) -> Result<Self, LomoError> {
        let store = Store::open_projection(root)?;
        let identity = capture_db_identity(&store.opened.database_path)?.ok_or_else(|| {
            storage(
                "projection_missing",
                "writer database disappeared during open",
            )
        })?;
        Ok(Self { store, identity })
    }
}

impl ProjectionWriter {
    /// Attaches to the active writer. A provider handle may be the first owner during
    /// mount, before workspace enumeration can use its durable document cache.
    ///
    /// # Errors
    /// Invalid root, registry, SQLite open or file identity errors.
    pub fn open(root: &Path) -> Result<Arc<Self>, LomoError> {
        if root.as_os_str().is_empty() {
            return Err(validation(
                "invalid_projection_root",
                "projection root path is empty",
            ));
        }
        fs::create_dir_all(root)
            .map_err(|err| storage("sqlite_dir_create_failed", &err.to_string()))?;
        let root = fs::canonicalize(root)
            .map_err(|err| storage("projection_root_unavailable", &err.to_string()))?;
        let writer = {
            let mut writers = WRITERS
                .lock()
                .map_err(|err| storage("projection_registry_poisoned", &err.to_string()))?;
            writers.retain(|_, entry| entry.strong_count() != 0);
            let entry = writers.entry(root.clone()).or_default();
            let writer = entry.upgrade().unwrap_or_else(|| {
                let active = Arc::new(Self {
                    root,
                    live: Mutex::new(None),
                });
                *entry = Arc::downgrade(&active);
                active
            });
            drop(writers);
            writer
        };
        {
            let mut guard = writer.lock()?;
            if guard.is_none() {
                *guard = Some(LiveProjection::open(&writer.root)?);
            } else {
                writer.refresh_if_replaced(&mut guard)?;
            }
            drop(guard);
        }
        Ok(writer)
    }

    fn lock(&self) -> Result<MutexGuard<'_, Option<LiveProjection>>, LomoError> {
        self.live
            .lock()
            .map_err(|error| storage("store_lock_poisoned", &error.to_string()))
    }

    /// Read facts tied to the current writer, such as its publication clock.
    ///
    /// # Errors
    /// Propagates lock, read or projection availability failures.
    pub fn read<R>(
        &self,
        read: impl FnOnce(&Store) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        let guard = self.lock()?;
        let live = guard.as_ref().ok_or_else(unavailable)?;
        let result = read(&live.store);
        drop(guard);
        result
    }

    /// Commit a bounded projection operation. All source reads complete before this call.
    ///
    /// # Errors
    /// Propagates lock, write or projection availability failures.
    pub fn write<R>(
        &self,
        write: impl FnOnce(&mut Store) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        let mut guard = self.lock()?;
        let live = guard.as_mut().ok_or_else(unavailable)?;
        let result = write(&mut live.store);
        drop(guard);
        result
    }

    /// Skip opportunistic compaction while a publication or cache write is in flight.
    ///
    /// # Errors
    /// Propagates a poisoned writer or failed compaction.
    pub fn try_compact_search_changelog(&self) -> Result<(), LomoError> {
        let guard = match self.live.try_lock() {
            Ok(guard) => guard,
            Err(TryLockError::WouldBlock) => return Ok(()),
            Err(TryLockError::Poisoned(error)) => {
                return Err(storage("store_lock_poisoned", &error.to_string()));
            }
        };
        if let Some(live) = guard.as_ref() {
            live.store.compact_synced_search_changelog()?;
        }
        drop(guard);
        Ok(())
    }

    /// Promote a verified rebuild with readers already excluded. No callback can reopen
    /// the old inode or see a gap between the two renames.
    ///
    /// # Errors
    /// Propagates replacement or reopen failures. A failed reopen leaves the slot unavailable.
    pub fn replace(&self, prepared: PreparedSafRebuildReplace) -> Result<RebuildResult, LomoError> {
        prepared.require_target(&self.root)?;
        let mut guard = self.lock()?;
        *guard = None;
        let result = prepared.commit_replace();
        let reopened = LiveProjection::open(&self.root).map_err(|error| {
            storage(
                "projection_reopen_failed",
                &format!("{error}; rebuild result: {result:?}"),
            )
        })?;
        *guard = Some(reopened);
        drop(guard);
        result
    }

    pub(crate) fn with_saf_connection<R>(
        &self,
        action: impl FnOnce(&mut Connection) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        let mut guard = self.lock()?;
        self.refresh_if_replaced(&mut guard)?;
        let live = guard.as_mut().ok_or_else(unavailable)?;
        let result = action(&mut live.store.opened.connection);
        drop(guard);
        result
    }

    // A standalone provider handle can outlive an external rebuild.
    fn refresh_if_replaced(&self, slot: &mut Option<LiveProjection>) -> Result<(), LomoError> {
        let current = slot.as_ref().ok_or_else(unavailable)?;
        if capture_db_identity(&database_path(&self.root))? != Some(current.identity) {
            *slot = None;
            *slot = Some(LiveProjection::open(&self.root)?);
        }
        Ok(())
    }
}

fn unavailable() -> LomoError {
    storage("store_rebuilding", "projection writer unavailable")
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

fn capture_db_identity(db_path: &Path) -> Result<Option<DbFileIdentity>, LomoError> {
    match fs::metadata(db_path) {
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
