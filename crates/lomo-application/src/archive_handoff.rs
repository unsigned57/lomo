//! Annual archive handoff through platform-owned file streams.

use std::{
    collections::{BTreeMap, BTreeSet},
    fs::{self, File, OpenOptions},
    io::{BufRead, BufReader, BufWriter, Read, Write},
    path::{Path, PathBuf},
};

use lomo_archive::{VerifiedArchiveFile, VolumeHandoff, VolumeWriter};
use lomo_core::{
    CapabilityToken, ExpectedFingerprint, LomoError, RelativeWorkspacePath, StagedArtifactSource,
    WorkspaceTarget,
};
use lomo_store::{ControlStore, ProjectionDigest, RebuildResult};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::{
    WorkspaceSession,
    error::{conflict, storage, validation},
    private_io::{remove_durable, write_atomic},
    workspace_io::WorkspaceIo,
};

const RESTORE_RECORD: &str = "archive-restore.json";

fn archive_capability<'a>(
    capabilities: &[&'a CapabilityToken],
    source: usize,
) -> Result<&'a CapabilityToken, LomoError> {
    capabilities.get(source).copied().ok_or_else(|| {
        validation(
            "archive_source_missing",
            "archive ledger names an unknown source",
        )
    })
}

impl WorkspaceSession {
    /// Exports one portable volume at a time and publishes the archive manifest last.
    ///
    /// # Errors
    /// Conflicting media roots, source drift, scratch or destination failures.
    pub fn export_archive_to_folder(
        &self,
        media: &[CapabilityToken],
        sealed_years: &[u16],
        compress_text: bool,
        fetch: impl FnMut(&str, &Path, u64) -> Result<(), LomoError>,
        publish: impl FnMut(&str, &Path) -> Result<(), LomoError>,
    ) -> Result<u64, LomoError> {
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        let scratch = tempfile::tempdir_in(&self.config.exchange_dir).map_err(handoff_io)?;
        let mut handoff = VolumeHandoff::new(scratch.path(), publish)?;
        if compress_text {
            handoff = handoff.with_text_compression();
        }
        handoff.reuse_sealed_years(sealed_years, fetch)?;
        let sealed: BTreeSet<String> = sealed_years
            .iter()
            .map(|year| format!("{year:04}"))
            .collect();
        let active =
            |path: &str| lomo_archive::archive_year(path).is_none_or(|year| !sealed.contains(year));
        let sources: Vec<_> = std::iter::once(&self.config.capability)
            .chain(media)
            .collect();
        let mut partitions = BTreeMap::<String, BTreeSet<usize>>::new();
        let mut before = Vec::new();
        for (source, capability) in sources.iter().enumerate() {
            before.push(self.scan_archive_root(
                capability,
                source != 0,
                active,
                |path, size| {
                    let year = lomo_archive::archive_year(path.as_str()).unwrap_or("undated");
                    partitions
                        .entry(year.to_owned())
                        .or_default()
                        .insert(source);
                    let file = OpenOptions::new()
                        .create(true)
                        .append(true)
                        .open(ledger_path(scratch.path(), year, source))
                        .map_err(handoff_io)?;
                    let mut output = BufWriter::new(file);
                    serde_json::to_writer(&mut output, &(path.as_str(), size))
                        .map_err(ledger_error)?;
                    output
                        .write_all(b"\n")
                        .and_then(|()| output.flush())
                        .map_err(handoff_io)
                },
            )?);
        }
        for (year, ledgers) in partitions {
            let inputs = ledgers
                .into_iter()
                .map(|source| Ledger::open(scratch.path(), &year, source))
                .collect::<Result<Vec<_>, _>>()?;
            handoff.append(|writer| self.write_handoff_volume(writer, &sources, inputs))?;
        }
        let (control, length) = self.with_control(ControlStore::backup_snapshot)?;
        handoff.append(|writer| writer.append_control(length, control))?;
        for (source, (capability, before)) in sources.into_iter().zip(before).enumerate() {
            if self.scan_archive_root(capability, source != 0, active, |_, _| Ok(()))? != before {
                return Err(conflict(
                    "archive_source_changed",
                    "workspace changed during archive export",
                ));
            }
        }
        handoff.finish()
    }

