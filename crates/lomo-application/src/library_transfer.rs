//! Workspace file capabilities and durable checkpoints for whole-library transfer.

use std::{
    fs::{self, File, OpenOptions},
    io::{Read, Seek},
    path::PathBuf,
    sync::Arc,
};

use lomo_core::{
    DocumentKind, ExpectedFingerprint, LomoError, RelativeWorkspacePath, Sha256Digest,
    StagedArtifactSource, WorkspaceTarget,
};
use lomo_store::ControlStore;
use sha2::{Digest, Sha256};

use crate::{
    WorkspaceSession,
    error::{conflict, storage, validation},
    private_io::write_atomic,
};

/// Private committed snapshot of `control.db` for a library transfer.
pub struct LibraryControlSnapshot {
    file: tempfile::NamedTempFile,
}

impl LibraryControlSnapshot {
    /// Reopens the snapshot file handle for streaming.
    ///
    /// # Errors
    /// Filesystem reopen failure.
    pub fn reopen(&self) -> Result<File, LomoError> {
        self.file.reopen().map_err(file_error)
    }
}

/// Disposable spool directory owned by `lomo-application` for transfer manifests.
pub struct LibraryManifestSpool {
    dir: tempfile::TempDir,
}

impl LibraryManifestSpool {
    /// Returns the filesystem path of the disposable spool directory.
    #[must_use]
    pub fn path(&self) -> &std::path::Path {
        self.dir.path()
    }
}

/// One file's resumable, private receiving stage.
pub struct LibraryFileStage {
    session: Arc<WorkspaceSession>,
    target: LibraryTarget,
    file: File,
    data: PathBuf,
    position: PathBuf,
    length: u64,
}

enum LibraryTarget {
    Workspace(RelativeWorkspacePath),
    Control,
}

impl WorkspaceSession {
    /// Creates a disposable private spool directory for library transfer ledgers.
    ///
    /// # Errors
    /// Filesystem creation failure.
    pub fn create_library_manifest_spool(&self) -> Result<LibraryManifestSpool, LomoError> {
        let dir = tempfile::tempdir_in(self.private_state_dir()).map_err(file_error)?;
        Ok(LibraryManifestSpool { dir })
    }

    /// Takes a committed private snapshot and its projection fence.
    ///
    /// # Errors
    /// Pending workspace edits, layout migration or control snapshot failure.
    pub fn snapshot_library_control(
        &self,
    ) -> Result<(LibraryControlSnapshot, u64, u64), LomoError> {
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        let revision = self.projection_clock()?.core_revision;
        let (file, bytes) = self.with_control(ControlStore::backup_snapshot)?;
        Ok((LibraryControlSnapshot { file }, bytes, revision))
    }

    /// Visits the workspace's portable files in directory order.
    ///
    /// # Errors
    /// Unverified workspace, malformed listings or callback failures.
    pub fn visit_library_files(
        &self,
        mut visit: impl FnMut(&RelativeWorkspacePath, u64) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        self.require_verified_projection()?;
        self.visit_library_tree(LibraryTree::Full, &mut visit)
            .map(|_| ())
    }

    /// Visits files beneath one transfer prefix. An empty prefix selects only root files.
    ///
    /// # Errors
    /// Invalid prefixes, incomplete listings or visitor failures.
    pub fn visit_library_partition(
        &self,
        prefix: &str,
        mut visit: impl FnMut(&RelativeWorkspacePath, u64) -> Result<(), LomoError>,
    ) -> Result<bool, LomoError> {
        if prefix.is_empty() {
            return self.visit_library_tree(LibraryTree::RootFiles, &mut visit);
        }
        if !lomo_archive::includes_directory(prefix) {
            return Err(validation(
                "library_partition_invalid",
                "partition is outside the portable workspace",
            ));
        }
        let root = RelativeWorkspacePath::parse(prefix)?;
        self.visit_library_tree(LibraryTree::Subtree(&root), &mut visit)
    }

