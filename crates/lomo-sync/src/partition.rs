//! Canonical object-provider scopes for sharded workspaces.

use std::collections::BTreeSet;

use lomo_core::LomoError;
use lomo_store::SyncPartitionState;

use crate::error::validation;
use crate::{
    ContentDigest, PreparedRemoteBatch, PublishReceipt, RemoteCapabilities, RemotePathEntry,
    RemoteResolvedObject, RemoteSnapshot, RemoteSyncPort, SnapshotCompleteness, SyncPath,
    VerifiedRemoteState, VerifyExpectation,
};

/// A directory prefix with a component boundary. Values cannot escape the workspace.
#[derive(Clone, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub struct SyncPartition(String);

impl SyncPartition {
    /// Parses a year, media month, or recoverable trash directory.
    ///
    /// # Errors
    /// Rejects paths outside the canonical partition grammar.
    pub fn parse(raw: &str) -> Result<Self, LomoError> {
        let path = raw.strip_suffix('/').unwrap_or(raw);
        Self::for_directory(path).ok_or_else(|| {
            validation(
                "invalid_sync_partition",
                "expected a year, attachment month, or trash partition",
            )
        })
    }

    /// Selects an owned partition from a directory listing.
    #[must_use]
    pub fn for_directory(path: &str) -> Option<Self> {
        is_partition_directory(path).then(|| Self(format!("{path}/")))
    }

    pub(crate) fn from_discovered_directory(
        parent: &str,
        raw: &str,
    ) -> Result<Option<Self>, LomoError> {
        let path = raw.trim_end_matches('/');
        if path == parent.trim_end_matches('/') {
            return Ok(None);
        }
        if path
            .strip_prefix(parent)
            .is_none_or(|child| child.contains('/'))
        {
            return Err(validation(
                "invalid_remote_partition_directory",
                "discovery returned a directory outside its immediate children",
            ));
        }
        Ok(is_partition_directory(path).then(|| Self(format!("{path}/"))))
    }

    /// Resolves the canonical partition of a sharded user path.
    #[must_use]
    pub fn for_path(path: &str) -> Option<Self> {
        let prefix = partition_prefix(path)?;
        is_partition_directory(prefix.trim_end_matches('/')).then(|| Self(prefix.to_owned()))
    }

    /// Returns the slash-terminated prefix used by protocol adapters.
    #[must_use]
    pub fn prefix(&self) -> &str {
        &self.0
    }

    /// Tests whether the path is within this partition.
    #[must_use]
    pub fn contains(&self, path: &str) -> bool {
        path.strip_prefix(self.prefix())
            .is_some_and(|suffix| !suffix.is_empty())
    }
}

pub fn check_discovered_file(parent: &str, path: &str) -> Result<(), LomoError> {
    let Some(name) = path.strip_prefix(parent) else {
        return Err(validation(
            "invalid_remote_partition_directory",
            "remote discovery returned an object outside its prefix",
        ));
    };
    if name.contains('/') {
        return Err(validation(
            "invalid_remote_partition_directory",
            "remote discovery returned a non-child object",
        ));
    }
    let legacy_document =
        parent.is_empty() && crate::is_markdown_sync_path(path) && !path.starts_with('.');
    let legacy_media = !parent.is_empty()
        && crate::is_owned_sync_user_path(path)
        && lomo_workspace::attachment_media_class(path) != lomo_workspace::MediaClass::File;
    if legacy_document || legacy_media {
        return Err(validation(
            "remote_workspace_layout_conflict",
            "remote discovery found legacy workspace files outside the declared shard layout",
        ));
    }
    Ok(())
}

fn partition_prefix(path: &str) -> Option<&str> {
    let (root, rest) = path.split_once('/')?;
    if rest.is_empty() {
        return None;
    }
    let end = if matches!(root, "images" | "voice" | "media") {
        let (month, filename) = rest.split_once('/')?;
        if filename.is_empty() {
            return None;
        }
        root.len() + month.len() + 2
    } else {
        root.len() + 1
    };
    path.get(..end)
}

fn is_partition_directory(path: &str) -> bool {
    path == ".trash" || valid_year(path) || lomo_workspace::layout::is_media_month_partition(path)
}

