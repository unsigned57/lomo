//! Prepare the V2 history and pin/trash trees under the private staging root.
//! The layout head commits both. Before publication a retry may encounter a tree
//! already installed by an interrupted attempt; only identical records can be reused.

use std::fs;
use std::path::Path;

use serde::Deserialize;

use crate::history_v2::{
    self, HistoryHead, HistoryRevisionV2, StateHead, StateRevisionCreate, StateRevisionV2,
    validate_parent_closure,
};
use crate::layout::{
    LomoLayoutVersion, WorkspaceLayout, read_layout_version, write_layout_head_v2,
};
use crate::limits::{corruption, storage};
use crate::lomo_record::{HistorySnapshotV1, LomoRecordKind, read_record};

/// Result of a successful migration.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MigrationResult {
    pub history_revisions_written: u64,
    pub state_revisions_written: u64,
    pub memo_heads: u64,
    pub layout: LomoLayoutVersion,
}

/// Converts the legacy records, leaving all user Markdown and media untouched.
/// After activation a retry only retires the old internal trees.
///
/// # Errors
/// Unreadable records, conflicting generations and storage errors stop migration.
/// A damaged layout head cannot authorize replacement of a published generation.
pub fn migrate_history_state_v1_to_v2(
    workspace_root: &Path,
) -> Result<MigrationResult, lomo_core::LomoError> {
    let v1 = WorkspaceLayout::for_workspace_with_layout(workspace_root, LomoLayoutVersion::V1);
    if read_layout_version(workspace_root)? == LomoLayoutVersion::V2 {
        // Layout head is authority. Finish residual internal cleanup only (crash-after-head recovery).
        retire_legacy(&v1)?;
        return Ok(MigrationResult {
            history_revisions_written: 0,
            state_revisions_written: 0,
            memo_heads: 0,
            layout: LomoLayoutVersion::V2,
        });
    }

    let staging_root = &v1.migration_staging;
    clean_staging(staging_root)?;
    let (all_revisions, heads) = migrate_history_rows(&v1)?;
    let staged_paths = create_staged_layout(workspace_root, staging_root)?;
    stage_history_objects(&staged_paths, &all_revisions, &heads)?;
    let state_written = stage_state_objects(&staged_paths, &v1)?;

    validate_staged_history(&staged_paths, &all_revisions)?;
    let next = WorkspaceLayout::for_workspace_with_layout(workspace_root, LomoLayoutVersion::V2);
    promote_dir(&staged_paths.history, &next.history)?;
    promote_dir(&staged_paths.state, &next.state)?;
    write_layout_head_v2(workspace_root)?;

    retire_legacy(&v1)?;

    Ok(MigrationResult {
        history_revisions_written: all_revisions.len() as u64,
        state_revisions_written: state_written,
        memo_heads: heads.len() as u64 + state_written,
        layout: LomoLayoutVersion::V2,
    })
}

fn retire_legacy(v1: &WorkspaceLayout) -> Result<(), lomo_core::LomoError> {
    retire_v1_tree(&v1.history)?;
    retire_v1_tree(&v1.state)?;
    clean_staging(&v1.migration_staging)
}

fn clean_staging(path: &Path) -> Result<(), lomo_core::LomoError> {
    match fs::remove_dir_all(path) {
        Ok(()) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(storage(
            "migration_staging_clean_failed",
            &error.to_string(),
        )),
    }
}