    fn visit_library_tree(
        &self,
        tree: LibraryTree<'_>,
        visit: &mut impl FnMut(&RelativeWorkspacePath, u64) -> Result<(), LomoError>,
    ) -> Result<bool, LomoError> {
        self.require_verified_projection()?;
        let collect = |(), page: &[lomo_core::DocumentMetadata]| {
            for item in page {
                let WorkspaceTarget::Relative(path) = item.target() else {
                    return Err(validation(
                        "library_listing_invalid",
                        "expected a relative workspace file",
                    ));
                };
                if lomo_archive::includes(path.as_str()) {
                    visit(path, item.evidence().length())?;
                }
            }
            Ok(())
        };
        let io = self.io();
        match tree {
            LibraryTree::Full => {
                io.visit_workspace_files(
                    lomo_core::ListingView::Workspace,
                    (),
                    lomo_archive::includes_directory,
                    collect,
                )?;
            }
            LibraryTree::RootFiles => {
                io.visit_workspace_files(
                    lomo_core::ListingView::Workspace,
                    (),
                    |_| false,
                    collect,
                )?;
            }
            LibraryTree::Subtree(root) => match io.inspect(root)? {
                Some(entry) if entry.kind() == DocumentKind::Directory => {
                    io.visit_workspace_subtree(
                        root,
                        (),
                        lomo_archive::includes_directory,
                        collect,
                    )?;
                }
                None => return Ok(false),
                Some(_) => {
                    return Err(conflict(
                        "library_target_conflict",
                        "partition destination names a regular file",
                    ));
                }
            },
        }
        Ok(true)
    }

    /// Opens a verified snapshot through the bound platform.
    ///
    /// # Errors
    /// Denied paths and platform read failures.
    pub fn open_library_file(&self, path: &RelativeWorkspacePath) -> Result<File, LomoError> {
        require_portable(path)?;
        self.with_archive_source(&self.config.capability, path, |source, _length| {
            File::open(source).map_err(file_error)
        })
    }

    /// Checks whether this path names an existing regular file in the workspace.
    ///
    /// # Errors
    /// Nonportable paths, conflicting directories and platform observation failures.
    pub fn library_file_length(
        &self,
        path: &RelativeWorkspacePath,
    ) -> Result<Option<u64>, LomoError> {
        require_portable(path)?;
        match self.io().inspect(path)? {
            Some(metadata) if metadata.kind() == DocumentKind::File => {
                Ok(Some(metadata.evidence().length()))
            }
            None => Ok(None),
            Some(_) => Err(conflict(
                "library_target_conflict",
                "the destination names a directory",
            )),
        }
    }

    /// Opens a private stage at the last committed byte of the same transfer.
    ///
    /// # Errors
    /// Invalid keys, missing or malformed checkpoints and storage failures.
    pub fn stage_library_file(
        self: &Arc<Self>,
        target: RelativeWorkspacePath,
        token: &str,
        length: u64,
    ) -> Result<LibraryFileStage, LomoError> {
        require_portable(&target)?;
        self.stage_library_target(LibraryTarget::Workspace(target), token, length)
    }

    /// Stages a private control snapshot in the same resumable transfer store.
    ///
    /// # Errors
    /// Invalid resume evidence or storage errors.
    pub fn stage_library_control(
        self: &Arc<Self>,
        token: &str,
        length: u64,
    ) -> Result<LibraryFileStage, LomoError> {
        self.stage_library_target(LibraryTarget::Control, token, length)
    }

    fn stage_library_target(
        self: &Arc<Self>,
        target: LibraryTarget,
        token: &str,
        length: u64,
    ) -> Result<LibraryFileStage, LomoError> {
        self.require_verified_projection()?;
        if token.len() != 64 || !token.bytes().all(|byte| byte.is_ascii_hexdigit()) {
            return Err(validation(
                "library_stage_key_invalid",
                "invalid transfer checkpoint key",
            ));
        }
        let root = self.config.exchange_dir.join("library-transfer");
        fs::create_dir_all(&root).map_err(file_error)?;
        let data = root.join(format!("{token}.part"));
        let position = root.join(format!("{token}.offset"));
        let checkpoint = match fs::read_to_string(&position) {
            Ok(value) => value
                .parse::<u64>()
                .map_err(|error| validation("library_checkpoint_invalid", error.to_string()))?,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => 0,
            Err(error) => return Err(file_error(error)),
        };
        let file = OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(&data)
            .map_err(file_error)?;
        if checkpoint > length || checkpoint > file.metadata().map_err(file_error)?.len() {
            return Err(validation(
                "library_checkpoint_invalid",
                "checkpoint exceeds the available bytes",
            ));
        }
        file.set_len(checkpoint).map_err(file_error)?;
        Ok(LibraryFileStage {
            session: Arc::clone(self),
            target,
            file,
            data,
            position,
            length,
        })
    }
}

