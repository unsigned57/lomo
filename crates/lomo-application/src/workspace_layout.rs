//! Session-owned selection of legacy versus sharded workspace paths.

use std::borrow::Cow;
use std::path::Path;
use std::sync::atomic::{AtomicU8, AtomicU64, Ordering};
use std::time::{Duration, Instant};

use lomo_core::{
    DocumentMetadata, ListingView, LomoError, OperationId, RelativeWorkspacePath, WorkspaceTarget,
};
use lomo_store::{
    ControlStore, WorkspaceLayoutMigrationAction, WorkspaceLayoutMigrationFile, WorkspaceLayoutPlan,
};
use lomo_workspace::{
    MemoIdentityMap, SourceBytes, SourceFingerprint, WorkspaceLayoutMode, WorkspaceRelativePath,
    decode_trash_record, encode_trash_record, parse_workspace_document, project_markdown_facts,
    rewrite_with_attachment_lookup,
};

use crate::calendar::{CivilDate, DateFormat, format_date_key, parse_date_key};
use crate::error::conflict;
use crate::session::WorkspaceSession;
use crate::workspace_io::{FileSnapshot, WorkspaceIo, epoch_millis};

/// Observable stage of an in-flight workspace layout migration.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(u8)]
pub enum WorkspaceLayoutMigrationPhase {
    Idle = 0,
    Scanning = 1,
    Planning = 2,
    CopyingMedia = 3,
    UpdatingNotes = 4,
    CleaningUp = 5,
    RebuildingIndex = 6,
}

impl WorkspaceLayoutMigrationPhase {
    #[must_use]
    pub const fn from_u8(raw: u8) -> Self {
        match raw {
            1 => Self::Scanning,
            2 => Self::Planning,
            3 => Self::CopyingMedia,
            4 => Self::UpdatingNotes,
            5 => Self::CleaningUp,
            6 => Self::RebuildingIndex,
            _ => Self::Idle,
        }
    }
}

/// Snapshot of an in-flight workspace layout migration.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct WorkspaceLayoutMigrationProgress {
    pub phase: WorkspaceLayoutMigrationPhase,
    pub completed: u64,
    pub total: u64,
}

pub struct LayoutMigrationProgressTracker {
    phase: AtomicU8,
    completed: AtomicU64,
    total: AtomicU64,
}

impl LayoutMigrationProgressTracker {
    pub const fn new() -> Self {
        Self {
            phase: AtomicU8::new(WorkspaceLayoutMigrationPhase::Idle as u8),
            completed: AtomicU64::new(0),
            total: AtomicU64::new(0),
        }
    }

    pub fn set(&self, phase: WorkspaceLayoutMigrationPhase, completed: u64, total: u64) {
        self.completed.store(completed, Ordering::Relaxed);
        self.total.store(total, Ordering::Relaxed);
        self.phase.store(phase as u8, Ordering::Release);
    }

    pub fn reset(&self) {
        self.set(WorkspaceLayoutMigrationPhase::Idle, 0, 0);
    }

    pub fn snapshot(&self) -> WorkspaceLayoutMigrationProgress {
        let phase = WorkspaceLayoutMigrationPhase::from_u8(self.phase.load(Ordering::Acquire));
        WorkspaceLayoutMigrationProgress {
            phase,
            completed: self.completed.load(Ordering::Relaxed),
            total: self.total.load(Ordering::Relaxed),
        }
    }
}

struct MigrationProgressGuard<'a>(&'a LayoutMigrationProgressTracker);

impl Drop for MigrationProgressGuard<'_> {
    fn drop(&mut self) {
        self.0.reset();
    }
}

/// The scale signals for an existing workspace.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct WorkspaceLayoutHealth {
    pub mode: WorkspaceLayoutMode,
    pub can_choose: bool,
    pub root_journals: usize,
    pub flat_images: usize,
    pub slow_listing: bool,
}

/// Space evidence available for the destination of a workspace migration.
#[derive(Clone, Copy)]
pub enum WorkspaceLayoutDestination<'a> {
    Direct(&'a Path),
    Provider { available_bytes: Option<u64> },
}

impl WorkspaceLayoutHealth {
    /// Whether the layout would benefit from migrating to bounded directories.
    #[must_use]
    pub const fn should_migrate(self) -> bool {
        matches!(self.mode, WorkspaceLayoutMode::FlatLegacy)
            && (self.root_journals >= 1500 || self.flat_images >= 5000 || self.slow_listing)
    }
}

fn count_legacy_path(root_journals: &mut usize, flat_images: &mut usize, raw: &str) {
    if !raw.contains('/') && daily_file(raw).is_some() {
        *root_journals += 1;
    }
    if let Some(filename) = raw.strip_prefix("images/")
        && !filename.contains('/')
        && is_known_media(raw)
    {
        *flat_images += 1;
    }
}

fn count_legacy_files(
    root_journals: &mut usize,
    flat_images: &mut usize,
    files: &[DocumentMetadata],
) {
    for item in files {
        if let WorkspaceTarget::Relative(path) = item.target() {
            count_legacy_path(root_journals, flat_images, path.as_str());
        }
    }
}

#[derive(Default)]
struct LayoutScan {
    mode: Option<WorkspaceLayoutMode>,
    root_journals: usize,
    flat_images: usize,
}