    fn scan_archive_root(
        &self,
        capability: &CapabilityToken,
        attachments_only: bool,
        active: impl Fn(&str) -> bool,
        mut visit: impl FnMut(&RelativeWorkspacePath, u64) -> Result<(), LomoError>,
    ) -> Result<String, LomoError> {
        let mut config = self.config.clone();
        config.capability = capability.clone();
        let digest = WorkspaceIo::physical(&config, &self.executor).visit_workspace_files(
            lomo_core::ListingView::Workspace,
            ProjectionDigest::default(),
            |path| lomo_archive::includes_directory(path) && active(path),
            |mut digest, entries| {
                for metadata in entries {
                    let WorkspaceTarget::Relative(path) = metadata.target() else {
                        return Err(validation(
                            "archive_listing_invalid",
                            "expected a relative file",
                        ));
                    };
                    let name = path.as_str();
                    if lomo_archive::includes(name)
                        && active(name)
                        && (!attachments_only
                            || lomo_workspace::attachment_media_class(name)
                                != lomo_workspace::MediaClass::File)
                    {
                        digest.update(name, metadata.evidence().fingerprint());
                        visit(path, metadata.evidence().length())?;
                    }
                }
                Ok(digest)
            },
        )?;
        Ok(digest.finish())
    }

    fn write_handoff_volume(
        &self,
        mut writer: VolumeWriter,
        capabilities: &[&CapabilityToken],
        mut inputs: Vec<Ledger>,
    ) -> Result<VolumeWriter, LomoError> {
        while let Some((primary, (path, bytes))) = inputs
            .iter()
            .filter_map(|ledger| ledger.next.as_ref().map(|entry| (ledger.source, entry)))
            .min_by(|(_, (a, _)), (_, (b, _))| a.split('/').cmp(b.split('/')))
        {
            let bytes = *bytes;
            let path = RelativeWorkspacePath::parse(path)?;
            let duplicates = inputs
                .iter()
                .filter_map(|candidate| {
                    (candidate.source != primary
                        && candidate
                            .next
                            .as_ref()
                            .is_some_and(|(name, _)| name == path.as_str()))
                    .then_some(candidate.source)
                })
                .map(|source| archive_capability(capabilities, source))
                .collect::<Result<Vec<_>, LomoError>>()?;
            writer = self.with_archive_source(
                archive_capability(capabilities, primary)?,
                &path,
                |file, length| {
                    if bytes != length {
                        return Err(conflict(
                            "archive_source_changed",
                            "listed file size changed during archive export",
                        ));
                    }
                    self.verify_archive_duplicates(&path, file, bytes, &duplicates)?;
                    writer.append(path.as_str(), bytes, File::open(file).map_err(handoff_io)?)
                },
            )?;
            for ledger in &mut inputs {
                if ledger
                    .next
                    .as_ref()
                    .is_some_and(|(name, _)| name == path.as_str())
                {
                    ledger.advance()?;
                }
            }
        }
        Ok(writer)
    }

    fn verify_archive_duplicates(
        &self,
        path: &RelativeWorkspacePath,
        file: &Path,
        bytes: u64,
        duplicates: &[&CapabilityToken],
    ) -> Result<(), LomoError> {
        if duplicates.is_empty() {
            return Ok(());
        }
        let digest = source_digest(file)?;
        for capability in duplicates {
            self.with_archive_source(capability, path, |other, size| {
                if size != bytes || source_digest(other)? != digest {
                    return Err(conflict(
                        "archive_media_collision",
                        "backup roots have different bytes at the same path",
                    ));
                }
                Ok(())
            })?;
        }
        Ok(())
    }

    /// Restores verified files and merges portable history through the mounted capability.
    ///
    /// # Errors
    /// Invalid backup, conflicting destination contents or failed publication.
    pub fn restore_archive_through_capability<R: Read>(
        &self,
        fetch: impl FnMut(&str, &Path, u64) -> Result<(), LomoError>,
        open: impl FnMut(&str) -> Result<R, LomoError>,
    ) -> Result<RebuildResult, LomoError> {
        self.settle_legacy_migration()?;
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        lomo_archive::restore_received_files(
            &self.config.exchange_dir,
            fetch,
            open,
            |file| self.publish_archive_file(file),
            |control| self.with_control(|store| store.preflight_library_merge(control)),
            |control| self.with_control_mut(|store| store.merge_library_snapshot(control)),
        )?;
        self.rebuild_locked(true)
    }

