//! Disposable content-digest cache for provider metadata observations.

use lomo_core::{LomoError, Sha256Digest};
use rusqlite::{OptionalExtension, TransactionBehavior, params};

use crate::{Store, error::from_sqlite};

pub const SYNC_FILE_DIGEST_DDL: &str = "
CREATE TABLE IF NOT EXISTS sync_file_digest (
    path TEXT PRIMARY KEY, observation TEXT NOT NULL, sha256 TEXT NOT NULL
) WITHOUT ROWID;
";

impl Store {
    /// Looks up verified bytes for platform observations in request order.
    ///
    /// # Errors
    /// Reports SQLite failures and corrupt cached digests.
    pub fn cached_sync_file_digests(
        &self,
        observations: &[(&str, &str)],
    ) -> Result<Vec<Option<Sha256Digest>>, LomoError> {
        let mut select = self
            .opened
            .connection
            .prepare("SELECT sha256 FROM sync_file_digest WHERE path = ?1 AND observation = ?2")
            .map_err(|error| from_sqlite(&error))?;
        observations
            .iter()
            .map(|(path, observation)| {
                let digest: Option<String> = select
                    .query_row(params![path, observation], |row| row.get(0))
                    .optional()
                    .map_err(|error| from_sqlite(&error))?;
                digest.as_deref().map(Sha256Digest::parse).transpose()
            })
            .collect()
    }

    /// Persists a bounded batch of metadata- and byte-verified observations.
    ///
    /// # Errors
    /// Reports SQLite transaction failures.
    pub fn record_sync_file_digests(
        &mut self,
        rows: &[(&str, &str, Sha256Digest)],
    ) -> Result<(), LomoError> {
        let transaction = self
            .opened
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        {
            let mut insert = transaction.prepare(
                "INSERT INTO sync_file_digest(path, observation, sha256) VALUES(?1, ?2, ?3)
                 ON CONFLICT(path) DO UPDATE SET observation = excluded.observation, sha256 = excluded.sha256",
            ).map_err(|error| from_sqlite(&error))?;
            for (path, observation, digest) in rows {
                insert
                    .execute(params![path, observation, digest.as_str()])
                    .map_err(|error| from_sqlite(&error))?;
            }
        }
        transaction.commit().map_err(|error| from_sqlite(&error))
    }
}