fn observe_layout_page(
    mut mode: Option<WorkspaceLayoutMode>,
    files: &[DocumentMetadata],
) -> Result<Option<WorkspaceLayoutMode>, LomoError> {
    for item in files {
        let WorkspaceTarget::Relative(path) = item.target() else {
            continue;
        };
        let raw = path.as_str();
        if raw.starts_with('.') {
            continue;
        }
        let sharded = if crate::types::is_attachment_namespace(raw) {
            if !is_known_media(raw) {
                continue;
            }
            is_sharded_media(raw) || previous_media_partition(raw).is_some()
        } else if let Some((_, date)) = daily_file(raw) {
            is_sharded_journal(raw, date) || previous_journal(raw, date)
        } else {
            continue;
        };
        let file_mode = if sharded {
            WorkspaceLayoutMode::Sharded
        } else {
            WorkspaceLayoutMode::FlatLegacy
        };
        if mode.is_some_and(|observed| observed != file_mode) {
            return Err(conflict(
                "workspace_layout_mixed",
                "workspace contains both legacy and sharded user files",
            ));
        }
        mode = Some(file_mode);
    }
    Ok(mode)
}

pub fn daily_file(path: &str) -> Option<(&str, CivilDate)> {
    let filename = path.rsplit('/').next()?;
    let (stem, extension) = filename.rsplit_once('.')?;
    if !extension.eq_ignore_ascii_case("md") {
        return None;
    }
    parse_date_key(stem).map_or(None, |date| Some((filename, date)))
}

pub fn is_sharded_journal(path: &str, date: CivilDate) -> bool {
    path.split_once('/').is_some_and(|(year, filename)| {
        filename
            .strip_prefix("note/")
            .is_some_and(|name| !name.contains('/'))
            && year == format!("{:04}", date.year())
    })
}

fn sharded_journal(path: &str) -> Result<Option<RelativeWorkspacePath>, LomoError> {
    daily_file(path)
        .map(|(name, date)| {
            RelativeWorkspacePath::parse(&format!("{:04}/note/{name}", date.year()))
        })
        .transpose()
}

impl WorkspaceSession {
    /// The committed layout binding, if the workspace has had enough evidence to select one.
    ///
    /// # Errors
    /// Reports private storage or invalid layout tokens.
    pub fn workspace_layout_mode(&self) -> Result<Option<WorkspaceLayoutMode>, LomoError> {
        self.with_control(ControlStore::workspace_layout_mode)
    }

    /// Lock-free progress snapshot for an active layout migration.
    #[must_use]
    pub fn workspace_layout_migration_progress(&self) -> WorkspaceLayoutMigrationProgress {
        self.layout_migration_progress.snapshot()
    }

    /// Resolves attachment routing without counting migration candidates on the startup path.
    /// An unbound workspace still needs physical evidence before a preference can be applied.
    ///
    /// # Errors
    /// Reports private state failures, conflicting layouts or incomplete observations.
    pub fn workspace_mount_layout(&self) -> Result<WorkspaceLayoutMode, LomoError> {
        self.workspace_layout_mode()?.map_or_else(
            || self.workspace_layout_health().map(|health| health.mode),
            Ok,
        )
    }

    /// Measures the current shape without blocking on SAF directory enumeration when committed
    /// state and a verified local projection already supply the exact counts.
    ///
    /// # Errors
    /// Reports incomplete workspace observations.
    pub fn workspace_layout_health(&self) -> Result<WorkspaceLayoutHealth, LomoError> {
        const SLOW_LISTING: Duration = Duration::from_millis(800);

        if let Some(mode) = self.workspace_layout_mode()? {
            let mut health = WorkspaceLayoutHealth {
                mode,
                can_choose: false,
                root_journals: 0,
                flat_images: 0,
                slow_listing: false,
            };
            if mode == WorkspaceLayoutMode::Sharded {
                return Ok(health);
            }
            if self.projection_verified.load(Ordering::Acquire) {
                self.with_reader(|reader| {
                    reader.visit_legacy_layout_paths(|path| {
                        count_legacy_path(&mut health.root_journals, &mut health.flat_images, path);
                    })
                })?;
                return Ok(health);
            }
            let _held = self.write_behind.exclusive()?;
            let started = Instant::now();
            self.io().visit_workspace_files(
                ListingView::Notes,
                (),
                |path| path == lomo_workspace::IMAGES_ROOT_NAME,
                |(), files| {
                    count_legacy_files(&mut health.root_journals, &mut health.flat_images, files);
                    Ok(())
                },
            )?;
            health.slow_listing = started.elapsed() > SLOW_LISTING;
            return Ok(health);
        }

        let _held = self.write_behind.exclusive()?;
        let started = Instant::now();
        let scan = self.scan_unbound_layout()?;
        let bound = self.bind_observed_layout(scan.mode)?;
        let preferred = if bound.is_none() {
            self.with_control(ControlStore::workspace_layout_preference)?
        } else {
            None
        };
        Ok(WorkspaceLayoutHealth {
            mode: bound
                .or(preferred)
                .unwrap_or(WorkspaceLayoutMode::FlatLegacy),
            can_choose: bound.is_none(),
            root_journals: scan.root_journals,
            flat_images: scan.flat_images,
            slow_listing: started.elapsed() > SLOW_LISTING,
        })
    }

    /// Sets or updates the initial layout preference while no journal or managed attachment has
    /// committed a physical layout.
    ///
    /// # Errors
    /// Rejects committed layouts, unverified projections and incomplete directory observations.
    pub fn choose_initial_layout(&self, mode: WorkspaceLayoutMode) -> Result<(), LomoError> {
        let held = self.write_behind.exclusive()?;
        self.recover_pending(&held)?;
        self.require_verified_projection()?;
        if self.workspace_layout_mode()?.is_some() {
            return Err(conflict(
                "workspace_layout_conflict",
                "workspace layout already established",
            ));
        }
        if let Some(observed) = self.scan_unbound_layout()?.mode {
            self.bind_observed_layout(Some(observed))?;
            return Err(conflict(
                "workspace_layout_conflict",
                "workspace layout already established",
            ));
        }
        self.with_control_mut(|control| control.set_workspace_layout_preference(mode))
    }

