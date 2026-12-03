//! Asynchronous background migration & cleanup worker for legacy `.lomo/` control trees.

use std::{
    fs::File,
    io::Read,
    ops::ControlFlow,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread::{self, JoinHandle},
};

use lomo_core::{
    DocumentKind, LomoError, PlatformActionExecutor, RelativeWorkspacePath, WorkspaceTarget,
};
use lomo_store::{ControlStore, LegacyRecordSource};

use crate::{
    WorkspaceSessionConfig,
    error::{corruption, resource_limit, storage},
    workspace_io::WorkspaceIo,
};

const LEGACY_MIGRATION_BATCH_SIZE: usize = 64;

pub struct WorkspaceLegacyRecords<'a, 'io>(pub &'a WorkspaceIo<'io>);

fn workspace_record_path(path: &Path) -> Result<RelativeWorkspacePath, LomoError> {
    let parts = path.iter().map(|part| {
        part.to_str()
            .ok_or_else(|| corruption("legacy_record_non_utf8", "invalid record path"))
    });
    RelativeWorkspacePath::parse(&parts.collect::<Result<Vec<_>, _>>()?.join("/"))
}

impl LegacyRecordSource for WorkspaceLegacyRecords<'_, '_> {
    fn exists(&self, path: &Path) -> Result<bool, LomoError> {
        Ok(self.0.inspect(&workspace_record_path(path)?)?.is_some())
    }

    fn read(&self, path: &Path) -> Result<Vec<u8>, LomoError> {
        let path = workspace_record_path(path)?;
        let metadata = self.0.inspect(&path)?.ok_or_else(|| {
            corruption(
                "legacy_record_missing",
                format!("missing legacy record {}", path.as_str()),
            )
        })?;
        if metadata.kind() != DocumentKind::File {
            return Err(corruption(
                "legacy_record_unexpected_entry",
                "expected a regular record file",
            ));
        }
        let limit = lomo_workspace::LOMO_MAX_RECORD_BYTES as u64;
        if metadata.evidence().length() > limit {
            return Err(resource_limit(
                "legacy_record_too_large",
                "legacy record exceeds the codec limit",
            ));
        }
        let verified = self.0.stat(&path)?.ok_or_else(|| {
            corruption(
                "legacy_record_missing",
                format!("missing legacy record {}", path.as_str()),
            )
        })?;
        if verified.evidence().length() > limit {
            return Err(resource_limit(
                "legacy_record_too_large",
                "legacy record exceeds the codec limit",
            ));
        }
        self.0
            .with_observed_artifact(&path, &verified, |artifact, _| {
                let staged = self.0.config.exchange_dir.join(artifact.token().as_str());
                let mut bytes = Vec::new();
                File::open(staged)
                    .and_then(|file| file.take(limit + 1).read_to_end(&mut bytes))
                    .map_err(|error| storage("legacy_record_read_failed", error.to_string()))?;
                if bytes.len() as u64 > limit {
                    return Err(resource_limit(
                        "legacy_record_too_large",
                        "legacy record exceeds the codec limit",
                    ));
                }
                Ok(bytes)
            })
    }

    fn visit_files(
        &self,
        directory: &Path,
        visit: &mut dyn FnMut(PathBuf) -> Result<bool, LomoError>,
    ) -> Result<(), LomoError> {
        let target = WorkspaceTarget::Relative(workspace_record_path(directory)?);
        let _state = self.0.visit_workspace_directory(
            &target,
            (),
            &mut |_, _| {
                Err(corruption(
                    "legacy_record_unexpected_entry",
                    "unexpected nested legacy record directory",
                ))
            },
            &mut |(), page| {
                for item in page {
                    let WorkspaceTarget::Relative(path) = item.target() else {
                        return Err(corruption(
                            "legacy_record_unexpected_entry",
                            "expected a relative record path",
                        ));
                    };
                    if !visit(PathBuf::from(path.as_str()))? {
                        return Ok(ControlFlow::Break(()));
                    }
                }
                Ok(ControlFlow::Continue(()))
            },
        )?;
        Ok(())
    }
}

pub struct WorkspaceLegacyImport {
    pub config: WorkspaceSessionConfig,
    pub executor: Arc<dyn PlatformActionExecutor>,
}

