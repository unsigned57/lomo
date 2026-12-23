//! Private, disposable staging for a workspace layout preflight.

use std::borrow::Cow;
use std::path::Path;

use lomo_core::LomoError;
use lomo_workspace::{
    AttachmentBasename, AttachmentDestinationLookup, normalize_attachment_reference,
};
use rusqlite::{Connection, OptionalExtension, params};
use tempfile::NamedTempFile;

use crate::control_db::{
    ControlStore, WorkspaceLayoutMigrationAction, WorkspaceLayoutMigrationFile,
};
use crate::error::{corruption, from_sqlite, storage, validation};

pub struct WorkspaceLayoutPlan {
    connection: Connection,
    _file: NamedTempFile,
}

impl WorkspaceLayoutPlan {
    /// Creates a disposable SQLite plan in the private exchange directory.
    ///
    /// # Errors
    /// Reports temporary storage or database initialization failures.
    pub fn open(exchange: &Path) -> Result<Self, LomoError> {
        let file = NamedTempFile::new_in(exchange)
            .map_err(|error| storage("workspace_migration_plan_failed", &error.to_string()))?;
        let connection = Connection::open(file.path()).map_err(|err| from_sqlite(&err))?;
        connection
            .execute_batch(
                "PRAGMA synchronous = OFF;
                 CREATE TABLE input(
                    path TEXT PRIMARY KEY, media INTEGER NOT NULL, bytes INTEGER NOT NULL
                 ) WITHOUT ROWID;
                 CREATE INDEX input_by_kind ON input(media, path);
                 CREATE TABLE attachment_date(
                    key TEXT PRIMARY KEY, day TEXT NOT NULL
                 ) WITHOUT ROWID;
                 CREATE TABLE media(
                    source TEXT PRIMARY KEY, normalized TEXT NOT NULL, basename TEXT NOT NULL,
                    destination TEXT NOT NULL UNIQUE, digest TEXT NOT NULL
                 ) WITHOUT ROWID;
                 CREATE INDEX media_exact ON media(normalized, source DESC);
                 CREATE INDEX media_basename ON media(basename, destination);
                 CREATE TABLE document(
                    source TEXT PRIMARY KEY, destination TEXT NOT NULL UNIQUE,
                    source_digest TEXT NOT NULL, destination_digest TEXT NOT NULL,
                    payload BLOB NOT NULL
                 ) WITHOUT ROWID;",
            )
            .map_err(|err| from_sqlite(&err))?;
        Ok(Self {
            connection,
            _file: file,
        })
    }

    /// Stages one verified listing page. Repeated paths fail the preflight.
    ///
    /// # Errors
    /// Reports duplicate paths, unrepresentable sizes and database failures.
    pub fn add_inputs<'a>(
        &mut self,
        inputs: impl Iterator<Item = (&'a str, bool, u64)>,
    ) -> Result<(), LomoError> {
        let tx = self
            .connection
            .transaction()
            .map_err(|err| from_sqlite(&err))?;
        {
            let mut statement = tx
                .prepare("INSERT INTO input(path, media, bytes) VALUES (?1, ?2, ?3)")
                .map_err(|err| from_sqlite(&err))?;
            for (path, media, bytes) in inputs {
                let bytes = i64::try_from(bytes)
                    .map_err(|err| validation("workspace_migration_file_size", &err.to_string()))?;
                statement
                    .execute(params![path, media, bytes])
                    .map_err(|err| from_sqlite(&err))?;
            }
        }
        tx.commit().map_err(|err| from_sqlite(&err))
    }

    /// Returns the number of staged input files of the given kind.
    ///
    /// # Errors
    /// Reports database failures.
    pub fn input_count(&self, media: bool) -> Result<u64, LomoError> {
        let count: i64 = self
            .connection
            .query_row(
                "SELECT count(*) FROM input WHERE media = ?1",
                [media],
                |row| row.get(0),
            )
            .map_err(|err| from_sqlite(&err))?;
        Ok(u64::try_from(count).unwrap_or(0))
    }

    /// Visits staged paths in canonical path order.
    ///
    /// # Errors
    /// Reports database and visitor failures.
    pub fn visit_inputs(
        &self,
        media: bool,
        mut visit: impl FnMut(String, u64) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        let mut statement = self
            .connection
            .prepare("SELECT path, bytes FROM input WHERE media = ?1 ORDER BY path")
            .map_err(|err| from_sqlite(&err))?;
        let mut rows = statement.query([media]).map_err(|err| from_sqlite(&err))?;
        while let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? {
            let bytes: i64 = row.get(1).map_err(|err| from_sqlite(&err))?;
            let bytes = u64::try_from(bytes)
                .map_err(|err| corruption("workspace_migration_file_size", &err.to_string()))?;
            visit(row.get(0).map_err(|err| from_sqlite(&err))?, bytes)?;
        }
        Ok(())
    }

    /// Records the earliest canonical day known for each attachment.
    ///
    /// # Errors
    /// Reports database failures.
    pub fn add_attachment_dates(
        &self,
        keys: impl Iterator<Item = String>,
        day: &str,
    ) -> Result<(), LomoError> {
        let mut statement = self
            .connection
            .prepare(
                "INSERT INTO attachment_date(key, day) VALUES (?1, ?2)
                 ON CONFLICT(key) DO UPDATE SET day = min(attachment_date.day, excluded.day)",
            )
            .map_err(|err| from_sqlite(&err))?;
        for key in keys {
            statement
                .execute(params![key, day])
                .map_err(|err| from_sqlite(&err))?;
        }
        Ok(())
    }