    fn scan_unbound_layout(&self) -> Result<LayoutScan, LomoError> {
        WorkspaceIo::physical(&self.config, &self.executor).visit_workspace_files(
            ListingView::Notes,
            LayoutScan::default(),
            |path| !path.starts_with('.') && is_migration_directory(path),
            |mut scan, files| {
                scan.mode = observe_layout_page(scan.mode, files)?;
                count_legacy_files(&mut scan.root_journals, &mut scan.flat_images, files);
                Ok(scan)
            },
        )
    }

    pub(crate) fn observe_workspace_layout(
        &self,
        listing: &[DocumentMetadata],
    ) -> Result<Option<WorkspaceLayoutMode>, LomoError> {
        self.bind_observed_layout(observe_layout_page(None, listing)?)
    }

    fn bind_observed_layout(
        &self,
        observed: Option<WorkspaceLayoutMode>,
    ) -> Result<Option<WorkspaceLayoutMode>, LomoError> {
        if let Some(mode) = observed {
            self.with_control_mut(|control| control.bind_workspace_layout_mode(mode))?;
            Ok(Some(mode))
        } else {
            self.workspace_layout_mode()
        }
    }

    pub(crate) fn resolve_create_document_path(
        &self,
        explicit: Option<RelativeWorkspacePath>,
        filename: &str,
    ) -> Result<RelativeWorkspacePath, LomoError> {
        let mut observed = self.workspace_layout_mode()?;
        if observed.is_none() && explicit.is_none() {
            observed = self.bind_observed_layout(self.scan_unbound_layout()?.mode)?;
        }
        let preferred = if observed.is_none() {
            self.with_control(ControlStore::workspace_layout_preference)?
        } else {
            None
        };
        let mode = match (observed, explicit.as_ref()) {
            (Some(mode), _) => mode,
            (None, None) => preferred.unwrap_or(WorkspaceLayoutMode::FlatLegacy),
            (None, Some(path)) => {
                if daily_file(path.as_str())
                    .is_some_and(|(_, date)| is_sharded_journal(path.as_str(), date))
                {
                    WorkspaceLayoutMode::Sharded
                } else {
                    WorkspaceLayoutMode::FlatLegacy
                }
            }
        };
        let path = if let Some(path) = explicit {
            if let Some((_, date)) = daily_file(path.as_str())
                && (previous_journal(path.as_str(), date)
                    || is_sharded_journal(path.as_str(), date)
                        != (mode == WorkspaceLayoutMode::Sharded))
            {
                return Err(conflict(
                    "workspace_layout_conflict",
                    "explicit journal path disagrees with the committed workspace layout",
                ));
            }
            path
        } else if mode == WorkspaceLayoutMode::Sharded {
            sharded_journal(filename)?.ok_or_else(|| {
                crate::error::validation(
                    "invalid_journal_filename",
                    "journal filename has no valid date",
                )
            })?
        } else {
            RelativeWorkspacePath::parse(filename)?
        };
        if observed.is_none() {
            self.with_control_mut(|control| control.bind_workspace_layout_mode(mode))?;
        }
        Ok(path)
    }
}

impl WorkspaceSession {
    /// Moves journals and attachments to shard directories, preserving memo IDs and link targets.
    ///
    /// # Errors
    /// Conflicts prevent layout publication. An interrupted migration resumes on reopen.
    pub fn migrate_workspace_layout(
        &self,
        destination: WorkspaceLayoutDestination<'_>,
    ) -> Result<(), LomoError> {
        let _progress_guard = MigrationProgressGuard(&self.layout_migration_progress);
        let direct_root = match destination {
            WorkspaceLayoutDestination::Direct(root) => Some(root),
            WorkspaceLayoutDestination::Provider { .. } => None,
        };
        let held = self.write_behind.exclusive()?;
        self.recover_pending(&held)?;
        let active = self.with_control(ControlStore::workspace_layout_migration_active)?;
        let rebuild = self.with_control(ControlStore::workspace_layout_rebuild_pending)?;
        if !active && !rebuild {
            self.require_verified_projection()?;
            self.ensure_legacy_import_ready()?;
            let mode = self.workspace_layout_mode()?.ok_or_else(|| {
                conflict(
                    "workspace_layout_unselected",
                    "choose a layout before migrating an empty workspace",
                )
            })?;
            if !self.freeze_layout_migration(destination, mode)? {
                return Ok(());
            }
        }
        self.projection_verified.store(false, Ordering::Release);
        self.resume_workspace_layout_migration(direct_root)?;
        self.layout_migration_progress
            .set(WorkspaceLayoutMigrationPhase::RebuildingIndex, 0, 0);
        self.rebuild_locked(false)?;
        self.with_control_mut(ControlStore::complete_workspace_layout_rebuild)?;
        self.projection_verified.store(true, Ordering::Release);
        Ok(())
    }