    fn publish_archive_file(&self, file: VerifiedArchiveFile<'_>) -> Result<(), LomoError> {
        let path = RelativeWorkspacePath::parse(file.workspace_path.as_str())?;
        if let Some(length) = self.library_file_length(&path)? {
            if length == file.length() && file.matches(self.open_library_file(&path)?)? {
                return Ok(());
            }
            return Err(conflict(
                "archive_restore_file_conflict",
                format!("existing file differs: {}", path.as_str()),
            ));
        }
        let artifact_path = file
            .staged_path
            .to_str()
            .ok_or_else(|| validation("archive_stage_path", "staged archive path is not UTF-8"))?;
        let artifact = StagedArtifactSource::new(artifact_path, file.length(), file.sha256)?;
        self.io()
            .write_artifact(&path, &artifact, ExpectedFingerprint::absent())?;
        Ok(())
    }

    /// Validates the selected backup in private staging before replacing a Direct workspace.
    ///
    /// # Errors
    /// Invalid backup, changed workspace root, incomplete prior restore, or publication failure.
    pub fn import_archive_from_folder(
        &self,
        workspace: &Path,
        fetch: impl FnMut(&str, &Path, u64) -> Result<(), LomoError>,
    ) -> Result<RebuildResult, LomoError> {
        self.settle_legacy_migration()?;
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        let parent = workspace.parent().ok_or_else(|| {
            validation(
                "archive_workspace_parent",
                "workspace needs a parent for atomic restore",
            )
        })?;
        let record_path = self.config.state_dir.join(RESTORE_RECORD);
        if record_path.try_exists().map_err(handoff_io)? {
            return Err(conflict(
                "archive_restore_pending",
                "reopen the workspace to finish its previous restore",
            ));
        }
        let stage = tempfile::tempdir_in(parent).map_err(handoff_io)?;
        check_exchange_support(stage.path())?;
        lomo_archive::restore_received_volumes_with_control(
            &self.config.exchange_dir,
            &stage.path().join("backup"),
            fetch,
            ControlStore::validate_backup_snapshot,
        )?;
        let restore = ArchiveRestore {
            workspace: workspace.to_owned(),
            staging: stage.path().to_owned(),
            incoming: workspace_identity(&stage.path().join("backup/workspace"))?,
        };
        let journal = serde_json::to_vec(&restore).map_err(ledger_error)?;
        let staging = stage.keep();
        if let Err(error) = write_atomic(&record_path, &journal) {
            // A rename followed by a failed directory sync may have installed the record.
            // Retain its verified source until we know no recovery can reference it.
            if !record_path.try_exists().map_err(handoff_io)? {
                fs::remove_dir_all(staging).map_err(handoff_io)?;
            }
            return Err(error);
        }
        self.projection_verified
            .store(false, std::sync::atomic::Ordering::Release);
        self.with_control_mut(|control| restore.apply(control))?;
        self.executor
            .refresh_workspace_root(&self.config.capability, workspace)?;
        let rebuilt = self.rebuild_locked(true)?;
        self.projection_verified
            .store(true, std::sync::atomic::Ordering::Release);
        restore.finish(&record_path)?;
        Ok(rebuilt)
    }
}

#[derive(Deserialize, Serialize)]
pub struct ArchiveRestore {
    workspace: PathBuf,
    staging: PathBuf,
    incoming: ArchiveWorkspaceIdentity,
}

impl ArchiveRestore {
    pub(crate) fn resume(
        state_dir: &Path,
        control: &mut ControlStore,
    ) -> Result<Option<Self>, LomoError> {
        let Some(bytes) = crate::private_io::read_optional(&state_dir.join(RESTORE_RECORD))? else {
            return Ok(None);
        };
        let restore: Self = serde_json::from_slice(&bytes).map_err(ledger_error)?;
        restore.apply(control)?;
        Ok(Some(restore))
    }

    fn apply(&self, control: &mut ControlStore) -> Result<(), LomoError> {
        let stage = self.staging.join("backup/workspace");
        let control_path = self.staging.join("backup/private/control.db");
        ControlStore::validate_backup_snapshot(&control_path)?;
        self.publish_workspace(&stage)?;
        control.replace_with_backup_snapshot(&control_path)
    }

