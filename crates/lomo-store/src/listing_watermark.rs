//! Directory-level comparisons over complete, path-ordered listing evidence.

use std::collections::BTreeMap;

use lomo_core::LomoError;
use lomo_workspace::{
    IMAGES_ROOT_NAME, MEDIA_ROOT_NAME, VOICE_ROOT_NAME, layout::is_media_month_partition,
};
use rusqlite::{Connection, params};

use crate::content_facts::ProjectionDigest;
use crate::error::{from_sqlite, validation};
use crate::rebuild::{WorkspaceListingDelta, diff_listing_rows};

pub const DIR_WATERMARK_DDL: &str = "
CREATE TABLE IF NOT EXISTS dir_watermark (
    directory TEXT PRIMARY KEY,
    child_count INTEGER NOT NULL,
    tree_digest TEXT NOT NULL
) WITHOUT ROWID;
";
pub const DIGEST_PREFIX: &str = "dirs-v2:";

#[derive(Default)]
pub struct DirectoryFacts {
    count: i64,
    digest: ProjectionDigest,
}

impl DirectoryFacts {
    pub fn record(&mut self, path: &str, token: &str) {
        self.count += 1;
        self.digest.update(path, token);
    }

    fn finish(self) -> (i64, String) {
        (self.count, self.digest.finish())
    }
}

pub fn partition_key(path: &str) -> &str {
    let Some((directory, tail)) = path.split_once('/') else {
        return "";
    };
    if let Some((month, _)) = tail.split_once('/')
        && let Some(partition) = path.get(..directory.len() + month.len() + 1)
        && is_media_month_partition(partition)
    {
        return partition;
    }
    directory
}

fn noncontiguous_partition(key: &str) -> bool {
    matches!(
        key,
        "" | IMAGES_ROOT_NAME | MEDIA_ROOT_NAME | VOICE_ROOT_NAME
    )
}

/// Computes the listing digest from a complete, path-ordered file observation.
#[must_use]
pub fn directory_listing_digest<'a>(
    listing: impl IntoIterator<Item = (&'a str, &'a str)>,
) -> String {
    let mut directories = BTreeMap::<&str, DirectoryFacts>::new();
    for (path, token) in listing {
        directories
            .entry(partition_key(path))
            .or_default()
            .record(path, token);
    }
    directory_digest(
        directories
            .into_iter()
            .map(|(path, facts)| (path, facts.finish())),
    )
}

fn directory_digest(
    directories: impl IntoIterator<Item = (impl AsRef<str>, (i64, String))>,
) -> String {
    let mut digest = ProjectionDigest::default();
    for (directory, (count, tree_digest)) in directories {
        digest.update(directory.as_ref(), &format!("{count}:{tree_digest}"));
    }
    format!("{DIGEST_PREFIX}{}", digest.finish())
}

pub fn persist_digest(connection: &Connection) -> Result<(), LomoError> {
    let digest = directory_digest(load(connection)?);
    crate::write_meta_string(connection, "workspace_listing_digest", &digest)
}

pub fn load(connection: &Connection) -> Result<BTreeMap<String, (i64, String)>, LomoError> {
    let mut select = connection
        .prepare("SELECT directory, child_count, tree_digest FROM dir_watermark")
        .map_err(|error| from_sqlite(&error))?;
    let rows = select
        .query_map([], |row| Ok((row.get(0)?, (row.get(1)?, row.get(2)?))))
        .map_err(|error| from_sqlite(&error))?;
    rows.collect::<Result<BTreeMap<_, _>, _>>()
        .map_err(|error| from_sqlite(&error))
}

pub fn persist(
    connection: &Connection,
    watermarks: BTreeMap<String, DirectoryFacts>,
) -> Result<(), LomoError> {
    connection
        .execute("DELETE FROM dir_watermark", [])
        .map_err(|error| from_sqlite(&error))?;
    for (path, facts) in watermarks {
        upsert(connection, &path, facts)?;
    }
    Ok(())
}

pub fn upsert(connection: &Connection, path: &str, facts: DirectoryFacts) -> Result<(), LomoError> {
    let (count, digest) = facts.finish();
    if count == 0 {
        connection.execute(
            "DELETE FROM dir_watermark WHERE directory = ?1",
            params![path],
        )
    } else {
        connection.execute(
            "INSERT INTO dir_watermark(directory, child_count, tree_digest) VALUES(?1, ?2, ?3)
             ON CONFLICT(directory) DO UPDATE SET
                 child_count = excluded.child_count, tree_digest = excluded.tree_digest",
            params![path, count, digest],
        )
    }
    .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

pub fn diff<'a>(
    connection: &Connection,
    current: impl IntoIterator<Item = (&'a str, &'a str)>,
    mut watermarks: BTreeMap<String, (i64, String)>,
) -> Result<WorkspaceListingDelta, LomoError> {
    let mut incoming = current.into_iter().peekable();
    let mut unsharded = BTreeMap::<&str, Vec<(&str, &str)>>::new();
    let mut previous = None;
    let mut delta = WorkspaceListingDelta {
        has_baseline: true,
        ..WorkspaceListingDelta::default()
    };
    while let Some((path, token)) = incoming.next() {
        check_order(&mut previous, path)?;
        let directory = partition_key(path);
        if noncontiguous_partition(directory) {
            unsharded.entry(directory).or_default().push((path, token));
            continue;
        }
        let mut files = vec![(path, token)];
        while let Some((path, token)) =
            incoming.next_if(|(next, _)| partition_key(next) == directory)
        {
            check_order(&mut previous, path)?;
            files.push((path, token));
        }
        merge_directory(
            connection,
            &mut delta,
            directory,
            files,
            watermarks.remove(directory).as_ref(),
        )?;
    }
    for (directory, files) in unsharded {
        merge_directory(
            connection,
            &mut delta,
            directory,
            files,
            watermarks.remove(directory).as_ref(),
        )?;
    }
    for (directory, stamp) in watermarks {
        merge_directory(connection, &mut delta, &directory, Vec::new(), Some(&stamp))?;
    }
    delta
        .upserts
        .sort_unstable_by(|left, right| left.path.cmp(&right.path));
    delta.removed.sort_unstable();
    Ok(delta)
}

fn check_order<'a>(previous: &mut Option<&'a str>, path: &'a str) -> Result<(), LomoError> {
    if previous.is_some_and(|last| last >= path) {
        return Err(validation(
            "invalid_workspace_listing_order",
            "complete workspace listing paths must be strictly increasing",
        ));
    }
    *previous = Some(path);
    Ok(())
}

fn merge_directory(
    connection: &Connection,
    delta: &mut WorkspaceListingDelta,
    directory: &str,
    files: Vec<(&str, &str)>,
    baseline: Option<&(i64, String)>,
) -> Result<(), LomoError> {
    let mut facts = DirectoryFacts::default();
    for (path, token) in &files {
        facts.record(path, token);
    }
    if baseline == Some(&facts.finish()) || (baseline.is_none() && files.is_empty()) {
        return Ok(());
    }
    let mut changed = diff_listing_rows(connection, Some(directory), files)?;
    delta.upserts.append(&mut changed.upserts);
    delta.removed.append(&mut changed.removed);
    Ok(())
}
