//! Media and archive FFI conversions.
//!
//! Stage, finalize, promote and orphan operations pass paths and content facts.
//! Legacy ZIP restore runs through the session command
//! `session_import_archive` (lomo-application `archive_cmd`), not through standalone DTO
//! wrappers. Image previews receive host-opened originals and return encoded derivatives.

use std::path::{Path, PathBuf};

use boltffi::{data, export};
use lomo_media::{
    ArtifactId, ContentDigest, MediaMime, MediaRelativePath, MediaSource, MediaStaged, PromotePlan,
    StageLease, StageLedger, StageOwnerKind, allocate_recording_target, finalize_recording,
    stage_directory, stage_media, suggest_human_relative_path,
};

use crate::EngineError;

/// How the host supplied media bytes on disk (path only).
#[data]
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum MediaSourceKind {
    #[default]
    DirectPath,
    StagedTemp,
}

/// Staged media facts returned to the host (paths + digest wire forms).
#[data]
#[derive(Clone, Debug, Default)]
pub struct MediaStagedDto {
    pub digest: String,
    pub size: u64,
    pub mime: String,
    pub staging_path: String,
    pub human_name_hint: String,
    /// Owner-suggested final relative path (`media/...`); hosts must not invent digests basenames.
    pub suggested_final_relative_path: String,
}

/// One planned promote under a memo operation-id (path-only).
#[data]
#[derive(Clone, Debug, Default)]
pub struct MediaPromotePlanDto {
    pub operation_id: String,
    pub staged: MediaStagedDto,
    pub final_relative_path: String,
}

/// Trash entry for orphan sweep input/output.
#[data]
#[derive(Clone, Debug, Default)]
pub struct MediaTrashEntryDto {
    pub digest: String,
    pub trash_path: String,
    pub trashed_at_ms: u64,
    pub expires_at_ms: u64,
}

/// Who currently holds staged bytes (owner vocabulary for the stage ledger).
#[data]
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum MediaStageOwnerKindDto {
    /// An in-progress editor draft that imported the media.
    #[default]
    Draft,
    /// A frozen memo operation committing the staged media.
    PendingOperation,
    /// A sync/LAN receive session staging inbound media.
    IncomingTransfer,
    /// A committed document reference keeping bytes alive.
    CommittedReference,
}

/// One lease over a staged artifact.
#[data]
#[derive(Clone, Debug, Default)]
pub struct MediaStageLeaseDto {
    pub artifact_id: String,
    pub owner_kind: MediaStageOwnerKindDto,
    pub owner_id: String,
}

/// Durable staged artifact record returned to the host.
#[data]
#[derive(Clone, Debug, Default)]
pub struct MediaStageRecordDto {
    pub artifact_id: String,
    pub digest: String,
    pub size: u64,
    pub mime: String,
    pub staging_path: String,
    pub human_name_hint: String,
    /// Collision-free workspace-relative destination resolved by the media owner.
    pub suggested_final_relative_path: String,
    pub leases: Vec<MediaStageLeaseDto>,
    /// False when the staged bytes vanished; the draft must surface a recoverable failure.
    pub staged_bytes_present: bool,
}

/// Result of releasing one stage lease.
#[data]
#[derive(Clone, Debug, Default)]
pub struct MediaStageReleaseDto {
    pub artifact_id: String,
    pub remaining_leases: u64,
    pub bytes_deleted: bool,
}

fn staged_to_dto(staged: MediaStaged) -> MediaStagedDto {
    MediaStagedDto {
        digest: staged.digest.as_str().to_owned(),
        size: staged.size,
        mime: staged.mime.as_str().to_owned(),
        staging_path: staged.staging_path.to_string_lossy().into_owned(),
        human_name_hint: staged.human_name_hint,
        suggested_final_relative_path: staged.suggested_final_relative_path,
    }
}