    #[cfg(any(target_os = "android", target_os = "linux"))]
    fn publish_workspace(&self, stage: &Path) -> Result<(), LomoError> {
        if workspace_identity(&self.workspace)? != self.incoming {
            if workspace_identity(stage)? != self.incoming {
                return Err(conflict(
                    "archive_restore_state_invalid",
                    "staged workspace identity changed",
                ));
            }
            exchange_workspaces(stage, &self.workspace)?;
        }
        crate::sysfs::sync_parent_dir(stage)?;
        crate::sysfs::sync_parent_dir(&self.workspace)
    }

    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    fn publish_workspace(&self, stage: &Path) -> Result<(), LomoError> {
        let previous = self.staging.join("previous");
        match (self.workspace.is_dir(), stage.is_dir(), previous.is_dir()) {
            (true, true, false) => lomo_store::archive_activate(stage, &self.workspace, &previous),
            (false, true, true) => fs::rename(stage, &self.workspace).map_err(handoff_io),
            (true, false, true) => Ok(()),
            _ => Err(conflict(
                "archive_restore_state_invalid",
                "workspace or saved restore generation is missing",
            )),
        }
    }

    pub(crate) fn workspace(&self) -> &Path {
        &self.workspace
    }

    pub(crate) fn complete(self, state_dir: &Path) -> Result<(), LomoError> {
        self.finish(&state_dir.join(RESTORE_RECORD))
    }

    fn finish(&self, record: &Path) -> Result<(), LomoError> {
        remove_durable(record)?;
        fs::remove_dir_all(&self.staging).map_err(handoff_io)
    }
}

#[derive(Deserialize, Eq, PartialEq, Serialize)]
struct ArchiveWorkspaceIdentity {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    device: u64,
    #[cfg(any(target_os = "android", target_os = "linux"))]
    inode: u64,
}

fn workspace_identity(path: &Path) -> Result<ArchiveWorkspaceIdentity, LomoError> {
    let metadata = fs::symlink_metadata(path).map_err(handoff_io)?;
    if !metadata.is_dir() {
        return Err(validation(
            "archive_restore_root_invalid",
            "restore requires an ordinary workspace directory",
        ));
    }
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        use std::os::unix::fs::MetadataExt;
        Ok(ArchiveWorkspaceIdentity {
            device: metadata.dev(),
            inode: metadata.ino(),
        })
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    Ok(ArchiveWorkspaceIdentity {})
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn exchange_workspaces(first: &Path, second: &Path) -> Result<(), LomoError> {
    use rustix::fs::{CWD, RenameFlags, renameat_with};
    renameat_with(CWD, first, CWD, second, RenameFlags::EXCHANGE)
        .map_err(|error| storage("archive_restore_exchange_failed", error.to_string()))
}

fn check_exchange_support(root: &Path) -> Result<(), LomoError> {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        let first = tempfile::tempdir_in(root).map_err(handoff_io)?;
        let second = tempfile::tempdir_in(root).map_err(handoff_io)?;
        exchange_workspaces(first.path(), second.path())?;
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    let _ = root;
    Ok(())
}

struct Ledger {
    source: usize,
    input: BufReader<File>,
    next: Option<(String, u64)>,
}

impl Ledger {
    fn open(root: &Path, year: &str, source: usize) -> Result<Self, LomoError> {
        let mut ledger = Self {
            source,
            input: BufReader::new(File::open(ledger_path(root, year, source)).map_err(handoff_io)?),
            next: None,
        };
        ledger.advance()?;
        Ok(ledger)
    }

    fn advance(&mut self) -> Result<(), LomoError> {
        let mut line = String::new();
        self.next = if self.input.read_line(&mut line).map_err(handoff_io)? == 0 {
            None
        } else {
            Some(serde_json::from_str(&line).map_err(ledger_error)?)
        };
        Ok(())
    }
}

fn ledger_path(root: &Path, year: &str, source: usize) -> PathBuf {
    root.join(format!("{year}-{source}.ndjson"))
}

fn source_digest(path: &Path) -> Result<[u8; 32], LomoError> {
    let mut digest = Sha256::new();
    let mut source = BufReader::new(File::open(path).map_err(handoff_io)?);
    loop {
        let chunk = source.fill_buf().map_err(handoff_io)?;
        if chunk.is_empty() {
            break;
        }
        digest.update(chunk);
        let bytes = chunk.len();
        source.consume(bytes);
    }
    Ok(digest.finalize().into())
}

fn handoff_io(error: impl std::fmt::Display) -> LomoError {
    storage("archive_handoff_io", error.to_string())
}

fn ledger_error(error: impl std::fmt::Display) -> LomoError {
    storage("archive_handoff_ledger", error.to_string())
}
