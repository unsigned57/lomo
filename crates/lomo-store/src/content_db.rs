//! Immutable compressed bodies referenced by the hot projection.

use std::{
    path::Path,
    sync::{Arc, Mutex, MutexGuard},
    time::Duration,
};

use lomo_core::LomoError;
use rusqlite::{Connection, OpenFlags, OptionalExtension, functions::FunctionFlags, params};

use crate::error::{corruption, from_sqlite, storage, validation};

pub const FILE_NAME: &str = "content.db";
const MAX_BODY_BYTES: usize = 32 * 1024 * 1024;
const COMPRESSION_LEVEL: i32 = 3;
const DDL: &str = "
CREATE TABLE IF NOT EXISTS body_blob (
    digest BLOB PRIMARY KEY CHECK(length(digest) = 32),
    raw_bytes INTEGER NOT NULL CHECK(raw_bytes BETWEEN 0 AND 33554432),
    zstd_body BLOB NOT NULL CHECK(length(zstd_body) <= 34603008)
) STRICT, WITHOUT ROWID;
";

struct ContentDb {
    connection: Connection,
}

impl ContentDb {
    fn open(hot_path: &Path, flags: OpenFlags) -> Result<Self, LomoError> {
        let path = hot_path.with_file_name(FILE_NAME);
        let connection =
            Connection::open_with_flags(path, flags).map_err(|error| from_sqlite(&error))?;
        connection
            .busy_timeout(Duration::from_millis(u64::from(crate::BUSY_TIMEOUT_MS)))
            .map_err(|error| from_sqlite(&error))?;
        connection
            .pragma_update(None, "cache_size", -2048_i32)
            .map_err(|error| from_sqlite(&error))?;
        if flags.contains(OpenFlags::SQLITE_OPEN_READ_WRITE) {
            let mode: String = connection
                .pragma_update_and_check(None, "journal_mode", "WAL", |row| row.get(0))
                .map_err(|error| from_sqlite(&error))?;
            if mode != "wal" {
                return Err(storage(
                    "content_journal_mode",
                    "content database requires WAL",
                ));
            }
            connection
                .pragma_update(None, "synchronous", "NORMAL")
                .map_err(|error| from_sqlite(&error))?;
        }
        if flags.contains(OpenFlags::SQLITE_OPEN_CREATE) {
            connection
                .execute_batch(DDL)
                .map_err(|error| from_sqlite(&error))?;
        }
        connection
            .prepare("SELECT digest, raw_bytes, zstd_body FROM body_blob LIMIT 0")
            .map_err(|error| from_sqlite(&error))?;
        Ok(Self { connection })
    }

    fn read_compressed(&self, digest: blake3::Hash) -> Result<(usize, Vec<u8>), LomoError> {
        let Some((len, payload)): Option<(i64, Vec<u8>)> = self
            .connection
            .prepare_cached(
                "SELECT raw_bytes, CASE WHEN length(zstd_body) <= 34603008
                      THEN zstd_body END FROM body_blob WHERE digest = ?1",
            )
            .and_then(|mut select| {
                select
                    .query_row(params![digest.as_bytes().as_slice()], |row| {
                        Ok((row.get(0)?, row.get(1)?))
                    })
                    .optional()
            })
            .map_err(|error| from_sqlite(&error))?
        else {
            return Err(corruption(
                "projection_body_missing",
                "body digest is absent from content.db",
            ));
        };
        let size = usize::try_from(len)
            .map_err(|error| corruption("invalid_projection_body_length", &error.to_string()))?;
        if size > MAX_BODY_BYTES {
            return Err(corruption(
                "invalid_projection_body_length",
                "body exceeds content byte limit",
            ));
        }
        Ok((size, payload))
    }

    fn stage(&self, body: &str) -> Result<Vec<u8>, LomoError> {
        if body.len() > MAX_BODY_BYTES {
            return Err(validation(
                "projection_body_too_large",
                "body exceeds content byte limit",
            ));
        }
        let digest = blake3::hash(body.as_bytes());
        let digest = digest.as_bytes().as_slice();
        let present: bool = self
            .connection
            .prepare_cached("SELECT EXISTS(SELECT 1 FROM body_blob WHERE digest = ?1)")
            .and_then(|mut select| select.query_row(params![digest], |row| row.get(0)))
            .map_err(|error| from_sqlite(&error))?;
        if !present {
            let payload = zstd::bulk::compress(body.as_bytes(), COMPRESSION_LEVEL)
                .map_err(|error| storage("projection_body_compress_failed", &error.to_string()))?;
            let size = i64::try_from(body.len())
                .map_err(|error| validation("projection_body_too_large", &error.to_string()))?;
            self.connection
                .prepare_cached(
                    "INSERT INTO body_blob VALUES (?1, ?2, ?3) ON CONFLICT(digest) DO NOTHING",
                )
                .and_then(|mut insert| insert.execute(params![digest, size, payload]))
                .map_err(|error| from_sqlite(&error))?;
        }
        Ok(digest.to_vec())
    }
}