fn staged_from_dto(dto: &MediaStagedDto) -> Result<MediaStaged, EngineError> {
    let digest = ContentDigest::parse(&dto.digest).map_err(EngineError::from)?;
    let mime = MediaMime::parse(&dto.mime).map_err(EngineError::from)?;
    let suggested = if dto.suggested_final_relative_path.is_empty() {
        // Recovery of older hosts: re-derive from mime + hint under owner policy.
        suggest_human_relative_path(
            Path::new(&dto.human_name_hint)
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or(&dto.human_name_hint),
            mime,
        )
        .map_err(EngineError::from)?
        .as_str()
        .to_owned()
    } else {
        // Validate host-supplied path still obeys media relative-path law.
        MediaRelativePath::parse(&dto.suggested_final_relative_path)
            .map_err(EngineError::from)?
            .as_str()
            .to_owned()
    };
    Ok(MediaStaged {
        digest,
        size: dto.size,
        mime,
        staging_path: PathBuf::from(&dto.staging_path),
        human_name_hint: dto.human_name_hint.clone(),
        suggested_final_relative_path: suggested,
    })
}

pub(crate) fn promote_plan_from_dto(dto: &MediaPromotePlanDto) -> Result<PromotePlan, EngineError> {
    let staged = staged_from_dto(&dto.staged)?;
    let final_relative_path =
        MediaRelativePath::parse(&dto.final_relative_path).map_err(EngineError::from)?;
    Ok(PromotePlan {
        operation_id: dto.operation_id.clone(),
        staged,
        final_relative_path,
    })
}

/// Stages media from a host path into the media stage directory (path-only).
///
/// # Errors
///
/// Media validation/storage errors.
pub fn ffi_stage_media(
    media_root: &str,
    source_kind: MediaSourceKind,
    source_path: &str,
    human_name_hint: &str,
) -> Result<MediaStagedDto, EngineError> {
    let root = PathBuf::from(media_root);
    let path = PathBuf::from(source_path);
    let source = match source_kind {
        MediaSourceKind::DirectPath => MediaSource::DirectPath { path },
        MediaSourceKind::StagedTemp => MediaSource::StagedTemp { path },
    };
    let staged = stage_media(&root, source, human_name_hint).map_err(EngineError::from)?;
    Ok(staged_to_dto(staged))
}

/// Allocates a recording target under the stage directory (path-only).
///
/// # Errors
///
/// Media validation/storage errors.
pub fn ffi_allocate_recording_target(
    media_root: &str,
    extension: &str,
) -> Result<String, EngineError> {
    let path =
        allocate_recording_target(Path::new(media_root), extension).map_err(EngineError::from)?;
    Ok(path.to_string_lossy().into_owned())
}

/// Finalizes a recording path into staged media (path-only).
///
/// # Errors
///
/// Media validation/storage errors.
pub fn ffi_finalize_recording(
    media_root: &str,
    recording_path: &str,
    human_name_hint: &str,
) -> Result<MediaStagedDto, EngineError> {
    let staged = finalize_recording(
        Path::new(media_root),
        Path::new(recording_path),
        human_name_hint,
    )
    .map_err(EngineError::from)?;
    Ok(staged_to_dto(staged))
}

/// Records a freshly staged artifact in the durable stage ledger and acquires one lease.
///
/// Destination evidence comes from the active session capability, including mounted media roots.
///
/// # Errors
///
/// Media validation/storage errors.
#[expect(
    clippy::needless_pass_by_value,
    reason = "BoltFFI boundary owns the staged DTO"
)]
pub fn ffi_record_stage_lease(
    session: &lomo_application::WorkspaceSession,
    staged: MediaStagedDto,
    owner_kind: MediaStageOwnerKindDto,
    owner_id: &str,
) -> Result<MediaStageRecordDto, EngineError> {
    let staged = staged_from_dto(&staged)?;
    let lease = stage_lease(ArtifactId::of_digest(&staged.digest), owner_kind, owner_id)?;
    let record = session
        .record_media_stage_lease(&staged, lease)
        .map_err(EngineError::from)?;
    Ok(stage_record_to_dto(&record))
}

/// Lists the durable stage records currently leased by one exact holder.
///
/// # Errors
///
/// Media storage/corruption errors.
pub fn ffi_stage_records_for_owner(
    media_root: &str,
    owner_kind: MediaStageOwnerKindDto,
    owner_id: &str,
) -> Result<Vec<MediaStageRecordDto>, EngineError> {
    let ledger = load_ledger(media_root)?;
    Ok(ledger
        .records_for_owner(owner_kind_from_dto(owner_kind), owner_id)
        .iter()
        .map(stage_record_to_dto)
        .collect())
}