    fn freeze_layout_migration(
        &self,
        destination: WorkspaceLayoutDestination<'_>,
        mode: WorkspaceLayoutMode,
    ) -> Result<bool, LomoError> {
        self.layout_migration_progress
            .set(WorkspaceLayoutMigrationPhase::Scanning, 0, 0);
        let io = WorkspaceIo::physical(&self.config, &self.executor);
        crate::record_plan::validate_workspace_layout(&io)?;
        let mut needs_move = false;
        let mut plan = WorkspaceLayoutPlan::open(&self.config.exchange_dir)?;
        io.visit_workspace_files(
            ListingView::Notes,
            (),
            is_migration_directory,
            |(), files| {
                observe_layout_page(Some(mode), files)?;
                plan.add_inputs(files.iter().filter_map(|file| {
                    let WorkspaceTarget::Relative(path) = file.target() else {
                        return None;
                    };
                    let path = path.as_str();
                    let media = is_legacy_media(path);
                    needs_move |= media
                        || daily_file(path).is_some_and(|(_, date)| previous_journal(path, date));
                    (media || is_rewrite_document(path)).then_some((
                        path,
                        media,
                        file.evidence().length(),
                    ))
                }))
            },
        )?;
        if mode == WorkspaceLayoutMode::Sharded && !needs_move {
            return Ok(false);
        }
        check_migration_space(&plan, destination, &self.config.exchange_dir)?;
        let media_count = plan.input_count(true)?;
        let document_count = plan.input_count(false)?;
        let plan_total = media_count.saturating_add(document_count);
        let mut plan_completed = 0_u64;
        self.layout_migration_progress
            .set(WorkspaceLayoutMigrationPhase::Planning, 0, plan_total);
        if media_count > 0 {
            plan.visit_inputs(false, |path, _| {
                record_attachment_dates(&io, &RelativeWorkspacePath::parse(&path)?, &plan)
            })?;
            let today = self.current_workspace_date()?;
            plan.visit_inputs(true, |path, _| {
                let source = RelativeWorkspacePath::parse(&path)?;
                let filename = path.rsplit('/').next().unwrap_or(&path);
                let date = plan
                    .attachment_date(&path, filename)?
                    .as_deref()
                    .map(parse_date_key)
                    .transpose()?;
                stage_media_migration(&io, &source, date, today, &plan)?;
                plan_completed = plan_completed.saturating_add(1);
                self.layout_migration_progress.set(
                    WorkspaceLayoutMigrationPhase::Planning,
                    plan_completed,
                    plan_total,
                );
                Ok(())
            })?;
        }
        plan.visit_inputs(false, |path, _| {
            let source = RelativeWorkspacePath::parse(&path)?;
            if let Some(file) = plan_document_migration(&io, &source, &plan, self)? {
                plan.add_document(&file)?;
            }
            plan_completed = plan_completed.saturating_add(1);
            self.layout_migration_progress.set(
                WorkspaceLayoutMigrationPhase::Planning,
                plan_completed,
                plan_total,
            );
            Ok(())
        })?;
        self.with_control_mut(|control| plan.publish(control))?;
        Ok(true)
    }

    pub(crate) fn resume_workspace_layout_migration(
        &self,
        direct_root: Option<&Path>,
    ) -> Result<(), LomoError> {
        if !self.with_control(ControlStore::workspace_layout_migration_active)? {
            return Ok(());
        }
        let total_entries =
            self.with_control(ControlStore::workspace_layout_migration_remaining_count)?;
        let mut completed_entries = 0_u64;
        let io = WorkspaceIo::physical(&self.config, &self.executor);
        crate::record_plan::validate_workspace_layout(&io)?;
        while let Some(file) =
            self.with_control(ControlStore::next_workspace_layout_migration_file)?
        {
            match file.action {
                WorkspaceLayoutMigrationAction::CopyMedia => {
                    self.layout_migration_progress.set(
                        WorkspaceLayoutMigrationPhase::CopyingMedia,
                        completed_entries,
                        total_entries,
                    );
                    self.apply_media_migration(&io, &file, direct_root)?;
                    completed_entries = completed_entries.saturating_add(1);
                    self.layout_migration_progress.set(
                        WorkspaceLayoutMigrationPhase::CopyingMedia,
                        completed_entries,
                        total_entries,
                    );
                }
                WorkspaceLayoutMigrationAction::WriteDocument => {
                    self.layout_migration_progress.set(
                        WorkspaceLayoutMigrationPhase::UpdatingNotes,
                        completed_entries,
                        total_entries,
                    );
                    self.apply_document_migration(&io, &file)?;
                    completed_entries = completed_entries.saturating_add(1);
                    self.layout_migration_progress.set(
                        WorkspaceLayoutMigrationPhase::UpdatingNotes,
                        completed_entries,
                        total_entries,
                    );
                }
                WorkspaceLayoutMigrationAction::RemoveMedia => {
                    self.layout_migration_progress.set(
                        WorkspaceLayoutMigrationPhase::CleaningUp,
                        completed_entries,
                        total_entries,
                    );
                    let plan = self.with_control(|control| {
                        control.workspace_layout_cleanup_plan(&self.config.exchange_dir)
                    })?;
                    verify_migrated_documents(&io, &plan)?;
                    break;
                }
            }
        }
        while let Some(file) =
            self.with_control(ControlStore::next_workspace_layout_migration_file)?
        {
            if file.action != WorkspaceLayoutMigrationAction::RemoveMedia {
                return Err(migration_conflict("unexpected action during media cleanup"));
            }
            self.layout_migration_progress.set(
                WorkspaceLayoutMigrationPhase::CleaningUp,
                completed_entries,
                total_entries,
            );
            self.apply_media_migration(&io, &file, direct_root)?;
            completed_entries = completed_entries.saturating_add(1);
            self.layout_migration_progress.set(
                WorkspaceLayoutMigrationPhase::CleaningUp,
                completed_entries,
                total_entries,
            );
        }
        // An external writer may have added a legacy file after the plan was frozen.
        io.visit_workspace_files(
            ListingView::Notes,
            (),
            is_migration_directory,
            |(), files| {
                observe_layout_page(Some(WorkspaceLayoutMode::Sharded), files)?;
                Ok(())
            },
        )?;
        self.with_control_mut(ControlStore::finish_workspace_layout_migration)
    }