pub fn register_writer(hot: &Connection, hot_path: &Path, create: bool) -> Result<(), LomoError> {
    let mut flags = OpenFlags::SQLITE_OPEN_READ_WRITE;
    flags.set(OpenFlags::SQLITE_OPEN_CREATE, create);
    let content = Arc::new(Mutex::new(ContentDb::open(hot_path, flags)?));
    register_read_function(hot, Arc::clone(&content))?;
    let staging = Arc::clone(&content);
    hot.create_scalar_function(
        "lomo_stage_body",
        1,
        FunctionFlags::SQLITE_DIRECTONLY,
        move |ctx| {
            let body: Option<String> = ctx.get(0)?;
            body.as_deref()
                .map(|body| {
                    lock(&staging)
                        .and_then(|state| state.stage(body))
                        .map_err(sql_error)
                })
                .transpose()
        },
    )
    .map_err(|error| from_sqlite(&error))?;
    hot.create_scalar_function(
        "lomo_content_batch",
        1,
        FunctionFlags::SQLITE_DIRECTONLY,
        move |ctx| {
            let command = match ctx.get::<u8>(0)? {
                0 => "BEGIN IMMEDIATE",
                1 => "COMMIT",
                2 => "ROLLBACK",
                _ => {
                    return Err(sql_error(validation(
                        "invalid_content_batch",
                        "invalid content transaction command",
                    )));
                }
            };
            lock(&content)
                .map_err(sql_error)?
                .connection
                .execute_batch(command)?;
            Ok(1)
        },
    )
    .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

/// Commits the immutable payloads first. A failed hot commit can only leave unreachable data.
pub fn with_batch<T>(
    hot: &Connection,
    write_hot_rows: impl FnOnce() -> Result<T, LomoError>,
) -> Result<T, LomoError> {
    content_batch(hot, 0)?;
    match write_hot_rows().and_then(|output| {
        content_batch(hot, 1)?;
        Ok(output)
    }) {
        Ok(value) => Ok(value),
        Err(error) => {
            content_batch(hot, 2)?;
            Err(error)
        }
    }
}

fn content_batch(hot: &Connection, command: u8) -> Result<(), LomoError> {
    hot.query_row(
        "SELECT lomo_content_batch(?1)",
        params![command],
        |_| Ok(()),
    )
    .map_err(|error| from_sqlite(&error))
}

pub fn register_reader(hot: &Connection, hot_path: &Path) -> Result<(), LomoError> {
    let content = ContentDb::open(hot_path, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    register_read_function(hot, Arc::new(Mutex::new(content)))
}

pub fn verify_integrity(hot_path: &Path) -> Result<(), LomoError> {
    let content = ContentDb::open(hot_path, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    if !crate::open::quick_integrity(&content.connection)? {
        return Err(corruption(
            "sqlite_content_integrity_failed",
            "content.db did not pass SQLite quick_check",
        ));
    }
    Ok(())
}

fn parse_digest(digest: &[u8]) -> Result<blake3::Hash, LomoError> {
    Ok(blake3::Hash::from_bytes(digest.try_into().map_err(
        |_length_error| {
            corruption(
                "invalid_projection_body_key",
                "expected a 32 byte body digest",
            )
        },
    )?))
}

fn decompress_and_verify(
    digest: blake3::Hash,
    size: usize,
    payload: &[u8],
) -> Result<String, LomoError> {
    let bytes = zstd::bulk::decompress(payload, size)
        .map_err(|error| corruption("invalid_projection_body", &error.to_string()))?;
    if bytes.len() != size || blake3::hash(&bytes) != digest {
        return Err(corruption(
            "invalid_projection_body",
            "body length or digest disagrees with its reference",
        ));
    }
    String::from_utf8(bytes)
        .map_err(|error| corruption("invalid_projection_body", &error.to_string()))
}

fn register_read_function(
    hot: &Connection,
    content: Arc<Mutex<ContentDb>>,
) -> Result<(), LomoError> {
    hot.create_scalar_function(
        "lomo_read_body",
        1,
        FunctionFlags::SQLITE_DIRECTONLY,
        move |ctx| {
            let digest: Option<Vec<u8>> = ctx.get(0)?;
            digest
                .as_deref()
                .map(|digest| {
                    let parsed = parse_digest(digest).map_err(sql_error)?;
                    let (size, payload) = lock(&content)
                        .and_then(|state| state.read_compressed(parsed))
                        .map_err(sql_error)?;
                    decompress_and_verify(parsed, size, &payload).map_err(sql_error)
                })
                .transpose()
        },
    )
    .map_err(|error| from_sqlite(&error))
}

fn lock(content: &Mutex<ContentDb>) -> Result<MutexGuard<'_, ContentDb>, LomoError> {
    content
        .lock()
        .map_err(|error| storage("content_database_lock", &error.to_string()))
}

fn sql_error(error: LomoError) -> rusqlite::Error {
    rusqlite::Error::UserFunctionError(Box::new(error))
}