pub enum LegacyMigrationMode {
    FullAndCleanup(Option<Box<WorkspaceLegacyImport>>),
    CleanupOnly,
}

pub struct LegacyMigrationWorker {
    imports_workspace: bool,
    finished: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
    handle: Mutex<Option<JoinHandle<()>>>,
    outcome: Arc<Mutex<Option<Result<(), LomoError>>>>,
}

impl LegacyMigrationWorker {
    pub fn idle() -> Self {
        Self {
            imports_workspace: false,
            finished: Arc::new(AtomicBool::new(true)),
            stop: Arc::new(AtomicBool::new(false)),
            handle: Mutex::new(None),
            outcome: Arc::new(Mutex::new(Some(Ok(())))),
        }
    }

    pub fn start(
        state_dir: PathBuf,
        lomo_root: PathBuf,
        mode: LegacyMigrationMode,
    ) -> Result<Self, LomoError> {
        let imports_workspace = matches!(&mode, LegacyMigrationMode::FullAndCleanup(Some(_)));
        let finished = Arc::new(AtomicBool::new(false));
        let stop = Arc::new(AtomicBool::new(false));
        let outcome = Arc::new(Mutex::new(None));

        let thread_finished = Arc::clone(&finished);
        let thread_stop = Arc::clone(&stop);
        let thread_outcome = Arc::clone(&outcome);

        let join = thread::Builder::new()
            .name("lomo-legacy-ctrl".to_owned())
            .spawn(move || {
                let result = run_legacy_migration_task(&state_dir, &lomo_root, mode, &thread_stop);
                if let Ok(mut guard) = thread_outcome.lock() {
                    *guard = Some(result);
                }
                thread_finished.store(true, Ordering::Release);
            })
            .map_err(|error| {
                storage(
                    "legacy_migration_spawn_failed",
                    format!("cannot spawn legacy migration worker: {error}"),
                )
            })?;

        Ok(Self {
            imports_workspace,
            finished,
            stop,
            handle: Mutex::new(Some(join)),
            outcome,
        })
    }

    pub fn is_finished(&self) -> bool {
        self.finished.load(Ordering::Acquire)
    }

    pub const fn imports_workspace(&self) -> bool {
        self.imports_workspace
    }

    pub fn settle(&self) -> Result<(), LomoError> {
        let mut handle_guard = self
            .handle
            .lock()
            .map_err(|error| storage("legacy_migration_lock_poisoned", error.to_string()))?;
        if let Some(join) = handle_guard.take() {
            join.join().map_err(|_panic| {
                storage(
                    "legacy_migration_panicked",
                    "legacy control migration worker panicked",
                )
            })?;
        }
        drop(handle_guard);
        let outcome_guard = self
            .outcome
            .lock()
            .map_err(|error| storage("legacy_migration_lock_poisoned", error.to_string()))?;
        outcome_guard
            .as_ref()
            .ok_or_else(|| {
                storage(
                    "legacy_migration_outcome_missing",
                    "legacy control migration worker exited without a result",
                )
            })?
            .clone()
    }
}

impl Drop for LegacyMigrationWorker {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        if let Ok(mut guard) = self.handle.lock()
            && let Some(join) = guard.take()
        {
            drop(guard);
            drop(join.join());
        }
    }
}

fn run_legacy_migration_task(
    state_dir: &Path,
    lomo_root: &Path,
    mode: LegacyMigrationMode,
    stop: &AtomicBool,
) -> Result<(), LomoError> {
    let mut control = ControlStore::open(state_dir)?;
    match mode {
        LegacyMigrationMode::FullAndCleanup(workspace) => {
            let (_summary, completed) = control.import_legacy_lomo_dir_with_stop(
                lomo_root,
                LEGACY_MIGRATION_BATCH_SIZE,
                stop,
                true,
            )?;
            if completed && let Some(workspace) = workspace {
                let io = WorkspaceIo::physical(&workspace.config, &workspace.executor);
                control.import_workspace_legacy_records(&WorkspaceLegacyRecords(&io), stop)?;
            }
            Ok(())
        }
        LegacyMigrationMode::CleanupOnly => control.cleanup_legacy_lomo_dir(lomo_root),
    }
}