    /// Looks up the exact attachment's earliest day, then its legacy basename.
    ///
    /// # Errors
    /// Reports database failures.
    pub fn attachment_date(
        &self,
        source: &str,
        basename: &str,
    ) -> Result<Option<String>, LomoError> {
        self.connection
            .prepare(
                "SELECT coalesce(
                    (SELECT day FROM attachment_date WHERE key = ?1),
                    (SELECT day FROM attachment_date WHERE key = ?2)
                 )",
            )
            .and_then(|mut statement| {
                statement.query_row(params![source, basename], |row| row.get(0))
            })
            .map_err(|err| from_sqlite(&err))
    }

    /// Checks if another staged media file already uses this destination.
    ///
    /// # Errors
    /// Reports database failures.
    pub fn has_destination(&self, destination: &str) -> Result<bool, LomoError> {
        self.connection
            .prepare("SELECT EXISTS(SELECT 1 FROM media WHERE destination = ?1)")
            .and_then(|mut statement| statement.query_row([destination], |row| row.get(0)))
            .map_err(|err| from_sqlite(&err))
    }

    /// Stages a verified media move.
    ///
    /// # Errors
    /// Reports invalid paths, duplicate destinations and database failures.
    pub fn add_media(
        &self,
        source: &str,
        destination: &str,
        digest: &str,
    ) -> Result<(), LomoError> {
        let normalized = normalize_attachment_reference(source).ok_or_else(|| {
            validation(
                "invalid_attachment_mapping",
                "attachment mapping original name is empty",
            )
        })?;
        let basename = normalized.rsplit('/').next().unwrap_or(normalized.as_str());
        self.connection
            .prepare(
                "INSERT INTO media(source, normalized, basename, destination, digest)
                 VALUES (?1, ?2, ?3, ?4, ?5)",
            )
            .and_then(|mut statement| {
                statement.execute(params![source, normalized, basename, destination, digest])
            })
            .map_err(|err| from_sqlite(&err))?;
        Ok(())
    }

    /// Stages a document after the caller checks its identity transition. The complete
    /// preflight runs before taking the durable control transaction.
    ///
    /// # Errors
    /// Reports conflicting destinations or private storage failures.
    pub fn add_document(&self, file: &WorkspaceLayoutMigrationFile) -> Result<(), LomoError> {
        if file.action != WorkspaceLayoutMigrationAction::WriteDocument {
            return Err(validation(
                "invalid_migration_action",
                "expected document rewrite",
            ));
        }
        self.connection
            .execute(
                "INSERT INTO document(source,destination,source_digest,destination_digest,payload)
             VALUES (?1,?2,?3,?4,?5)",
                params![
                    file.source_path,
                    file.destination_path,
                    file.source_digest,
                    file.destination_digest,
                    file.destination_payload
                ],
            )
            .map_err(|err| from_sqlite(&err))?;
        Ok(())
    }

    /// Publishes the complete verified plan in one control transaction.
    ///
    /// # Errors
    /// Reports failures reading staged evidence or committing the durable journal.
    pub fn publish(&self, control: &mut ControlStore) -> Result<(), LomoError> {
        let mut media = self
            .connection
            .prepare("SELECT source, destination, digest FROM media ORDER BY source")
            .map_err(|err| from_sqlite(&err))?;
        let mut documents = self
            .connection
            .prepare("SELECT source,destination,source_digest,destination_digest,payload FROM document ORDER BY source")
            .map_err(|err| from_sqlite(&err))?;
        let media = media
            .query_map([], |row| {
                let digest: String = row.get(2)?;
                Ok(WorkspaceLayoutMigrationFile {
                    source_path: row.get(0)?,
                    destination_path: row.get(1)?,
                    source_digest: digest.clone(),
                    destination_digest: digest,
                    destination_payload: None,
                    action: WorkspaceLayoutMigrationAction::CopyMedia,
                })
            })
            .map_err(|err| from_sqlite(&err))?;
        let documents = documents
            .query_map([], |row| {
                Ok(WorkspaceLayoutMigrationFile {
                    source_path: row.get(0)?,
                    destination_path: row.get(1)?,
                    source_digest: row.get(2)?,
                    destination_digest: row.get(3)?,
                    destination_payload: Some(row.get(4)?),
                    action: WorkspaceLayoutMigrationAction::WriteDocument,
                })
            })
            .map_err(|err| from_sqlite(&err))?;
        control.begin_workspace_layout_migration(
            media
                .chain(documents)
                .map(|row| row.map_err(|err| from_sqlite(&err))),
        )
    }
}

impl AttachmentDestinationLookup for WorkspaceLayoutPlan {
    fn exact(&self, path: &str) -> Result<Option<Cow<'_, str>>, LomoError> {
        self.connection
            .prepare(
                "SELECT destination FROM media WHERE normalized = ?1 ORDER BY source DESC LIMIT 1",
            )
            .and_then(|mut statement| statement.query_row([path], |row| row.get(0)).optional())
            .map_err(|err| from_sqlite(&err))
            .map(|value| value.map(Cow::Owned))
    }

    fn basename(&self, name: &str) -> Result<AttachmentBasename<'_>, LomoError> {
        let mut statement = self
            .connection
            .prepare("SELECT destination FROM media WHERE basename = ?1 LIMIT 2")
            .map_err(|err| from_sqlite(&err))?;
        let mut rows = statement.query([name]).map_err(|err| from_sqlite(&err))?;
        let Some(first) = rows.next().map_err(|err| from_sqlite(&err))? else {
            return Ok(AttachmentBasename::Missing);
        };
        let destination = first.get(0).map_err(|err| from_sqlite(&err))?;
        if rows.next().map_err(|err| from_sqlite(&err))?.is_some() {
            return Ok(AttachmentBasename::Ambiguous);
        }
        Ok(AttachmentBasename::Unique(Cow::Owned(destination)))
    }
}