fn valid_year(value: &str) -> bool {
    value.len() == 4 && value != "0000" && value.bytes().all(|byte| byte.is_ascii_digit())
}

/// Bounded remote audit selection for a sharded workspace.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum SyncPartitionSelection {
    /// Current year, current and previous media months, trash, and all dirty partitions.
    Hot { year: u16, month: u8 },
    /// Oldest unverified partitions, up to the caller's audit budget.
    Cold { limit: usize },
}

impl SyncPartitionSelection {
    /// Bounded audit batch used by the host's constrained background schedule.
    #[must_use]
    pub const fn scheduled_audit() -> Self {
        Self::Cold { limit: 10 }
    }
}

/// Selects hot partitions or the least recently verified cold partitions.
///
/// # Errors
/// Rejects invalid dates, invalid persisted partition keys, and zero audit budgets.
pub fn select_sync_partitions(
    selection: SyncPartitionSelection,
    states: &[SyncPartitionState],
) -> Result<Vec<SyncPartition>, LomoError> {
    match selection {
        SyncPartitionSelection::Hot { year, month } => {
            if !(1..=9999).contains(&year) || !(1..=12).contains(&month) {
                return Err(validation(
                    "invalid_sync_partition_date",
                    "invalid sync year or month",
                ));
            }
            let mut selected = BTreeSet::from([
                SyncPartition::parse(&format!("{year:04}"))?,
                SyncPartition::parse(".trash")?,
            ]);
            let previous = if month > 1 {
                Some((year, month - 1))
            } else if year > 1 {
                Some((year - 1, 12))
            } else {
                None
            };
            for (year, month) in std::iter::once((year, month)).chain(previous) {
                for namespace in ["images", "voice", "media"] {
                    selected.insert(SyncPartition::parse(&format!(
                        "{namespace}/{year:04}-{month:02}"
                    ))?);
                }
            }
            for state in states.iter().filter(|state| state.dirty_flag) {
                selected.insert(SyncPartition::parse(&state.partition_key)?);
            }
            Ok(selected.into_iter().collect())
        }
        SyncPartitionSelection::Cold { limit } => {
            if limit == 0 {
                return Err(validation(
                    "invalid_sync_audit_budget",
                    "sync audit budget must be positive",
                ));
            }
            let mut candidates: Vec<_> = states.iter().collect();
            candidates
                .sort_unstable_by_key(|state| (state.last_remote_audit_ms, &state.partition_key));
            candidates
                .into_iter()
                .take(limit)
                .map(|state| SyncPartition::parse(&state.partition_key))
                .collect()
        }
    }
}

pub struct WindowRemote<'a> {
    pub(crate) remote: &'a dyn RemoteSyncPort,
    pub(crate) paths: BTreeSet<String>,
    pub(crate) entries: Vec<RemotePathEntry>,
    pub(crate) completeness: SnapshotCompleteness,
}

impl RemoteSyncPort for WindowRemote<'_> {
    fn includes_path(&self, path: &str) -> bool {
        self.paths.contains(path)
    }

    fn list_remote(&self) -> Result<RemoteSnapshot, LomoError> {
        RemoteSnapshot::new(self.completeness, self.entries.clone())
    }

    fn remote_capabilities(&self) -> Result<RemoteCapabilities, LomoError> {
        self.remote.remote_capabilities()
    }

    fn publish(&self, batch: &PreparedRemoteBatch) -> Result<PublishReceipt, LomoError> {
        self.remote.publish(batch)
    }

    fn verify(&self, expectations: &[VerifyExpectation]) -> Result<VerifiedRemoteState, LomoError> {
        self.remote.verify(expectations)
    }

    fn resolve_remote_object(
        &self,
        path: &SyncPath,
    ) -> Result<Option<RemoteResolvedObject>, LomoError> {
        self.remote.resolve_remote_object(path)
    }

    fn load_object(
        &self,
        path: &SyncPath,
        digest: &ContentDigest,
    ) -> Result<Option<Vec<u8>>, LomoError> {
        self.remote.load_object(path, digest)
    }
}