fn migrate_history_rows(
    v1: &WorkspaceLayout,
) -> Result<(Vec<HistoryRevisionV2>, Vec<HistoryHead>), lomo_core::LomoError> {
    let mut rows =
        read_legacy::<HistorySnapshotV1>(&v1.history, LomoRecordKind::History, "history")?;
    rows.sort_by(|a, b| a.memo_id.cmp(&b.memo_id).then(a.revision.cmp(&b.revision)));
    let mut revisions: Vec<HistoryRevisionV2> = Vec::with_capacity(rows.len());
    let mut heads = Vec::new();
    let mut rows = rows.into_iter().peekable();
    while let Some(row) = rows.next() {
        let parent = revisions.last().filter(|p| p.memo_id == row.memo_id);
        let revision = HistoryRevisionV2::create(
            &row.memo_id,
            parent.map_or(&[], std::slice::from_ref),
            row.content,
            &row.file_fingerprint,
            &format!("v1_revision={}", row.revision),
            row.created_at_ms,
        )?;
        if rows.peek().is_none_or(|next| next.memo_id != row.memo_id) {
            heads.push(HistoryHead {
                memo_id: row.memo_id,
                head_revision_id: revision.revision_id.clone(),
            });
        }
        revisions.push(revision);
    }
    validate_parent_closure(&revisions)?;
    Ok((revisions, heads))
}

fn create_staged_layout(
    workspace_root: &Path,
    staging_root: &Path,
) -> Result<WorkspaceLayout, lomo_core::LomoError> {
    let staged = WorkspaceLayout::for_staged_root(workspace_root, staging_root);
    for (tree, code) in [
        (&staged.history, "migration_stage_history_failed"),
        (&staged.state, "migration_stage_state_failed"),
    ] {
        for directory in ["objects", "heads"] {
            fs::create_dir_all(tree.join(directory)).map_err(|error| {
                storage(code, &format!("cannot create staged {directory}: {error}"))
            })?;
        }
    }
    Ok(staged)
}

fn stage_history_objects(
    staged_paths: &WorkspaceLayout,
    all_revisions: &[HistoryRevisionV2],
    heads: &[HistoryHead],
) -> Result<(), lomo_core::LomoError> {
    for rev in all_revisions {
        history_v2::write_history_revision(staged_paths, rev)?;
    }
    for head in heads {
        history_v2::write_history_head(staged_paths, head)?;
    }
    Ok(())
}

fn stage_state_objects(
    staged_paths: &WorkspaceLayout,
    v1: &WorkspaceLayout,
) -> Result<u64, lomo_core::LomoError> {
    let v1_state_rows = read_legacy::<V1StateBody>(&v1.state, LomoRecordKind::State, "state")?;
    let mut seen = std::collections::BTreeSet::new();
    for row in &v1_state_rows {
        if !seen.insert(&row.memo_id) {
            return Err(corruption(
                "migration_duplicate_state",
                "two legacy state records claim the same memo",
            ));
        }
        let rev = StateRevisionV2::create(StateRevisionCreate {
            memo_id: &row.memo_id,
            parent: None,
            pinned: row.pinned,
            trashed: row.trashed,
            pinned_at_ms: row.pinned_at_ms,
            trashed_at_ms: row.trashed_at_ms,
            pin_operation_id: None,
            trash_operation_id: None,
            canonical_metadata: "v1_state",
            created_at_ms: 0,
        })?;
        history_v2::write_state_revision(staged_paths, &rev)?;
        history_v2::write_state_head(
            staged_paths,
            &StateHead {
                memo_id: row.memo_id.clone(),
                head_revision_id: rev.revision_id,
            },
        )?;
    }
    Ok(v1_state_rows.len() as u64)
}

fn validate_staged_history(
    staged_paths: &WorkspaceLayout,
    all_revisions: &[HistoryRevisionV2],
) -> Result<(), lomo_core::LomoError> {
    for expected in all_revisions {
        if history_v2::read_history_revision(staged_paths, &expected.revision_id)? != *expected {
            return Err(corruption(
                "migration_history_digest_mismatch",
                "staged history differs from the legacy revision",
            ));
        }
    }
    Ok(())
}

