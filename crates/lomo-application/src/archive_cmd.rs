//! Workspace archive export and restore through bound platform capabilities.

use std::{
    ffi::OsString,
    fs::File,
    path::{Path, PathBuf},
};

use lomo_core::{
    ActionId, LomoError, PlatformAction, PlatformActionOutput, RelativeWorkspacePath,
    WorkspaceTarget,
};
use lomo_store::{
    ControlStore, ProjectionDigest, RebuildResult, archive_activate, archive_inspect,
};

use crate::{csprng::generate_hex_token, error::validation, session::WorkspaceSession};

/// Read capability for volume export on the selected platform.
#[derive(Clone, Copy)]
pub enum ArchiveVolumeSource<'a> {
    /// Read through the bound platform's verified exchange action.
    PlatformExchange,
    /// Open a regular file through the same workspace binding as the listing.
    BoundFile(&'a dyn Fn(&RelativeWorkspacePath) -> Result<File, LomoError>),
}

/// Restores a verified volume backup into a new directory with workspace and private state.
///
/// # Errors
/// Invalid or missing control data, archive integrity, or publication failures.
pub fn restore_archive_volumes_with_control(
    archive: &Path,
    destination: &Path,
) -> Result<u64, LomoError> {
    lomo_archive::restore_volumes_with_control(
        archive,
        destination,
        ControlStore::validate_backup_snapshot,
    )
}

impl WorkspaceSession {
    /// Exports portable Markdown, media and control state into a new set of PAX volumes.
    ///
    /// # Errors
    /// Workspace listing, read, validation, or archive publication failures.
    pub fn export_archive_volumes(
        &self,
        destination: &Path,
        sealed: Option<(&Path, &[u16])>,
        source: ArchiveVolumeSource<'_>,
        compress_text: bool,
    ) -> Result<u64, LomoError> {
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        let (control, control_bytes) = self.with_control(ControlStore::backup_snapshot)?;
        let mut archive = lomo_archive::VolumeWriter::begin(destination)?;
        if compress_text {
            archive = archive.with_text_compression();
        }
        let mut sealed_years = std::collections::BTreeSet::new();
        if let Some((previous, years)) = sealed {
            archive = archive.reuse_sealed_years(previous, years)?;
            sealed_years.extend(years.iter().map(|year| format!("{year:04}")));
        }
        let (archive, before) = self.visit_volume_sources(
            archive,
            &sealed_years,
            |writer, path, length| match source {
                ArchiveVolumeSource::BoundFile(open) => {
                    writer.append(path.as_str(), length, open(path)?)
                }
                ArchiveVolumeSource::PlatformExchange => {
                    self.with_archive_source(&self.config.capability, path, |source, length| {
                        let reader = File::open(source).map_err(|error| {
                            crate::error::storage("archive_exchange_read_failed", error.to_string())
                        })?;
                        writer.append(path.as_str(), length, reader)
                    })
                }
            },
        )?;
        let ((), after) =
            self.visit_volume_sources((), &sealed_years, |(), _path, _length| Ok(()))?;
        if before != after {
            return Err(crate::error::conflict(
                "archive_source_changed",
                "workspace changed during export",
            ));
        }
        archive.append_control(control_bytes, control)?.finish()
    }

    fn visit_volume_sources<T>(
        &self,
        state: T,
        sealed_years: &std::collections::BTreeSet<String>,
        mut visit: impl FnMut(T, &RelativeWorkspacePath, u64) -> Result<T, LomoError>,
    ) -> Result<(T, String), LomoError> {
        let mut digest = ProjectionDigest::default();
        let active = |path: &str| {
            lomo_archive::archive_year(path).is_none_or(|year| !sealed_years.contains(year))
        };
        let state = self.io().visit_workspace_files(
            lomo_core::ListingView::Workspace,
            state,
            |path| lomo_archive::includes_directory(path) && active(path),
            |mut state, page| {
                for entry in page {
                    let WorkspaceTarget::Relative(path) = entry.target() else {
                        return Err(validation(
                            "archive_listing_invalid",
                            "expected a relative file path",
                        ));
                    };
                    if lomo_archive::includes(path.as_str()) && active(path.as_str()) {
                        digest.update(path.as_str(), entry.evidence().fingerprint());
                        state = visit(state, path, entry.evidence().length())?;
                    }
                }
                Ok(state)
            },
        )?;
        Ok((state, digest.finish()))
    }

    pub(crate) fn with_archive_source<T>(
        &self,
        capability: &lomo_core::CapabilityToken,
        path: &RelativeWorkspacePath,
        process: impl FnOnce(&Path, u64) -> Result<T, LomoError>,
    ) -> Result<T, LomoError> {
        let token = format!("ex_{}", generate_hex_token(16)?);
        let action = PlatformAction::read_to_exchange(
            ActionId::parse(&format!("archive-{}", generate_hex_token(16)?))?,
            capability.clone(),
            path.clone(),
            &token,
            lomo_core::ExpectedFingerprint::absent(),
        )?;
        let output = self.io().execute(action)?;
        let PlatformActionOutput::ReadToExchange { artifact, .. } = output else {
            return Err(validation(
                "archive_read_output_invalid",
                "export requires a verified streaming read",
            ));
        };
        let source = self.config.exchange_dir.join(artifact.token().as_str());
        let result = process(&source, artifact.length());
        let cleanup = std::fs::remove_file(&source).map_err(|error| {
            crate::error::storage("archive_exchange_cleanup_failed", error.to_string())
        });
        let value = result?;
        cleanup?;
        Ok(value)
    }

    /// Imports an archive over the live workspace, then rebuilds the private projection.
    ///
    /// Failed inspect/import leaves the previous generation in place. Activate follows the
    /// store-owned rename/restore rules; the session projection is rebuilt only after a successful
    /// generation switch.
    ///
    /// # Errors
    /// Zip-slip, checksum, I/O, activate, and rebuild failures.
    pub fn import_archive(
        &self,
        workspace_root: &Path,
        archive_path: &Path,
        staging_root: &Path,
    ) -> Result<RebuildResult, LomoError> {
        self.settle_legacy_migration()?;
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        let previous = previous_generation_root(staging_root)?;
        archive_inspect(archive_path, staging_root)?;
        // A valid ZIP can still contain an unreadable legacy journal. Normalize
        // the isolated generation before either rename can affect the active one.
        if let Err(error) = lomo_workspace::migrate_history_state_v1_to_v2(staging_root) {
            std::fs::remove_dir_all(staging_root).map_err(|cleanup| {
                crate::error::storage(
                    "archive_staging_cleanup_failed",
                    format!("migration failed ({error}); cannot remove staging: {cleanup}"),
                )
            })?;
            return Err(error);
        }
        archive_activate(staging_root, workspace_root, &previous)?;
        self.projection_verified
            .store(false, std::sync::atomic::Ordering::Release);
        self.executor
            .refresh_workspace_root(&self.config.capability, workspace_root)?;
        let result = self.rebuild_locked(true)?;
        self.projection_verified
            .store(true, std::sync::atomic::Ordering::Release);
        Ok(result)
    }
}

fn previous_generation_root(staging_root: &Path) -> Result<PathBuf, LomoError> {
    let parent = staging_root.parent().ok_or_else(|| {
        validation(
            "archive_backup_path_invalid",
            "archive staging root must have a parent directory",
        )
    })?;
    let name = staging_root.file_name().ok_or_else(|| {
        validation(
            "archive_backup_path_invalid",
            "archive staging root must have a file name",
        )
    })?;
    let mut backup_name = OsString::from(name);
    backup_name.push(".previous");
    Ok(parent.join(backup_name))
}
