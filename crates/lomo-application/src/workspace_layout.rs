//! Session-owned selection of legacy versus sharded workspace paths.

use std::borrow::Cow;
use std::path::Path;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

use lomo_core::{
    DocumentKind, DocumentMetadata, LomoError, OperationId, RelativeWorkspacePath, WorkspaceTarget,
};
use lomo_store::{
    ControlStore, WorkspaceLayoutMigrationAction, WorkspaceLayoutMigrationFile, WorkspaceLayoutPlan,
};
use lomo_workspace::{
    SourceBytes, SourceFingerprint, WorkspaceLayoutMode, WorkspaceRelativePath,
    decode_trash_record, encode_trash_record, parse_workspace_document, project_markdown_facts,
    rewrite_with_attachment_lookup,
};

use crate::calendar::{CivilDate, DateFormat, format_date_key, parse_date_key};
use crate::error::conflict;
use crate::session::WorkspaceSession;
use crate::workspace_io::{FileSnapshot, WorkspaceIo, epoch_millis};

/// The scale signals for an existing workspace.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct WorkspaceLayoutHealth {
    pub mode: WorkspaceLayoutMode,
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

fn count_legacy_files(
    root_journals: &mut usize,
    flat_images: &mut usize,
    files: &[DocumentMetadata],
) {
    for item in files {
        if let WorkspaceTarget::Relative(path) = item.target() {
            let raw = path.as_str();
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
            is_sharded_media(raw)
        } else if let Some((_, date)) = daily_file(raw) {
            is_sharded_journal(raw, date)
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
        !filename.contains('/') && year == format!("{:04}", date.year())
    })
}