    fn apply_media_migration(
        &self,
        io: &WorkspaceIo<'_>,
        file: &WorkspaceLayoutMigrationFile,
        direct_root: Option<&Path>,
    ) -> Result<(), LomoError> {
        let source = RelativeWorkspacePath::parse(&file.source_path)?;
        let destination = RelativeWorkspacePath::parse(&file.destination_path)?;
        if source == destination
            || !is_legacy_media(source.as_str())
            || !crate::types::is_attachment_namespace(destination.as_str())
            || !is_sharded_media(destination.as_str())
            || !is_known_media(destination.as_str())
            || file.source_digest != file.destination_digest
            || file.destination_payload.is_some()
        {
            return Err(migration_conflict("invalid migration media pair"));
        }
        let digest = lomo_core::Sha256Digest::parse(&file.source_digest)?;
        let before = io.stat(&source)?;
        let after = io.stat(&destination)?;
        for item in [&before, &after].into_iter().flatten() {
            if item.evidence().verified_digest() != Some(&digest) {
                return Err(migration_conflict(
                    "media bytes changed since the migration preflight",
                ));
            }
        }
        if file.action == WorkspaceLayoutMigrationAction::CopyMedia {
            let before = before
                .as_ref()
                .ok_or_else(|| migration_conflict("original media is missing"))?;
            if after.is_none() {
                let linked = direct_root
                    .is_some_and(|root| try_direct_hard_link(root, &source, &destination));
                if !linked {
                    io.copy_observed(&source, &destination, before)?;
                }
                let copied = io
                    .stat(&destination)?
                    .ok_or_else(|| migration_conflict("media copy disappeared"))?;
                if copied.evidence().verified_digest() != Some(&digest) {
                    return Err(migration_conflict("media copy failed verification"));
                }
            }
            self.with_control_mut(|control| control.workspace_layout_media_copied(source.as_str()))
        } else {
            if after.is_none() {
                return Err(migration_conflict("verified media copy is missing"));
            }
            if let Some(before) = &before {
                io.delete_observed(&source, before.evidence())?;
            }
            self.with_control_mut(|control| {
                control.complete_workspace_layout_migration_file(source.as_str())
            })
        }
    }

    fn apply_document_migration(
        &self,
        io: &WorkspaceIo<'_>,
        file: &WorkspaceLayoutMigrationFile,
    ) -> Result<(), LomoError> {
        let source = RelativeWorkspacePath::parse(&file.source_path)?;
        let destination = RelativeWorkspacePath::parse(&file.destination_path)?;
        if !is_rewrite_document(source.as_str())
            || sharded_journal(source.as_str())?
                .as_ref()
                .unwrap_or(&source)
                != &destination
        {
            return Err(migration_conflict("invalid migration document pair"));
        }
        let payload = migration_payload(file)?;
        let source_digest = SourceFingerprint::parse(&file.source_digest)?;
        let destination_digest = SourceFingerprint::parse(&file.destination_digest)?;
        let before = io.read(&source)?;
        if source == destination {
            let before = before
                .as_ref()
                .ok_or_else(|| migration_conflict("document to rewrite is missing"))?;
            let baselines =
                lomo_workspace::SessionStateLayout::for_state_dir(&self.config.state_dir).baselines;
            let present = SourceFingerprint::of_bytes(&before.bytes);
            if present != destination_digest {
                if present != source_digest {
                    return Err(migration_conflict(
                        "document changed since the migration preflight",
                    ));
                }
                // Providers can truncate before a replacement is fully written. Preserve
                // the original under the journal's source digest before risking that write.
                crate::private_io::remember_baseline(&baselines, &before.bytes)?;
                io.write(&source, Some(before), payload)?;
                require_migration_copy(io, &destination, &destination_digest)?;
            }
            if daily_file(source.as_str()).is_some() {
                let saved;
                let original = if present == source_digest {
                    Some(before.bytes.as_slice())
                } else {
                    saved = crate::private_io::baseline_bytes(&baselines, source_digest.as_str())?;
                    saved.as_deref()
                };
                if let Some(rebound) =
                    self.prepare_journal_identity(&source, &destination, original, payload)?
                {
                    self.with_control_mut(|control| {
                        control.upsert_identity_map(&rebound, epoch_millis()?)
                    })?;
                }
            }
        } else {
            verify_migration_copy(before.as_ref(), &source_digest)?;
            let after = io.read(&destination)?;
            verify_migration_copy(after.as_ref(), &destination_digest)?;
            let relocated = self.prepare_journal_identity(
                &source,
                &destination,
                before.as_ref().map(|file| file.bytes.as_slice()),
                payload,
            )?;
            if after.is_none() {
                if before.is_none() {
                    return Err(migration_conflict(
                        "both copies of a migration document are missing",
                    ));
                }
                io.write(&destination, None, payload)?;
            }
            if let Some(relocated) = relocated {
                require_migration_copy(io, &destination, &destination_digest)?;
                self.with_control_mut(|control| {
                    control.move_workspace_layout_identity(
                        source.as_str(),
                        &relocated,
                        epoch_millis()?,
                    )
                })?;
            }
            if let Some(before) = &before {
                require_migration_copy(io, &destination, &destination_digest)?;
                io.delete(&source, before)?;
            }
        }
        self.with_control_mut(|control| {
            control.complete_workspace_layout_migration_file(source.as_str())
        })
    }