/// Transfers one holder's lease to another without deleting staged bytes.
///
/// # Errors
///
/// Media validation/storage errors.
#[expect(
    clippy::needless_pass_by_value,
    reason = "BoltFFI boundary owns the lease DTOs"
)]
pub fn ffi_transfer_stage_lease(
    media_root: &str,
    from: MediaStageLeaseDto,
    to: MediaStageLeaseDto,
) -> Result<MediaStageReleaseDto, EngineError> {
    let from = stage_lease_from_dto(&from)?;
    let to = stage_lease_from_dto(&to)?;
    let stage_dir = stage_directory(Path::new(media_root));
    let mut ledger = StageLedger::load(&stage_dir).map_err(EngineError::from)?;
    let outcome = ledger
        .transfer(&stage_dir, &from, to)
        .map_err(EngineError::from)?;
    Ok(stage_release_to_dto(&outcome))
}

/// Releases one lease; staged bytes are deleted only when no lease remains.
///
/// # Errors
///
/// Media validation/storage errors.
#[expect(
    clippy::needless_pass_by_value,
    reason = "BoltFFI boundary owns the lease DTO"
)]
pub fn ffi_release_stage_lease(
    media_root: &str,
    lease: MediaStageLeaseDto,
) -> Result<MediaStageReleaseDto, EngineError> {
    let lease = stage_lease_from_dto(&lease)?;
    let stage_dir = stage_directory(Path::new(media_root));
    let mut ledger = StageLedger::load(&stage_dir).map_err(EngineError::from)?;
    let outcome = ledger
        .release(&stage_dir, &lease)
        .map_err(EngineError::from)?;
    Ok(stage_release_to_dto(&outcome))
}

fn load_ledger(media_root: &str) -> Result<StageLedger, EngineError> {
    let stage_dir = stage_directory(Path::new(media_root));
    StageLedger::load(&stage_dir).map_err(EngineError::from)
}

const fn owner_kind_from_dto(kind: MediaStageOwnerKindDto) -> StageOwnerKind {
    match kind {
        MediaStageOwnerKindDto::Draft => StageOwnerKind::Draft,
        MediaStageOwnerKindDto::PendingOperation => StageOwnerKind::PendingOperation,
        MediaStageOwnerKindDto::IncomingTransfer => StageOwnerKind::IncomingTransfer,
        MediaStageOwnerKindDto::CommittedReference => StageOwnerKind::CommittedReference,
    }
}

fn stage_lease(
    artifact_id: ArtifactId,
    owner_kind: MediaStageOwnerKindDto,
    owner_id: &str,
) -> Result<StageLease, EngineError> {
    StageLease::new(artifact_id, owner_kind_from_dto(owner_kind), owner_id)
        .map_err(EngineError::from)
}

fn stage_lease_from_dto(dto: &MediaStageLeaseDto) -> Result<StageLease, EngineError> {
    let artifact_id = ArtifactId::parse(&dto.artifact_id).map_err(EngineError::from)?;
    stage_lease(artifact_id, dto.owner_kind, &dto.owner_id)
}

fn stage_record_to_dto(record: &lomo_media::StageRecord) -> MediaStageRecordDto {
    MediaStageRecordDto {
        artifact_id: record.artifact_id.as_str().to_owned(),
        digest: record.digest.as_str().to_owned(),
        size: record.size,
        mime: record.mime.as_str().to_owned(),
        staging_path: record.staging_path.to_string_lossy().into_owned(),
        human_name_hint: record.human_name_hint.clone(),
        suggested_final_relative_path: record.suggested_final_relative_path.clone(),
        leases: record
            .leases
            .iter()
            .map(|lease| MediaStageLeaseDto {
                artifact_id: lease.artifact_id.as_str().to_owned(),
                owner_kind: owner_kind_to_dto(lease.owner_kind),
                owner_id: lease.owner_id.clone(),
            })
            .collect(),
        staged_bytes_present: record.is_present(),
    }
}