fn promote_dir(from: &Path, to: &Path) -> Result<(), lomo_core::LomoError> {
    // An archive without revisions or pins has no corresponding legacy tree.
    if let Some(parent) = to.parent() {
        fs::create_dir_all(parent)
            .map_err(|error| storage("migration_promote_parent_failed", &error.to_string()))?;
    }
    let read_failed =
        |error: std::io::Error| storage("migration_destination_read_failed", &error.to_string());
    match to.symlink_metadata() {
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(read_failed(error)),
        Ok(meta) if meta.is_dir() && fs::read_dir(to).map_err(read_failed)?.next().is_none() => {
            // ensure_layout may have created this placeholder. A concurrent write
            // makes remove_dir fail without touching any records.
            fs::remove_dir(to).map_err(read_failed)?;
        }
        Ok(_) if same_staged_tree(from, to).map_err(read_failed)? => return Ok(()),
        Ok(_) => {
            return Err(corruption(
                "migration_destination_conflict",
                "existing V2 records differ from the legacy generation",
            ));
        }
    }
    fs::rename(from, to).map_err(|err| {
        storage(
            "migration_promote_rename_failed",
            &format!(
                "cannot promote {} -> {}: {err}",
                from.display(),
                to.display()
            ),
        )
    })
}

// The staged side is a freshly generated tree with two levels. Only descend
// into real directories that also exist on that side, never follow destination links.
fn same_staged_tree(staged: &Path, installed: &Path) -> std::io::Result<bool> {
    if !installed.symlink_metadata()?.is_dir() {
        return Ok(false);
    }
    let mut names = fs::read_dir(installed)?
        .map(|entry| entry.map(|entry| entry.file_name()))
        .collect::<std::io::Result<std::collections::BTreeSet<_>>>()?;
    for entry in fs::read_dir(staged)? {
        let entry = entry?;
        if !names.remove(&entry.file_name()) {
            return Ok(false);
        }
        let candidate = installed.join(entry.file_name());
        if entry.file_type()?.is_dir() {
            if !same_staged_tree(&entry.path(), &candidate)? {
                return Ok(false);
            }
        } else {
            let meta = candidate.symlink_metadata()?;
            if !meta.is_file()
                || meta.len() != entry.metadata()?.len()
                || fs::read(candidate)? != fs::read(entry.path())?
            {
                return Ok(false);
            }
        }
    }
    Ok(names.is_empty())
}

fn retire_v1_tree(path: &Path) -> Result<(), lomo_core::LomoError> {
    if !path.exists() {
        return Ok(());
    }
    let retired = path.with_extension("v1-retired");
    // If already retired, leave it.
    if retired.exists() {
        return Ok(());
    }
    fs::rename(path, &retired).map_err(|err| {
        storage(
            "migration_retire_v1_failed",
            &format!(
                "cannot retire v1 tree {} -> {}: {err}",
                path.display(),
                retired.display()
            ),
        )
    })?;
    Ok(())
}

fn read_legacy<T: serde::de::DeserializeOwned>(
    dir: &Path,
    kind: LomoRecordKind,
    label: &str,
) -> Result<Vec<T>, lomo_core::LomoError> {
    let list_failed = |error: std::io::Error| {
        storage(
            &format!("migration_v1_{label}_list_failed"),
            &error.to_string(),
        )
    };
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(error) => return Err(list_failed(error)),
    };
    let mut rows = Vec::new();
    for entry in entries {
        let path = entry.map_err(list_failed)?.path();
        if path.extension().is_none_or(|ext| ext != "rec") {
            continue;
        }
        let payload = read_record(&path)?.payload;
        if payload.kind != kind {
            return Err(corruption(
                &format!("migration_v1_{label}_kind_mismatch"),
                &format!("expected a v1 {label} record"),
            ));
        }
        rows.push(serde_json::from_str(&payload.body_json).map_err(|error| {
            corruption(
                &format!("migration_v1_{label}_payload_invalid"),
                &format!("cannot decode v1 {label} body: {error}"),
            )
        })?);
    }
    Ok(rows)
}

#[derive(Deserialize)]
struct V1StateBody {
    memo_id: String,
    pinned: bool,
    trashed: bool,
    pinned_at_ms: Option<i64>,
    trashed_at_ms: Option<i64>,
    #[serde(default, rename = "tags")]
    _tags: Vec<String>,
}