    fn prepare_journal_identity(
        &self,
        source: &RelativeWorkspacePath,
        destination: &RelativeWorkspacePath,
        before: Option<&[u8]>,
        payload: &[u8],
    ) -> Result<Option<MemoIdentityMap>, LomoError> {
        let (original, moved) = self.with_control(|control| {
            Ok((
                control.get_identity_map_for_path(self.config.root_id, source.as_str())?,
                if source == destination {
                    None
                } else {
                    control.get_identity_map_for_path(self.config.root_id, destination.as_str())?
                },
            ))
        })?;
        let stem = crate::document_plan::filename_stem(source)?;
        let rewritten =
            parse_workspace_document(&SourceBytes::try_from_str(migration_text(payload)?)?, stem)?;
        let identity = match (original, moved) {
            (Some(identity), None)
                if source == destination
                    && identity.source_fingerprint() == rewritten.source().fingerprint() =>
            {
                return Ok(None);
            }
            (Some(identity), None) => identity,
            (None, Some(identity))
                if identity.source_fingerprint() == rewritten.source().fingerprint() =>
            {
                return Ok(None);
            }
            _ => {
                return Err(migration_conflict(
                    "journal identity missing, changed or already occupied",
                ));
            }
        };
        let before = before.ok_or_else(|| {
            migration_conflict("journal identity still references a missing source")
        })?;
        let original =
            parse_workspace_document(&SourceBytes::try_from_str(migration_text(before)?)?, stem)?;
        identity
            .relocate_document(
                OperationId::parse(&format!(
                    "layout-{}",
                    crate::csprng::generate_hex_token(16)?
                ))?,
                WorkspaceRelativePath::parse(destination.as_str())?,
                &original,
                &rewritten,
            )
            .map(Some)
    }
}

fn check_migration_space(
    plan: &WorkspaceLayoutPlan,
    destination: WorkspaceLayoutDestination<'_>,
    exchange: &Path,
) -> Result<(), LomoError> {
    let scratch = migration_filesystem(exchange)?;
    let destination = match destination {
        WorkspaceLayoutDestination::Direct(root) => Some(migration_filesystem(root)?),
        WorkspaceLayoutDestination::Provider { available_bytes } => {
            available_bytes.map(|available| (available, 1, None))
        }
    };
    let mut scratch_bytes = 0;
    let mut copies = 0_u64;
    plan.visit_inputs(true, |_, bytes| {
        scratch_bytes = scratch_bytes.max(rounded_bytes(bytes, scratch.1));
        if let Some((_, allocation, _)) = destination {
            copies = copies.saturating_add(rounded_bytes(bytes, allocation));
        }
        Ok(())
    })?;
    if let Some((available, allocation, device)) = destination {
        let mut document = 0;
        plan.visit_inputs(false, |_, bytes| {
            document = document.max(rounded_bytes(bytes, allocation));
            Ok(())
        })?;
        let local_scratch = if device.is_none() || device == scratch.2 {
            scratch_bytes
        } else {
            0
        };
        require_migration_bytes(
            available,
            copies.saturating_add(document.max(local_scratch)),
            "workspace",
        )?;
    }
    require_migration_bytes(scratch.0, scratch_bytes, "temporary storage")
}

#[cfg(windows)]
fn migration_filesystem(path: &Path) -> Result<(u64, u64, Option<u64>), LomoError> {
    let space_error = |error: std::io::Error| {
        crate::error::storage("workspace_migration_space_unavailable", error.to_string())
    };
    let available = fs4::available_space(path).map_err(space_error)?;
    let allocation = fs4::allocation_granularity(path)
        .map_err(space_error)?
        .max(1);
    Ok((available, allocation, None))
}

#[cfg(unix)]
fn migration_filesystem(path: &Path) -> Result<(u64, u64, Option<u64>), LomoError> {
    use std::os::unix::fs::MetadataExt;

    let stats = rustix::fs::statvfs(path).map_err(|error| {
        crate::error::storage("workspace_migration_space_unavailable", error.to_string())
    })?;
    let device = std::fs::metadata(path)
        .map_err(|error| {
            crate::error::storage("workspace_migration_space_unavailable", error.to_string())
        })?
        .dev();
    let allocation = stats.f_frsize.max(1);
    Ok((
        stats.f_bavail.saturating_mul(allocation),
        allocation,
        Some(device),
    ))
}

const fn rounded_bytes(length: u64, allocation: u64) -> u64 {
    length.div_ceil(allocation).saturating_mul(allocation)
}

fn require_migration_bytes(available: u64, required: u64, storage: &str) -> Result<(), LomoError> {
    if available < required {
        return Err(crate::error::storage(
            "workspace_migration_space_insufficient",
            format!("{storage} has {available} available bytes, {required} needed for migration"),
        ));
    }
    Ok(())
}

fn migration_conflict(message: &str) -> LomoError {
    conflict("workspace_migration_conflict", message)
}

fn migration_payload(file: &WorkspaceLayoutMigrationFile) -> Result<&[u8], LomoError> {
    let payload = file
        .destination_payload
        .as_deref()
        .ok_or_else(|| migration_conflict("migration document payload is missing"))?;
    if SourceFingerprint::of_bytes(payload).as_str() != file.destination_digest {
        return Err(migration_conflict(
            "migration document payload does not match its recorded digest",
        ));
    }
    Ok(payload)
}