const fn owner_kind_to_dto(kind: StageOwnerKind) -> MediaStageOwnerKindDto {
    match kind {
        StageOwnerKind::Draft => MediaStageOwnerKindDto::Draft,
        StageOwnerKind::PendingOperation => MediaStageOwnerKindDto::PendingOperation,
        StageOwnerKind::IncomingTransfer => MediaStageOwnerKindDto::IncomingTransfer,
        StageOwnerKind::CommittedReference => MediaStageOwnerKindDto::CommittedReference,
    }
}

fn stage_release_to_dto(outcome: &lomo_media::StageRelease) -> MediaStageReleaseDto {
    MediaStageReleaseDto {
        artifact_id: outcome.artifact_id.as_str().to_owned(),
        remaining_leases: outcome.remaining_leases,
        bytes_deleted: outcome.bytes_deleted,
    }
}

/// Converts promote plan DTOs for memo apply (`pending_promotes` wire).
///
/// # Errors
///
/// Returns an engine error when any plan DTO fails validation or conversion.
pub fn pending_promotes_from_ffi(
    plans: &[MediaPromotePlanDto],
) -> Result<Vec<PromotePlan>, EngineError> {
    plans.iter().map(promote_plan_from_dto).collect()
}

/// Metadata and the requested preview bytes; the original stays behind the host file handle.
#[data]
#[derive(Clone, Debug)]
pub struct ImagePreviewDto {
    pub content_blake3: String,
    pub width: u32,
    pub height: u32,
    pub thumbhash: Vec<u8>,
    pub bytes: Vec<u8>,
}

/// One-shot host descriptor transport for SAF file handles.
#[export]
#[derive(Debug)]
pub struct ImagePreviewDescriptor {
    receiver: lomo_platform_fs::DescriptorReceiver,
}

#[export]
impl ImagePreviewDescriptor {
    /// Prepares a local endpoint for the host's already-open file.
    ///
    /// # Errors
    /// Returns platform failures if handle transfer is unavailable.
    pub fn open() -> Result<Self, EngineError> {
        let receiver = lomo_platform_fs::DescriptorReceiver::open().map_err(EngineError::from)?;
        Ok(Self { receiver })
    }

    /// Abstract socket address exposed to the Android platform adapter.
    #[must_use]
    pub fn socket_name(&self) -> String {
        self.receiver.name().to_owned()
    }
}

#[export]
impl crate::LomoEngine {
    /// Resolves one image thumbnail from an original held open by the platform.
    ///
    /// # Errors
    /// Returns structured source, decoding, and cache failures.
    #[expect(
        clippy::needless_pass_by_value,
        reason = "BoltFFI requires owned wire strings"
    )]
    pub fn image_preview(
        &self,
        source_key: String,
        source_path: String,
        grid: bool,
    ) -> Result<ImagePreviewDto, EngineError> {
        crate::session_ffi::with_session(self, |session| {
            session.image_preview(
                &source_key,
                Path::new(&source_path),
                image_preview_tier(grid),
            )
        })
        .map(image_preview_to_ffi)
    }

    /// Decodes an original from a descriptor already transferred by the host.
    ///
    /// # Errors
    /// Returns structured descriptor, decoding and cache failures.
    #[expect(
        clippy::needless_pass_by_value,
        reason = "BoltFFI requires owned wire strings"
    )]
    pub fn image_preview_from_descriptor(
        &self,
        source_key: String,
        descriptor: &ImagePreviewDescriptor,
        grid: bool,
    ) -> Result<ImagePreviewDto, EngineError> {
        let source = descriptor.receiver.receive().map_err(EngineError::from)?;
        crate::session_ffi::with_session(self, |session| {
            session.image_preview_from_file(&source_key, source, image_preview_tier(grid))
        })
        .map(image_preview_to_ffi)
    }
}

const fn image_preview_tier(grid: bool) -> lomo_application::ImagePreviewTier {
    if grid {
        lomo_application::ImagePreviewTier::Grid
    } else {
        lomo_application::ImagePreviewTier::Preview
    }
}

fn image_preview_to_ffi(preview: lomo_application::ImagePreview) -> ImagePreviewDto {
    ImagePreviewDto {
        content_blake3: preview.metadata.content_blake3,
        width: preview.metadata.width,
        height: preview.metadata.height,
        thumbhash: preview.metadata.thumbhash,
        bytes: preview.bytes,
    }
}