fn sharded_journal(path: &str) -> Result<Option<RelativeWorkspacePath>, LomoError> {
    daily_file(path)
        .map(|(name, date)| RelativeWorkspacePath::parse(&format!("{:04}/{name}", date.year())))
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

    /// Measures the current shape under the same generation lock as workspace mutation.
    ///
    /// # Errors
    /// Reports incomplete workspace observations.
    pub fn workspace_layout_health(&self) -> Result<WorkspaceLayoutHealth, LomoError> {
        const SLOW_LISTING: Duration = Duration::from_millis(800);

        let _held = self.write_behind.exclusive()?;
        let started = Instant::now();
        if let Some(mode) = self.workspace_layout_mode()? {
            let mut health = WorkspaceLayoutHealth {
                mode,
                root_journals: 0,
                flat_images: 0,
                slow_listing: false,
            };
            if mode == WorkspaceLayoutMode::Sharded {
                return Ok(health);
            }
            let io = self.io();
            let images = RelativeWorkspacePath::parse(lomo_workspace::IMAGES_ROOT_NAME)?;
            let mut count = |(), files: &[DocumentMetadata]| {
                count_legacy_files(&mut health.root_journals, &mut health.flat_images, files);
                Ok(())
            };
            io.visit_workspace_files((), |_| false, &mut count)?;
            let root_elapsed = started.elapsed();
            let image_started = Instant::now();
            if io
                .inspect(&images)?
                .is_some_and(|item| item.kind() == DocumentKind::Directory)
            {
                io.visit_workspace_subtree(&images, (), |_| false, &mut count)?;
            }
            health.slow_listing = root_elapsed.max(image_started.elapsed()) > SLOW_LISTING;
            return Ok(health);
        }
        let scan = self.scan_unbound_layout()?;
        Ok(WorkspaceLayoutHealth {
            mode: self
                .bind_observed_layout(scan.mode)?
                .unwrap_or(WorkspaceLayoutMode::Sharded),
            root_journals: scan.root_journals,
            flat_images: scan.flat_images,
            slow_listing: started.elapsed() > SLOW_LISTING,
        })
    }

    fn scan_unbound_layout(&self) -> Result<LayoutScan, LomoError> {
        WorkspaceIo::physical(&self.config, &self.executor).visit_workspace_files(
            LayoutScan::default(),
            is_migration_directory,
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
        let mode = match (observed, explicit.as_ref()) {
            (Some(mode), _) => mode,
            (None, None) => WorkspaceLayoutMode::Sharded,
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
                && is_sharded_journal(path.as_str(), date) != (mode == WorkspaceLayoutMode::Sharded)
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
        let held = self.write_behind.exclusive()?;
        self.recover_pending(&held)?;
        let active = self.with_control(ControlStore::workspace_layout_migration_active)?;
        let rebuild = self.with_control(ControlStore::workspace_layout_rebuild_pending)?;
        if !active && !rebuild {
            self.require_verified_projection()?;
            self.ensure_legacy_import_ready()?;
            match self.workspace_layout_mode()? {
                Some(WorkspaceLayoutMode::Sharded) => return Ok(()),
                Some(WorkspaceLayoutMode::FlatLegacy) => {}
                None => {
                    return Err(conflict(
                        "workspace_migration_not_legacy",
                        "migration requires a legacy workspace",
                    ));
                }
            }
            self.freeze_layout_migration(destination)?;
        }
        self.projection_verified.store(false, Ordering::Release);
        self.resume_workspace_layout_migration()?;
        self.rebuild_locked(false)?;
        self.with_control_mut(ControlStore::complete_workspace_layout_rebuild)?;
        self.projection_verified.store(true, Ordering::Release);
        Ok(())
    }

    fn freeze_layout_migration(
        &self,
        destination: WorkspaceLayoutDestination<'_>,
    ) -> Result<(), LomoError> {
        let io = self.io();
        let mut plan = WorkspaceLayoutPlan::open(&self.config.exchange_dir)?;
        io.visit_workspace_files((), is_migration_directory, |(), files| {
            plan.add_inputs(files.iter().filter_map(|file| {
                let WorkspaceTarget::Relative(path) = file.target() else {
                    return None;
                };
                let path = path.as_str();
                let media = is_legacy_media(path);
                (media || is_rewrite_document(path)).then_some((
                    path,
                    media,
                    file.evidence().length(),
                ))
            }))
        })?;
        check_migration_space(&plan, destination, &self.config.exchange_dir)?;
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
            stage_media_migration(&io, &source, date, today, &plan)
        })?;
        self.with_control_mut(|control| {
            plan.publish(control, |source| {
                plan_document_migration(&io, &RelativeWorkspacePath::parse(&source)?, &plan)
            })
        })
    }

    pub(crate) fn resume_workspace_layout_migration(&self) -> Result<(), LomoError> {
        if !self.with_control(ControlStore::workspace_layout_migration_active)? {
            return Ok(());
        }
        while let Some(file) =
            self.with_control(ControlStore::next_workspace_layout_migration_file)?
        {
            match file.action {
                WorkspaceLayoutMigrationAction::CopyMedia
                | WorkspaceLayoutMigrationAction::RemoveMedia => {
                    self.apply_media_migration(&file)?;
                }
                WorkspaceLayoutMigrationAction::WriteDocument => {
                    self.apply_document_migration(&file)?;
                }
            }
        }
        self.with_control_mut(ControlStore::finish_workspace_layout_migration)
    }

    fn apply_media_migration(&self, file: &WorkspaceLayoutMigrationFile) -> Result<(), LomoError> {
        let source = RelativeWorkspacePath::parse(&file.source_path)?;
        let destination = RelativeWorkspacePath::parse(&file.destination_path)?;
        let digest = lomo_core::Sha256Digest::parse(&file.source_digest)?;
        let io = self.io();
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
                io.copy_observed(&source, &destination, before)?;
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
        file: &WorkspaceLayoutMigrationFile,
    ) -> Result<(), LomoError> {
        let source = RelativeWorkspacePath::parse(&file.source_path)?;
        let destination = RelativeWorkspacePath::parse(&file.destination_path)?;
        let source_digest = SourceFingerprint::parse(&file.source_digest)?;
        let destination_digest = SourceFingerprint::parse(&file.destination_digest)?;
        let io = self.io();
        let before = io.read(&source)?;
        if source == destination {
            let before = before
                .as_ref()
                .ok_or_else(|| migration_conflict("document to rewrite is missing"))?;
            let present = SourceFingerprint::of_bytes(&before.bytes);
            if present != destination_digest {
                if present != source_digest {
                    return Err(migration_conflict(
                        "document changed since the migration preflight",
                    ));
                }
                io.write(&source, Some(before), migration_payload(file)?)?;
            }
        } else {
            let after = io.read(&destination)?;
            verify_migration_copy(before.as_ref(), &source_digest)?;
            verify_migration_copy(after.as_ref(), &destination_digest)?;
            if after.is_none() {
                if before.is_none() {
                    return Err(migration_conflict(
                        "both copies of a migration document are missing",
                    ));
                }
                io.write(&destination, None, migration_payload(file)?)?;
            }
            if let Some(identity) = self.with_control(|control| {
                control.get_identity_map_for_path(self.config.root_id, source.as_str())
            })? {
                let before = before.as_ref().ok_or_else(|| {
                    migration_conflict("journal identity still references a missing source")
                })?;
                let stem = crate::document_plan::filename_stem(&source)?;
                let original = parse_workspace_document(
                    &SourceBytes::try_from_str(migration_text(&before.bytes)?)?,
                    stem,
                )?;
                let rewritten = parse_workspace_document(
                    &SourceBytes::try_from_str(migration_text(migration_payload(file)?)?)?,
                    stem,
                )?;
                let relocated = identity.relocate_document(
                    OperationId::parse(&format!(
                        "layout-{}",
                        crate::csprng::generate_hex_token(16)?
                    ))?,
                    WorkspaceRelativePath::parse(destination.as_str())?,
                    &original,
                    &rewritten,
                )?;
                self.with_control_mut(|control| {
                    control.move_workspace_layout_identity(
                        source.as_str(),
                        &relocated,
                        epoch_millis()?,
                    )
                })?;
            }
            if let Some(before) = &before {
                io.delete(&source, before)?;
            }
        }
        self.with_control_mut(|control| {
            control.complete_workspace_layout_migration_file(source.as_str())
        })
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
    path.split_once('/')
        .and_then(|(_, relative)| relative.split_once('/'))
        .is_some_and(|(month, name)| is_media_month(month) && !name.contains('/'))
}

fn is_media_month(raw: &str) -> bool {
    raw.split_once('-').is_some_and(|(year, month)| {
        year.len() == 4 && month.len() == 2 && parse_date_key(&format!("{year}-{month}-01")).is_ok()
    })
}

fn is_rewrite_document(path: &str) -> bool {
    let user_markdown = !path.starts_with('.') && !crate::types::is_attachment_namespace(path);
    let markdown_extension = path
        .rsplit_once('.')
        .is_some_and(|(_, ext)| ext.eq_ignore_ascii_case("md"));
    lomo_workspace::is_trash_record_path(path) || (user_markdown && markdown_extension)
}

fn record_attachment_dates(
    io: &WorkspaceIo<'_>,
    path: &RelativeWorkspacePath,
    plan: &WorkspaceLayoutPlan,
) -> Result<(), LomoError> {
    let source = io.require(path)?;
    let (content, date) = if lomo_workspace::is_trash_record_path(path.as_str()) {
        let trash = decode_trash_record(&source.bytes)?;
        (
            Cow::Owned(trash.body),
            daily_file(&trash.source_path).map(|(_, date)| date),
        )
    } else {
        (
            Cow::Borrowed(migration_text(&source.bytes)?),
            daily_file(path.as_str()).map(|(_, date)| date),
        )
    };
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
    io.with_observed_artifact(source, &observed, |artifact, _| {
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
        let suggested =
            lomo_media::sharded_media_path(&path, source.as_str(), date.year(), date.month())?;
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
    })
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