fn migration_text(bytes: &[u8]) -> Result<&str, LomoError> {
    std::str::from_utf8(bytes).map_err(|error| {
        crate::error::validation("workspace_migration_invalid_utf8", error.to_string())
    })
}

fn verify_migration_copy(
    observed: Option<&FileSnapshot>,
    digest: &SourceFingerprint,
) -> Result<(), LomoError> {
    if observed.is_some_and(|observed| &SourceFingerprint::of_bytes(&observed.bytes) != digest) {
        return Err(migration_conflict(
            "journal bytes changed since the migration preflight",
        ));
    }
    Ok(())
}

fn require_migration_copy(
    io: &WorkspaceIo<'_>,
    destination: &RelativeWorkspacePath,
    digest: &SourceFingerprint,
) -> Result<(), LomoError> {
    let observed = io.require(destination)?;
    verify_migration_copy(Some(&observed), digest)
}

fn is_migration_directory(path: &str) -> bool {
    !matches!(
        path,
        lomo_workspace::GIT_ROOT_NAME
            | lomo_workspace::layout::relative::ROOT
            | lomo_media::STAGE_DIR_NAME
            | lomo_media::MEDIA_TRASH_DIR_NAME
            | lomo_media::MEDIA_DELETE_INTENT_DIR_NAME
    )
}

fn is_legacy_media(path: &str) -> bool {
    crate::types::is_attachment_namespace(path) && is_known_media(path) && !is_sharded_media(path)
}

fn is_known_media(path: &str) -> bool {
    Path::new(path)
        .extension()
        .and_then(|ext| ext.to_str())
        .is_some_and(|ext| lomo_media::classify_extension(&ext.to_ascii_lowercase()).is_some())
}

fn is_sharded_media(path: &str) -> bool {
    path.rsplit_once('/').is_some_and(|(directory, _)| {
        directory
            .strip_suffix("/media")
            .is_some_and(lomo_workspace::layout::is_layout_year)
    })
}

fn previous_journal(path: &str, date: CivilDate) -> bool {
    path.split_once('/')
        .is_some_and(|(year, name)| year == format!("{:04}", date.year()) && !name.contains('/'))
}

fn previous_media_partition(path: &str) -> Option<(&str, &str)> {
    let (partition, name) = path.rsplit_once('/')?;
    if !lomo_workspace::layout::is_media_month_partition(partition) {
        return None;
    }
    let (_, month) = partition.split_once('/')?;
    Some((month.split_once('-')?.0, name))
}

fn is_rewrite_document(path: &str) -> bool {
    let user_markdown = !path.starts_with('.') && !crate::types::is_attachment_namespace(path);
    let markdown_extension = path
        .rsplit_once('.')
        .is_some_and(|(_, ext)| ext.eq_ignore_ascii_case("md"));
    lomo_workspace::is_trash_record_path(path) || (user_markdown && markdown_extension)
}

// A resumed cleanup cannot assume the documents read during preflight still exist
// unchanged. Reuse the same parser so code spans and quoted examples remain literal.
fn verify_migrated_documents(
    io: &WorkspaceIo<'_>,
    remaining: &WorkspaceLayoutPlan,
) -> Result<(), LomoError> {
    io.visit_workspace_files(
        ListingView::Notes,
        (),
        |path| is_migration_directory(path) && !crate::types::is_attachment_namespace(path),
        |(), files| {
            observe_layout_page(Some(WorkspaceLayoutMode::Sharded), files)?;
            for item in files {
                let WorkspaceTarget::Relative(path) = item.target() else {
                    return Err(migration_conflict(
                        "unexpected workspace root in file listing",
                    ));
                };
                if is_rewrite_document(path.as_str()) {
                    let source = io.require(path)?;
                    let (content, _) = migration_content(path, &source)?;
                    if rewrite_with_attachment_lookup(&content, remaining)? != content {
                        return Err(migration_conflict(
                            "a document still references original media",
                        ));
                    }
                }
            }
            Ok(())
        },
    )
}

fn migration_content<'a>(
    path: &RelativeWorkspacePath,
    source: &'a FileSnapshot,
) -> Result<(Cow<'a, str>, Option<CivilDate>), LomoError> {
    if lomo_workspace::is_trash_record_path(path.as_str()) {
        let trash = decode_trash_record(&source.bytes)?;
        Ok((
            Cow::Owned(trash.body),
            daily_file(&trash.source_path).map(|(_, date)| date),
        ))
    } else {
        Ok((
            Cow::Borrowed(migration_text(&source.bytes)?),
            daily_file(path.as_str()).map(|(_, date)| date),
        ))
    }
}

fn record_attachment_dates(
    io: &WorkspaceIo<'_>,
    path: &RelativeWorkspacePath,
    plan: &WorkspaceLayoutPlan,
) -> Result<(), LomoError> {
    let source = io.require(path)?;
    let (content, date) = migration_content(path, &source)?;
    if let Some(date) = date {
        let parsed = project_markdown_facts(&SourceBytes::try_from_str(&content)?)?;
        plan.add_attachment_dates(
            parsed
                .attachment_destinations()
                .iter()
                .filter_map(|destination| {
                    lomo_workspace::canonical_attachment_path(destination.raw())
                }),
            &format_date_key(date, DateFormat::YyyyMmDdHyphen),
        )?;
    }
    Ok(())
}

