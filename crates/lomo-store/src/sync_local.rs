//! Read the verified path facts used by the sync planner.

use std::{collections::HashMap, path::Path};

use lomo_core::LomoError;
use rusqlite::Connection;

use crate::content_facts::fingerprint_content;
use crate::error::{conflict, from_sqlite, storage, validation};

/// Coarse local path fact for planner consumption (no body bytes).
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct SyncLocalPathFact {
    /// Workspace-relative path (e.g. `memos/id.md`).
    pub path: String,
    /// Content digest (sha256 hex of Markdown body).
    pub digest: String,
    /// Per-memo content revision fence.
    pub content_revision: u64,
    /// Memo identity (when the path is a memo body).
    pub memo_id: Option<String>,
    /// Verified attachment relative paths for this memo (media manifest).
    pub media_paths: Vec<String>,
}

/// Coarse local sync snapshot: path/digest/revision/media only.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct SyncLocalSnapshot {
    /// Durable workspace generation fence for this store open.
    pub workspace_generation: String,
    /// Core high-water revision at snapshot time.
    pub high_water_revision: u64,
    /// Path facts (memo bodies; media listed under `media_paths`).
    pub entries: Vec<SyncLocalPathFact>,
}

/// Loads a coarse local sync snapshot from an open store connection + workspace root.
///
/// # Errors
///
/// Storage / generation load failures. Fingerprint mismatch → conflict (fail closed).
pub fn snapshot_sync_view(
    connection: &Connection,
    workspace_root: &Path,
    high_water_revision: u64,
) -> Result<SyncLocalSnapshot, LomoError> {
    let generation = lomo_workspace::load_workspace_generation(workspace_root)?;
    let mut media_by_memo = load_all_media_paths(connection)?;
    let mut file_fingerprints: HashMap<String, String> = HashMap::new();
    let mut stmt = connection
        .prepare(
            "SELECT memo_id, source_path, file_fingerprint, content_revision \
             FROM memo ORDER BY source_path",
        )
        .map_err(|err| from_sqlite(&err))?;
    let rows = stmt
        .query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, i64>(3)?,
            ))
        })
        .map_err(|err| from_sqlite(&err))?;

    let mut entries = Vec::new();
    for row in rows {
        let (memo_id, source_path, fingerprint, content_revision_i64) =
            row.map_err(|err| from_sqlite(&err))?;
        let content_revision = u64::try_from(content_revision_i64).map_err(|_overflow| {
            validation(
                "invalid_content_revision",
                "content_revision out of u64 in sync snapshot",
            )
        })?;
        let media_paths = media_by_memo.remove(&memo_id).unwrap_or_else(Vec::new);
        if let Some(live) = file_fingerprints.get(&source_path) {
            if live != &fingerprint {
                return Err(conflict(
                    "sync_snapshot_fingerprint_mismatch",
                    "projection file_fingerprint does not match live workspace bytes",
                ));
            }
        } else {
            let body_path = workspace_root.join(&source_path);
            if body_path.exists() {
                let body = std::fs::read_to_string(&body_path).map_err(|err| {
                    storage(
                        "sync_snapshot_body_read_failed",
                        &format!(
                            "cannot read {} for sync snapshot: {err}",
                            body_path.display()
                        ),
                    )
                })?;
                let live = fingerprint_content(&body);
                if live != fingerprint {
                    return Err(conflict(
                        "sync_snapshot_fingerprint_mismatch",
                        "projection file_fingerprint does not match live workspace bytes",
                    ));
                }
                file_fingerprints.insert(source_path.clone(), live);
            }
        }
        entries.push(SyncLocalPathFact {
            path: source_path,
            digest: fingerprint,
            content_revision,
            memo_id: Some(memo_id),
            media_paths,
        });
    }

    Ok(SyncLocalSnapshot {
        workspace_generation: generation.as_str().to_owned(),
        high_water_revision,
        entries,
    })
}

fn load_all_media_paths(
    connection: &Connection,
) -> Result<HashMap<String, Vec<String>>, LomoError> {
    let mut stmt = connection
        .prepare(
            "SELECT memo_id, relative_path FROM attachment_ref ORDER BY memo_id, relative_path",
        )
        .map_err(|err| from_sqlite(&err))?;
    let rows = stmt
        .query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })
        .map_err(|err| from_sqlite(&err))?;
    let mut by_memo: HashMap<String, Vec<String>> = HashMap::new();
    for row in rows {
        let (memo_id, path) = row.map_err(|err| from_sqlite(&err))?;
        by_memo.entry(memo_id).or_default().push(path);
    }
    Ok(by_memo)
}