#[derive(Clone, Copy)]
enum LibraryTree<'a> {
    Full,
    RootFiles,
    Subtree(&'a RelativeWorkspacePath),
}

impl LibraryFileStage {
    pub const fn file_mut(&mut self) -> &mut File {
        &mut self.file
    }

    /// Commits the current prefix after flushing its bytes.
    ///
    /// # Errors
    /// Invalid offset or storage failure.
    pub fn checkpoint(&mut self) -> Result<(), LomoError> {
        let length = self.file.metadata().map_err(file_error)?.len();
        if length > self.length {
            return Err(validation(
                "library_checkpoint_invalid",
                "received more bytes than advertised",
            ));
        }
        self.file.sync_all().map_err(file_error)?;
        write_atomic(&self.position, length.to_string().as_bytes())
    }

    /// Publishes a fully verified stage under the session's capability.
    ///
    /// # Errors
    /// Unverified length, workspace conflict or storage failure.
    pub fn publish(mut self) -> Result<(), LomoError> {
        if self.file.metadata().map_err(file_error)?.len() != self.length {
            return Err(validation(
                "library_file_incomplete",
                "transfer has not reached its advertised size",
            ));
        }
        if matches!(&self.target, LibraryTarget::Control) {
            {
                let held = self.session.write_behind.exclusive()?;
                self.session.recover_pending(&held)?;
                self.session
                    .with_control_mut(|control| control.merge_library_snapshot(&self.data))?;
            }
            return self.discard();
        }
        self.file.rewind().map_err(file_error)?;
        let mut digest = Sha256::new();
        let mut buffer = vec![0; 64 * 1024];
        loop {
            let n = self.file.read(&mut buffer).map_err(file_error)?;
            if n == 0 {
                break;
            }
            let chunk = buffer
                .get(..n)
                .ok_or_else(|| storage("library_stage_read", "invalid staged file read length"))?;
            digest.update(chunk);
        }
        let digest = Sha256Digest::parse(&lomo_core::hex_encode(&digest.finalize()))?;
        let path = self
            .data
            .to_str()
            .ok_or_else(|| validation("library_stage_path", "stage path is not UTF-8"))?;
        let source = StagedArtifactSource::new(path, self.length, digest)?;
        {
            let held = self.session.write_behind.exclusive()?;
            self.session.require_verified_projection()?;
            self.session.recover_pending(&held)?;
            let io = self.session.io();
            let LibraryTarget::Workspace(target) = &self.target else {
                return Err(validation(
                    "library_stage_destination",
                    "expected a workspace file stage",
                ));
            };
            if io.inspect(target)?.is_some() {
                return Err(conflict(
                    "library_target_conflict",
                    "a file appeared at the destination during transfer",
                ));
            }
            io.write_artifact(target, &source, ExpectedFingerprint::absent())?;
        }
        self.discard()
    }

    /// Removes the staging payload and its checkpoint.
    ///
    /// # Errors
    /// Filesystem removal failure.
    pub fn discard(self) -> Result<(), LomoError> {
        drop(self.file);
        for path in [self.position, self.data] {
            match fs::remove_file(path) {
                Ok(()) => (),
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => (),
                Err(error) => return Err(file_error(error)),
            }
        }
        Ok(())
    }
}

fn require_portable(path: &RelativeWorkspacePath) -> Result<(), LomoError> {
    if !lomo_archive::includes(path.as_str()) {
        return Err(validation(
            "library_path_invalid",
            "path is outside the portable workspace",
        ));
    }
    Ok(())
}

fn file_error(error: impl std::fmt::Display) -> LomoError {
    storage("library_transfer_io", error.to_string())
}