fn stage_media_migration(
    io: &WorkspaceIo<'_>,
    source: &RelativeWorkspacePath,
    referenced_date: Option<CivilDate>,
    today: CivilDate,
    plan: &WorkspaceLayoutPlan,
) -> Result<(), LomoError> {
    let observed = io
        .stat(source)?
        .ok_or_else(|| migration_conflict("media source disappeared"))?;
    if let Some((year, name)) = previous_media_partition(source.as_str()) {
        let destination = RelativeWorkspacePath::parse(&format!("{year}/media/{name}"))?;
        if plan.has_destination(destination.as_str())? || io.inspect(&destination)?.is_some() {
            return Err(migration_conflict(
                "sharded media destination already exists",
            ));
        }
        let digest = observed
            .evidence()
            .verified_digest()
            .ok_or_else(|| migration_conflict("unverified media source"))?;
        return plan.add_media(source.as_str(), destination.as_str(), digest.as_str());
    }
    io.with_source_artifact(
        source,
        lomo_core::ExpectedFingerprint::matching(observed.evidence().clone()),
        |artifact, _| {
            let path = io.config.exchange_dir.join(artifact.token().as_str());
            let date = if let Some(date) = referenced_date {
                date
            } else {
                media_migration_date(
                    &path,
                    source,
                    observed.modified_at_ms(),
                    &io.config.time_zone,
                )?
                .unwrap_or(today)
            };
            let suggested = lomo_media::sharded_media_path(&path, source.as_str(), date.year())?;
            let destination = if plan.has_destination(suggested.as_str())? {
                let (stem, extension) = suggested
                    .as_str()
                    .rsplit_once('.')
                    .ok_or_else(|| migration_conflict("sharded media path has no extension"))?;
                let digest = SourceFingerprint::of_bytes(source.as_str().as_bytes());
                let discriminator = digest
                    .as_str()
                    .get(..16)
                    .ok_or_else(|| migration_conflict("invalid source path digest"))?;
                RelativeWorkspacePath::parse(&format!("{stem}-{discriminator}.{extension}"))?
            } else {
                RelativeWorkspacePath::parse(suggested.as_str())?
            };
            if plan.has_destination(destination.as_str())? || io.inspect(&destination)?.is_some() {
                return Err(migration_conflict(
                    "sharded media destination already exists",
                ));
            }
            plan.add_media(
                source.as_str(),
                destination.as_str(),
                artifact.digest().as_str(),
            )
        },
    )
}

fn media_migration_date(
    artifact: &Path,
    source: &RelativeWorkspacePath,
    modified_at_ms: Option<i64>,
    time_zone: &str,
) -> Result<Option<CivilDate>, LomoError> {
    if lomo_workspace::attachment_media_class(source.as_str()) == lomo_workspace::MediaClass::Image
    {
        let file = std::fs::File::open(artifact).map_err(|error| {
            crate::error::storage("migration_media_read_failed", error.to_string())
        })?;
        if let Some((year, month, day)) = lomo_media::image_capture_date(file)? {
            return Ok(Some(CivilDate::new(i32::from(year), month, day)?));
        }
    }
    modified_at_ms
        .map(|stamp| crate::calendar::local_date(stamp, time_zone).map_err(LomoError::from))
        .transpose()
}

fn plan_document_migration(
    io: &WorkspaceIo<'_>,
    source: &RelativeWorkspacePath,
    lookup: &WorkspaceLayoutPlan,
    session: &WorkspaceSession,
) -> Result<Option<WorkspaceLayoutMigrationFile>, LomoError> {
    let raw = source.as_str();
    let before = io.require(source)?;
    let (destination, bytes) = if lomo_workspace::is_trash_record_path(raw) {
        let mut trash = decode_trash_record(&before.bytes)?;
        if let Some(path) = sharded_journal(&trash.source_path)? {
            path.as_str().clone_into(&mut trash.source_path);
        }
        trash.body = rewrite_with_attachment_lookup(&trash.body, lookup)?;
        let render = project_markdown_facts(&SourceBytes::try_from_str(&trash.body)?)?;
        trash.attachments = render
            .attachment_destinations()
            .iter()
            .map(lomo_workspace::ImageDest::projected)
            .collect();
        (source.clone(), encode_trash_record(&trash)?)
    } else {
        let destination = sharded_journal(raw)?.unwrap_or_else(|| source.clone());
        let bytes =
            rewrite_with_attachment_lookup(migration_text(&before.bytes)?, lookup)?.into_bytes();
        (destination, bytes)
    };
    if destination == *source && bytes == before.bytes {
        return Ok(None);
    }
    if destination != *source && io.inspect(&destination)?.is_some() {
        return Err(migration_conflict(
            "sharded journal destination already exists",
        ));
    }
    if daily_file(raw).is_some()
        && session
            .prepare_journal_identity(source, &destination, Some(&before.bytes), &bytes)?
            .is_none()
    {
        return Err(migration_conflict(
            "destination already owns journal identities",
        ));
    }
    Ok(Some(WorkspaceLayoutMigrationFile {
        source_path: raw.to_owned(),
        destination_path: destination.as_str().to_owned(),
        source_digest: SourceFingerprint::of_bytes(&before.bytes)
            .as_str()
            .to_owned(),
        destination_digest: SourceFingerprint::of_bytes(&bytes).as_str().to_owned(),
        destination_payload: Some(bytes),
        action: WorkspaceLayoutMigrationAction::WriteDocument,
    }))
}

fn try_direct_hard_link(
    root: &Path,
    source: &RelativeWorkspacePath,
    destination: &RelativeWorkspacePath,
) -> bool {
    let source_path = root.join(source.as_str());
    let destination_path = root.join(destination.as_str());
    if let Some(parent) = destination_path.parent()
        && std::fs::create_dir_all(parent).is_err()
    {
        return false;
    }
    std::fs::hard_link(&source_path, &destination_path).is_ok()
}
