//! Shared application lifecycle and commands. Physical writes use one frozen transaction path.

use std::sync::{
    Arc, Mutex, RwLock,
    atomic::{AtomicBool, AtomicU64, Ordering},
};

use lomo_core::{LomoError, OperationId, PageSize, PlatformActionExecutor, RelativeWorkspacePath};
use lomo_store::{
    ControlStore, DocumentPublication, MemoPage, MemoQuery, MemoQueryBoundary, MemoQueryStart,
    MemoSnapshot, MemoWindowSides, PageCursor, ProjectionClock, ProjectionWriter,
    ReaderPoolOptions, RebuildResult, SafProjectionMutation, SafProjectionMutationKind,
    SearchCoordinator, SearchIndexStats, SidebarProjection, Store, StoreReader, StoreReaderPool,
    StoreSearchMode,
};
use lomo_workspace::{
    DocumentPatchCommand, MemoId, MemoIdentityChange, encode_trash_record,
    trash_record_relative_path,
};

use crate::{
    config::WorkspaceSessionConfig,
    csprng::generate_device_id,
    document_plan::{DocumentRead, LoadedDocument, project_memo},
    draft::{ConflictEvidence, DraftStore},
    error::{storage, validation},
    intent::{
        IntentJournal, PendingControlCommit, PendingControlStateChange, PendingStateChangeKind,
    },
    lock::TransactionLock,
    private_io::{read_optional, write_atomic},
    record_plan::{history_projection, trash_snapshot},
    transaction::{PlannedFile, TransactionInput, payload_digest},
    types::{
        CreateMemoRequest, CreateMemoResult, DeleteMemoRequest, DeleteMemoResult, MemoVersion,
        PinMemoRequest, PinMemoResult, PinPolicy, UpdateMemoRequest, UpdateMemoResult,
    },
    workspace_io::{WorkspaceIo, epoch_millis},
};

pub struct WorkspaceSession {
    pub(crate) config: WorkspaceSessionConfig,
    pub(crate) executor: Arc<dyn PlatformActionExecutor>,
    pub(crate) intent_journal: Arc<IntentJournal>,
    pub(crate) write_behind: crate::write_behind::WriteBehind,
    pub(crate) control: Mutex<ControlStore>,
    pub(crate) thumbnail_cache: Mutex<Option<Arc<lomo_store::ThumbnailCache>>>,
    pub(crate) legacy_migration: crate::legacy_migration::LegacyMigrationWorker,
    device_id: String,
    pub(crate) projection_verified: AtomicBool,
    pub(crate) store: Arc<ProjectionWriter>,
    readers: StoreReaderPool,
    search_readers: StoreReaderPool,
    presentation_binding: Option<String>,
    read_gate: RwLock<()>,
    mount: Mutex<Option<RebuildResult>>,
    pub(crate) draft_store: DraftStore,
    /// Token-keyed decoded draft projections shared by the sweep and attachment
    /// queries — a draft whose file token still matches never pays a decode.
    pub(crate) draft_ref_cache: Mutex<crate::media_index::DraftRefCache>,
    /// Unified-stamp memoized attachment index — the committed revision plus
    /// pending-record, draft-evidence, and stage-ledger file tokens decide
    /// whether a read rebuilds or serves the retained index.
    pub(crate) attachment_index_cache: Mutex<crate::media_index::AttachmentIndexCache>,
    pub(crate) search_epoch: Arc<AtomicU64>,
    /// Revision-keyed query projection shared by search, tasks, review and
    /// reminder planning — collected walks and the derived views cut from
    /// them are functions of one committed revision and invalidate by key.
    pub(crate) query_projection: Mutex<crate::paging::QueryProjection>,
    pub(crate) layout_migration_progress: crate::workspace_layout::LayoutMigrationProgressTracker,
}

/// A source-local edit attached to one verified durable memo. Only replacements
/// may introduce new attachments.
pub struct MemoEdit {
    pub operation_id: OperationId,
    pub digest: String,
    pub version: MemoVersion,
    pub command: DocumentPatchCommand,
    pub pending_promotes: Vec<lomo_media::PromotePlan>,
}

impl WorkspaceSession {
    /// Host-private state root for adapters sharing this session's durable generation.
    #[must_use]
    pub fn private_state_dir(&self) -> &std::path::Path {
        &self.config.state_dir
    }

    /// Opens a readable retained projection before workspace revalidation.
    ///
    /// # Errors
    /// Propagates private storage, recovery and projection failures.
    pub fn open_for_presentation(
        config: WorkspaceSessionConfig,
        executor: Arc<dyn PlatformActionExecutor>,
    ) -> Result<Self, LomoError> {
        Self::open_internal(config, executor, true, None)
    }

    /// Opens a cached projection only when the host identifies the same verified workspace.
    ///
    /// # Errors
    /// Reports missing binding evidence, storage, recovery, and projection failures.
    pub fn open_bound_for_presentation(
        config: WorkspaceSessionConfig,
        executor: Arc<dyn PlatformActionExecutor>,
        binding: String,
    ) -> Result<Self, LomoError> {
        if binding.is_empty() {
            return Err(validation(
                "invalid_workspace_binding",
                "workspace identity is missing",
            ));
        }
        Self::open_internal(config, executor, true, Some(binding))
    }

    /// Opens private state and recovers pending transactions before admitting new commands.
    ///
    /// # Errors
    /// Private storage, corrupt journals and unresolved physical conflicts fail closed.
    pub fn open(
        config: WorkspaceSessionConfig,
        executor: Arc<dyn PlatformActionExecutor>,
    ) -> Result<Self, LomoError> {
        Self::open_internal(config, executor, false, None)
    }

    fn open_internal(
        config: WorkspaceSessionConfig,
        executor: Arc<dyn PlatformActionExecutor>,
        retain_projection: bool,
        presentation_binding: Option<String>,
    ) -> Result<Self, LomoError> {
        crate::calendar::local_date(epoch_millis()?, &config.time_zone)?;
        for directory in [
            &config.state_dir,
            &config.cache_dir,
            &config.runtime_dir,
            &config.exchange_dir,
        ] {
            std::fs::create_dir_all(directory)
                .map_err(|error| storage("private_directory_failed", error.to_string()))?;
        }
        let _lock = TransactionLock::acquire(&config.runtime_dir)?;
        let state_layout = lomo_workspace::SessionStateLayout::for_state_dir(&config.state_dir);
        let device_id = load_or_create_device_id(&state_layout.device_id)?;
        let store = ProjectionWriter::open(&config.cache_dir)?;
        let bound = store.read(|store| {
            let stored_binding = store.presentation_workspace()?;
            let matches = stored_binding == presentation_binding;
            if stored_binding.is_some() && !matches {
                store.clear_presentation_workspace()?;
            }
            Ok(matches)
        })?;
        let readers = StoreReaderPool::new(config.cache_dir.clone(), ReaderPoolOptions::default());
        // Search warmup and foreground typing may overlap without displacing a page reader.
        let search_readers = StoreReaderPool::new(
            config.cache_dir.clone(),
            ReaderPoolOptions::new(2, std::time::Duration::from_secs(5))?,
        );
        let intent_journal = Arc::new(IntentJournal::new(&state_layout)?);
        let mut control = ControlStore::open(&config.state_dir)?;
        let archive_restore =
            crate::archive_handoff::ArchiveRestore::resume(&config.state_dir, &mut control)?;
        if let Some(restore) = &archive_restore {
            executor.refresh_workspace_root(&config.capability, restore.workspace())?;
        }
        let mut session = Self {
            write_behind: crate::write_behind::WriteBehind::new(
                config.clone(),
                Arc::clone(&executor),
                Arc::clone(&intent_journal),
            ),
            intent_journal,
            control: Mutex::new(control),
            thumbnail_cache: Mutex::new(None),
            legacy_migration: crate::legacy_migration::LegacyMigrationWorker::idle(),
            readers,
            search_readers,
            presentation_binding,
            read_gate: RwLock::new(()),
            draft_store: DraftStore::new(&state_layout)?,
            draft_ref_cache: Mutex::new(crate::media_index::DraftRefCache::new()),
            attachment_index_cache: Mutex::new(crate::media_index::AttachmentIndexCache::new()),
            config,
            executor,
            device_id,
            projection_verified: AtomicBool::new(true),
            store,
            mount: Mutex::new(None),
            search_epoch: Arc::new(AtomicU64::new(0)),
            query_projection: Mutex::new(crate::paging::QueryProjection::new()),
            layout_migration_progress: crate::workspace_layout::LayoutMigrationProgressTracker::new(
            ),
        };
        let pending = session.recover_pending_files_for_mount()?;
        session.resume_workspace_layout_migration(None)?;
        let layout_migrated =
            session.with_control(ControlStore::workspace_layout_rebuild_pending)?;
        let floor = session.intent_journal.clock_floor()?;
        // Decide before restoring the clock: a migration can intentionally invalidate a
        // projection by resetting its revision or leaving incomplete rows, and a journal floor
        // cannot certify them.
        let projection_incomplete = session
            .store
            .read(|store| Ok(store.high_water_revision() == 0 || store.has_empty_time_part()?))?;
        let retained = retain_projection
            && bound
            && archive_restore.is_none()
            && !layout_migrated
            && pending.is_empty()
            && !projection_incomplete
            && session.store.read(|store| {
                Ok(store.high_water_revision() >= floor.core_revision
                    && store.workspace_listing_digest()?.is_some())
            })?;
        session
            .store
            .write(|store| store.restore_clock_floor(floor))?;
        session.finish_open_migration(
            &pending,
            retained,
            projection_incomplete || archive_restore.is_some(),
        )?;
        if layout_migrated {
            session.with_control_mut(ControlStore::complete_workspace_layout_rebuild)?;
        }
        if let Some(restore) = archive_restore {
            restore.complete(&session.config.state_dir)?;
        }
        Ok(session)
    }

    fn finish_open_migration(
        &mut self,
        pending: &[OperationId],
        retained: bool,
        projection_incomplete: bool,
    ) -> Result<(), LomoError> {
        let legacy_lomo_dir = self.config.state_dir.join(lomo_workspace::LOMO_DIR_NAME);
        let has_legacy = ControlStore::has_legacy_lomo_subtrees(&legacy_lomo_dir);
        if retained {
            let pending_workspace =
                !self.with_control(ControlStore::workspace_legacy_import_completed)?;
            if has_legacy || pending_workspace {
                let workspace = pending_workspace.then(|| {
                    Box::new(crate::legacy_migration::WorkspaceLegacyImport {
                        config: self.config.clone(),
                        executor: Arc::clone(&self.executor),
                    })
                });
                self.legacy_migration = crate::legacy_migration::LegacyMigrationWorker::start(
                    self.config.state_dir.clone(),
                    legacy_lomo_dir,
                    crate::legacy_migration::LegacyMigrationMode::FullAndCleanup(workspace),
                )?;
            }
            self.projection_verified.store(false, Ordering::Release);
            return Ok(());
        }
        if has_legacy {
            let completed = self.with_control(ControlStore::legacy_import_completed)?;
            if !completed {
                self.with_control_mut(|ctrl| {
                    let stop = AtomicBool::new(false);
                    let _summary =
                        ctrl.import_legacy_lomo_dir_with_stop(&legacy_lomo_dir, 64, &stop, false)?;
                    Ok(())
                })?;
            }
            self.legacy_migration = crate::legacy_migration::LegacyMigrationWorker::start(
                self.config.state_dir.clone(),
                legacy_lomo_dir,
                crate::legacy_migration::LegacyMigrationMode::CleanupOnly,
            )?;
        }
        self.apply_recovered_control_commits(pending)?;
        self.rebuild_locked(!pending.is_empty() || projection_incomplete)?;
        self.acknowledge_mounted_operations(pending)?;
        self.evict_stale_baselines()?;
        Ok(())
    }

    /// Blocks until any background legacy `.lomo/` migration or subtree cleanup finishes.
    ///
    /// # Errors
    /// Surfaces corrupt legacy record or cleanup failures fail-closed.
    pub fn settle_legacy_migration(&self) -> Result<(), LomoError> {
        self.legacy_migration.settle()
    }

    pub(crate) fn ensure_legacy_import_ready(&self) -> Result<(), LomoError> {
        self.legacy_migration.settle()?;
        let io = WorkspaceIo::physical(&self.config, &self.executor);
        self.with_control_mut(|control| {
            control.import_workspace_legacy_records(
                &crate::legacy_migration::WorkspaceLegacyRecords(&io),
                &AtomicBool::new(false),
            )
        })
    }

    pub(crate) fn ensure_legacy_state_for_memo(&self, memo_id: &MemoId) -> Result<(), LomoError> {
        if self.legacy_migration.is_finished() || self.legacy_migration.imports_workspace() {
            return self.legacy_migration.settle();
        }
        let legacy_lomo_dir = self.config.state_dir.join(lomo_workspace::LOMO_DIR_NAME);
        self.with_control_mut(|ctrl| {
            let _imported =
                ctrl.import_legacy_state_for_memo(&legacy_lomo_dir, memo_id.as_str())?;
            Ok(())
        })
    }

    pub(crate) fn ensure_legacy_history_for_memo(
        &self,
        memo_id: &MemoId,
        source_path: &str,
    ) -> Result<(), LomoError> {
        if self.legacy_migration.is_finished() || self.legacy_migration.imports_workspace() {
            return self.legacy_migration.settle();
        }
        let legacy_lomo_dir = self.config.state_dir.join(lomo_workspace::LOMO_DIR_NAME);
        self.with_control_mut(|ctrl| {
            let _imported = ctrl.import_legacy_history_for_memo(
                &legacy_lomo_dir,
                memo_id.as_str(),
                source_path,
            )?;
            Ok(())
        })
    }

    /// Blocks until every committed command's bytes reached the workspace.
    ///
    /// Commands return once their intent is durable and published; workspace files converge
    /// behind them. Callers that hand workspace bytes to another owner (export, an external
    /// editor, tests asserting on disk) settle first.
    ///
    /// # Errors
    /// The replay failure of the oldest unconverged intent.
    pub fn settle_workspace(&self) -> Result<(), LomoError> {
        self.write_behind.settle()
    }

    /// Backlog and stall state of write-behind convergence.
    ///
    /// # Errors
    /// Storage when the queue lock is poisoned.
    pub fn write_convergence(&self) -> Result<crate::write_behind::WriteConvergence, LomoError> {
        self.write_behind.convergence()
    }

    /// Whether the mounted projection has been reconciled in this session.
    #[must_use]
    pub fn projection_is_verified(&self) -> bool {
        self.projection_verified.load(Ordering::Acquire)
    }

    /// Formats a link from the committed target without reserving any draft file or layout.
    /// # Errors
    /// Returns a validation error for missing, pending or unaddressable memos.
    pub fn format_memo_reference(
        &self,
        target_id: &str,
        editor_id: Option<&str>,
        quote: bool,
        selection: Option<&str>,
    ) -> Result<String, LomoError> {
        let target = self.current_memo(&MemoId::parse(target_id)?)?;
        if target.summary.is_pending || Some(target_id) == editor_id {
            return Err(validation(
                "invalid_reference_target",
                "target must be another committed memo",
            ));
        }
        lomo_workspace::format_memo_reference(
            &target.summary.source_path,
            &target.summary.time_part,
            &target.body,
            quote,
            selection,
        )
    }

    /// Reads a bounded page of reverse links or forward candidates in a single snapshot.
    /// # Errors
    /// Returns validation or projection errors.
    pub fn memo_references(
        &self,
        id: &str,
        link: Option<&str>,
        offset: u32,
    ) -> Result<lomo_store::MemoReferencePage, LomoError> {
        let id = MemoId::parse(id)?;
        self.with_reader(|reader| reader.memo_references(id.as_str(), link, offset))
    }

    /// Returns today's date in the calendar used to write workspace files.
    ///
    /// # Errors
    /// Reports a clock or calendar conversion failure.
    pub fn current_workspace_date(&self) -> Result<crate::calendar::CivilDate, LomoError> {
        Ok(crate::calendar::local_date(
            epoch_millis()?,
            &self.config.time_zone,
        )?)
    }

    /// Runs the weekly integrity check from an idle host task.
    /// # Errors
    /// Returns projection or clock failures. A corruption verdict withdraws write authority.
    pub fn check_projection_integrity_if_due(&self) -> Result<bool, LomoError> {
        const INTERVAL_MS: u64 = 7 * 24 * 60 * 60 * 1000;
        if !self.projection_is_verified() {
            return Ok(false);
        }
        let now = u64::try_from(epoch_millis()?)
            .map_err(|error| validation("integrity_check_clock", error.to_string()))?;
        let last = self.store.read(Store::last_integrity_check_ms)?;
        if now.checked_sub(last).is_some_and(|age| age < INTERVAL_MS) {
            return Ok(false);
        }
        let revision = match self.with_standalone_reader(StoreReader::verify_projection_integrity) {
            Ok(revision) => revision,
            Err(error) => {
                if error.category() == lomo_core::ErrorCategory::Corruption {
                    self.projection_verified.store(false, Ordering::Release);
                }
                return Err(error);
            }
        };
        self.store
            .read(|store| store.record_integrity_check(revision, now))
    }

    pub(crate) fn require_verified_projection(&self) -> Result<(), LomoError> {
        if self.projection_is_verified() {
            Ok(())
        } else {
            Err(storage(
                "projection_revalidating",
                "workspace verification must complete before writes",
            ))
        }
    }

    #[must_use]
    pub fn device_id(&self) -> &str {
        &self.device_id
    }

    /// Cumulative token-hit/decode evidence for retained conflict-evidence drafts.
    ///
    /// Attachment-index builds decode a draft only when its file token (name, size,
    /// modification time) changed; unchanged tokens reuse the retained projection.
    ///
    /// # Errors
    /// Storage when the cache lock is poisoned.
    pub fn draft_evidence_stats(
        &self,
    ) -> Result<crate::media_index::DraftEvidenceStats, LomoError> {
        self.draft_ref_cache
            .lock()
            .map(|cache| cache.stats)
            .map_err(|error| storage("draft_ref_cache_poisoned", error.to_string()))
    }

    /// Cumulative attachment index cache evidence.
    ///
    /// `attachment_index`/`observe_attachments` rebuild only when the unified stamp —
    /// committed revision plus pending-record, draft-evidence, and stage-ledger file
    /// tokens — deviates from the last build's.
    ///
    /// # Errors
    /// Storage when the cache lock is poisoned.
    pub fn attachment_index_stats(
        &self,
    ) -> Result<crate::media_index::AttachmentIndexStats, LomoError> {
        self.attachment_index_cache
            .lock()
            .map(|cache| cache.stats)
            .map_err(|error| storage("attachment_index_cache_poisoned", error.to_string()))
    }

    /// Lazily materializes and synchronizes the Tantivy search index ahead of user typing.
    ///
    /// # Errors
    /// Propagates projection or Tantivy build/sync errors.
    pub fn warmup_search_index(&self) -> Result<SearchIndexStats, LomoError> {
        self.with_search_reader(StoreReader::warmup_search_index)
    }

    fn maybe_compact_search_changelog(&self) -> Result<(), LomoError> {
        if !SearchCoordinator::for_root(&self.config.cache_dir).has_pending_changelog_compaction() {
            return Ok(());
        }
        self.store.try_compact_search_changelog()
    }

    /// Lock-free search index readiness and sync diagnostics (never triggers disk initialization).
    #[must_use]
    pub fn search_index_stats(&self) -> SearchIndexStats {
        SearchCoordinator::for_root(&self.config.cache_dir).stats()
    }

    /// Cumulative query-projection evidence: shared summary walks and the
    /// per-screen derived sets (tasks, reminder sessions) keyed by revision.
    ///
    /// # Errors
    /// Storage when the projection lock is poisoned.
    pub fn projection_query_stats(&self) -> Result<crate::paging::ProjectionQueryStats, LomoError> {
        self.query_projection
            .lock()
            .map(|projection| projection.stats)
            .map_err(|error| storage("query_projection_poisoned", error.to_string()))
    }

    /// Result of the most recent mount or explicit projection rebuild.
    ///
    /// # Errors
    /// Storage when the session has not completed a mount.
    pub fn last_mount_result(&self) -> Result<RebuildResult, LomoError> {
        self.mount
            .lock()
            .map_err(|error| storage("store_lock_poisoned", error.to_string()))?
            .clone()
            .ok_or_else(|| storage("mount_result_missing", "session has not completed a mount"))
    }

    /// Closes the current operation epoch and retires its committed receipts.
    ///
    /// The retirement witness is durable before any receipt disappears, so a retry that names a
    /// retired operation fails with `operation_expired` instead of re-executing it. Returns
    /// `false` while pending operations still block retirement; the caller may retry later.
    ///
    /// # Errors
    /// Storage or corruption failures while publishing the witness or deleting receipts.
    pub fn seal(&self) -> Result<bool, LomoError> {
        let _held = self.write_behind.exclusive()?;
        self.intent_journal.seal()
    }

    /// Appends a new independently identified memo to its dated Markdown document.
    ///
    /// The composition of [`Self::accept_create`] and [`AcceptedCreate::commit`].
    ///
    /// # Errors
    /// Rejects stale baselines, operation reuse, invalid content and physical write failures.
    pub fn create_memo(&self, request: CreateMemoRequest) -> Result<CreateMemoResult, LomoError> {
        self.accept_create(request)?
            .commit()
            .map_err(|withdrawn| withdrawn.into_error())
    }

    /// Admits a create and publishes its pending projection row before workspace mutation.
    ///
    /// The acceptance holds the transaction lock and the minted identity; the row is queryable
    /// with `is_pending` until [`AcceptedCreate::commit`] upgrades it in place. A commit failure
    /// or an acceptance dropped without commit withdraws the row. A replayed operation is
    /// accepted with its committed receipt and no pending row.
    ///
    /// # Errors
    /// Invalid requests, an unverified projection, operation reuse and projection failures.
    pub fn accept_create(
        &self,
        mut request: CreateMemoRequest,
    ) -> Result<AcceptedCreate<'_>, LomoError> {
        request.validate()?;
        self.require_verified_projection()?;
        require_new_memo_content(&request.content)?;
        let digest = payload_digest(&request)?;
        let lock = self.write_behind.exclusive()?;
        let replay = self.replay(&lock, &request.operation_id, &digest)?;
        if let Some(receipt) = replay {
            drop(lock);
            return Ok(AcceptedCreate {
                session: self,
                state: AcceptedState::Replayed(CreateMemoResult {
                    memo_id: MemoId::parse(&receipt.memo_id)?,
                    commit_result: receipt,
                }),
            });
        }
        self.recover_pending(&lock)?;
        let now = epoch_millis()?;
        let chronology = request.chronology_epoch_ms.unwrap_or(now);
        let date_format = request.date_format.unwrap_or(self.config.date_format);
        let timestamp_format = request
            .timestamp_format
            .unwrap_or(crate::calendar::TimestampFormat::HhMmSs);
        let stamp = crate::calendar::journal_stamp_with_formats(
            chronology,
            &self.config.time_zone,
            date_format,
            timestamp_format,
        )?;
        let path =
            self.resolve_create_document_path(request.relative_path.clone(), &stamp.filename)?;
        let time_part = request.time_token.clone().unwrap_or(stamp.time_token);
        let date_key = crate::document_plan::filename_stem(&path)?.to_owned();
        self.route_attachments(
            &date_key,
            &mut request.content,
            &mut request.pending_promotes,
        )?;
        // Pending and durable rows must share the chronology a cold rebuild derives from the
        // document, including its second precision. The event timestamp belongs to history only.
        let projected_chronology =
            crate::calendar::memo_chronology(&date_key, &time_part, &self.config.time_zone)?;
        let begun = self.store.write(|store| {
            store.begin_saf_memo_create(&lomo_store::SafMemoCreateBegin {
                operation_id: request.operation_id.as_str().to_owned(),
                date_key,
                time_part: time_part.clone(),
                chronology_epoch_ms: projected_chronology,
                source_path: path.as_str().to_owned(),
                body: request.content.clone(),
            })
        })?;
        let memo_id = MemoId::parse(&begun.memo_id)?;
        Ok(AcceptedCreate {
            session: self,
            state: AcceptedState::Pending(Box::new(PendingCreate {
                _lock: lock,
                publication: lomo_store::SafProjectionCommitResult {
                    operation_id: request.operation_id.as_str().to_owned(),
                    memo_id: begun.memo_id,
                    core_revision: begun.core_revision,
                    event_sequence: begun.event_sequence,
                    content_revision: 0,
                    file_fingerprint: String::new(),
                    scopes: begun.scopes,
                    idempotent_replay: begun.idempotent_replay,
                    deleted_memos: Vec::new(),
                },
                plan: CreatePlan {
                    request,
                    digest,
                    path,
                    time_part,
                    chronology,
                    now,
                    memo_id,
                },
            })),
        })
    }

    #[expect(
        clippy::too_many_lines,
        reason = "create freezes markdown, attachments, history, and optional pin in one transaction"
    )]
    fn commit_create(
        &self,
        held: &crate::write_behind::Exclusive<'_>,
        plan: CreatePlan,
    ) -> Result<CreateMemoResult, LomoError> {
        let CreatePlan {
            request,
            digest,
            path,
            time_part,
            chronology,
            now,
            memo_id,
        } = plan;
        let io = self.io();
        // Creation follows the physical source, including verified absence. A retained query
        // projection cannot turn an externally removed document into a required existing file.
        let read = if self
            .with_reader(|store| store.source_document_fingerprint(path.as_str()))?
            .is_some()
        {
            DocumentRead::CataloguedDestination
        } else {
            DocumentRead::UncataloguedDestination
        };
        let loaded = LoadedDocument::load(&io, &self.control, path.clone(), read)?;
        if loaded.original.is_none() {
            let memo_removes = self.active_memo_ids_for_source_path(path.as_str())?;
            if !memo_removes.is_empty() {
                // These rows just lost their source attestation. Preserve the admitted pending
                // create and use the normal incremental fact publisher to retire stale siblings.
                self.store.write(|store| {
                    store.apply_scanned_incremental(&lomo_store::ScannedIncrementalFacts {
                        listing_removes: vec![path.as_str().to_owned()],
                        memo_removes,
                        ..lomo_store::ScannedIncrementalFacts::default()
                    })
                })?;
            }
        }
        if let Some(expected) = &request.expected_document_fingerprint {
            self.check_baseline(&loaded, &request.operation_id, expected, &request.content)?;
        }
        let command = DocumentPatchCommand::Append {
            path: loaded.logical_path.clone(),
            expected_fingerprint: loaded.document.source().fingerprint().clone(),
            time_part,
            content: request.content.clone(),
        };
        let changed = loaded.apply(
            request.operation_id.clone(),
            MemoIdentityChange::Append(memo_id.clone()),
            &command,
        )?;
        let fingerprint = changed.document.source().fingerprint().as_str();
        let projection = project_memo(
            &path,
            &memo_id,
            fingerprint,
            loaded.changed_memo(&changed, &memo_id)?,
            &self.config.time_zone,
        )?;
        let mut files = loaded.files(&changed);
        files.extend(crate::media_plan::plan_attachment_files(
            &io,
            &request.operation_id,
            &request.content,
            crate::media_plan::AttachmentBaseline::NewMemo,
            &request.pending_promotes,
        )?);
        let body_digest = lomo_workspace::SourceFingerprint::of_bytes(projection.body.as_bytes());
        let history_revision = lomo_workspace::HistoryRevisionV2::create(
            memo_id.as_str(),
            &[],
            projection.body.clone(),
            body_digest.as_str(),
            "",
            chronology,
        )?;
        let mut control_commit = PendingControlCommit {
            identity: Some(changed.identities),
            ..PendingControlCommit::default()
        };
        let mut mutations = vec![DocumentPublication {
            history: Some(history_projection(history_revision)),
            mutation: SafProjectionMutation {
                operation_id: request.operation_id.as_str().to_owned(),
                kind: SafProjectionMutationKind::Create,
                memo_id: memo_id.as_str().to_owned(),
                expected_revision: 0,
                expected_fingerprint: None,
                projection: Some(projection),
                trashed_at_ms: None,
                batch_targets: Vec::new(),
            },
        }];
        if request.pinned {
            control_commit
                .state_changes
                .push(PendingControlStateChange {
                    memo_id: memo_id.clone(),
                    change: PendingStateChangeKind::Pin {
                        pinned_at_ms: Some(now),
                    },
                    operation_id: request.operation_id.clone(),
                    updated_at_ms: now,
                });
            mutations.push(DocumentPublication {
                history: None,
                mutation: pin_mutation(
                    format!("{}-pin", request.operation_id.as_str()),
                    &memo_id,
                    true,
                    1,
                    fingerprint,
                ),
            });
        }
        let commit_result = self.commit_transaction(
            held,
            TransactionInput {
                operation_id: request.operation_id,
                memo_id: memo_id.clone(),
                path,
                payload_digest: digest,
                files,
                mutations,
                staging: request.pending_promotes,
                control: Some(control_commit),
            },
        )?;
        Ok(CreateMemoResult {
            memo_id,
            commit_result,
        })
    }

    /// Replaces only the addressed memo body while preserving neighboring bytes and identities.
    ///
    /// # Errors
    /// Rejects stale source versions and preserves the frozen transaction on I/O failure.
    pub fn update_memo(
        &self,
        mut request: UpdateMemoRequest,
    ) -> Result<UpdateMemoResult, LomoError> {
        request.validate()?;
        let digest = payload_digest(&request)?;
        let held = self.lock_edit(&request.version.id, !request.pending_promotes.is_empty())?;
        if let Some(receipt) = self.replay(&held, &request.operation_id, &digest)? {
            return Ok(update_result(receipt));
        }
        let (current, path, loaded) =
            self.load_active_memo_for_mutation(&held, &request.version.id)?;
        self.check_baseline(
            &loaded,
            &request.operation_id,
            &request.version.fingerprint,
            &request.content,
        )?;
        request.version.check_revision(&current.summary)?;
        self.route_attachments(
            crate::document_plan::filename_stem(&path)?,
            &mut request.content,
            &mut request.pending_promotes,
        )?;
        let command = DocumentPatchCommand::Replace {
            path: loaded.logical_path.clone(),
            expected_fingerprint: loaded.document.source().fingerprint().clone(),
            identity: loaded.memo(&request.version.id)?.identity().clone(),
            content: request.content,
        };
        self.commit_edit(
            &held,
            loaded,
            MemoEdit {
                operation_id: request.operation_id,
                digest,
                version: request.version,
                command,
                pending_promotes: request.pending_promotes,
            },
        )
    }

    pub(crate) fn lock_edit(
        &self,
        id: &MemoId,
        has_promotes: bool,
    ) -> Result<crate::write_behind::Exclusive<'_>, LomoError> {
        self.require_verified_projection()?;
        if !has_promotes
            && let Some(target) =
                self.with_reader(|store| store.get_memo_projection(id.as_str()))?
            && !target.is_trashed
        {
            return self
                .write_behind
                .document_edits(&RelativeWorkspacePath::parse(&target.source_path)?);
        }
        self.write_behind.exclusive()
    }

    pub(crate) fn commit_edit(
        &self,
        held: &crate::write_behind::Exclusive<'_>,
        loaded: LoadedDocument,
        edit: MemoEdit,
    ) -> Result<UpdateMemoResult, LomoError> {
        let MemoEdit {
            operation_id,
            digest,
            version,
            command,
            pending_promotes,
        } = edit;
        let changed = loaded.apply(
            operation_id.clone(),
            MemoIdentityChange::Update(version.id.clone()),
            &command,
        )?;
        let projection = project_memo(
            &loaded.path,
            &version.id,
            changed.document.source().fingerprint().as_str(),
            loaded.changed_memo(&changed, &version.id)?,
            &self.config.time_zone,
        )?;
        let revision = version
            .revision
            .checked_add(1)
            .ok_or_else(|| validation("revision_overflow", "memo revision overflow"))?;
        let mut files = loaded.files(&changed);
        if let DocumentPatchCommand::Replace { content, .. } = &command {
            files.extend(crate::media_plan::plan_attachment_files(
                &self.io(),
                &operation_id,
                content,
                crate::media_plan::AttachmentBaseline::ExistingMemo(
                    loaded.memo(&version.id)?.attachments(),
                ),
                &pending_promotes,
            )?);
        }
        let history = self.next_history_revision(&version.id, revision, &projection.body)?;
        let mutation = SafProjectionMutation {
            operation_id: operation_id.as_str().to_owned(),
            kind: SafProjectionMutationKind::Update,
            memo_id: version.id.as_str().to_owned(),
            expected_revision: version.revision,
            expected_fingerprint: Some(version.fingerprint),
            projection: Some(projection),
            trashed_at_ms: None,
            batch_targets: Vec::new(),
        };
        self.commit_transaction(
            held,
            TransactionInput {
                operation_id,
                memo_id: version.id,
                path: loaded.path,
                payload_digest: digest,
                files,
                mutations: vec![DocumentPublication {
                    mutation,
                    history: Some(history),
                }],
                staging: pending_promotes,
                control: Some(PendingControlCommit {
                    identity: Some(changed.identities),
                    ..PendingControlCommit::default()
                }),
            },
        )
        .map(update_result)
    }

    fn route_attachments(
        &self,
        date_key: &str,
        content: &mut String,
        promotes: &mut [lomo_media::PromotePlan],
    ) -> Result<(), LomoError> {
        if !promotes.is_empty()
            && self.workspace_layout_mode()? == Some(lomo_workspace::WorkspaceLayoutMode::Sharded)
        {
            crate::media_plan::shard_pending_attachments(
                content,
                promotes,
                crate::calendar::parse_date_key(date_key)?,
            )?;
        }
        Ok(())
    }

    fn next_history_revision(
        &self,
        memo_id: &MemoId,
        expected_revision: u64,
        body: &str,
    ) -> Result<lomo_store::ScannedHistoryProjection, LomoError> {
        self.ensure_legacy_history_for_memo(memo_id, "")?;
        let previous_tip =
            self.with_control(|control| control.get_latest_history(memo_id.as_str()))?;
        let parent_ids = match &previous_tip {
            Some(tip) => vec![lomo_workspace::RevisionId::parse(&tip.revision_id)?],
            None => Vec::new(),
        };
        let next_generation = previous_tip
            .as_ref()
            .map_or(1_u64, |tip| tip.revision_seq.saturating_add(1));
        if next_generation != expected_revision {
            return Err(crate::error::corruption(
                "history_projection_revision_mismatch",
                "projection revision disagrees with the durable history head",
            ));
        }
        let body_digest = lomo_workspace::SourceFingerprint::of_bytes(body.as_bytes());
        let revision_id = lomo_workspace::RevisionId::compute(
            memo_id.as_str(),
            &parent_ids,
            body_digest.as_str(),
            "",
        );
        Ok(lomo_store::ScannedHistoryProjection {
            memo_id: memo_id.as_str().to_owned(),
            record_id: revision_id.as_str().to_owned(),
            revision: next_generation,
            created_at_ms: epoch_millis()?,
            content: body.to_owned(),
            file_fingerprint: body_digest.as_str().to_owned(),
        })
    }

    /// Removes a memo block and retains a durable trash snapshot through the same transaction.
    ///
    /// # Errors
    /// Missing activity source (`memo_source_missing`), stale identity, invalid trash data,
    /// and platform/projection errors.
    pub fn delete_memo(&self, request: DeleteMemoRequest) -> Result<DeleteMemoResult, LomoError> {
        request.version.validate()?;
        self.require_verified_projection()?;
        let digest = payload_digest(&request)?;
        let held = self.write_behind.exclusive()?;
        if let Some(receipt) = self.replay(&held, &request.operation_id, &digest)? {
            return Ok(delete_result(receipt));
        }
        let (current, path, loaded) =
            self.load_active_memo_for_mutation(&held, &request.version.id)?;
        let baseline = lomo_workspace::SourceFingerprint::parse(&request.version.fingerprint)?;
        if !loaded.identities.unchanged_since(
            &request.version.id,
            &baseline,
            loaded.document.source().fingerprint(),
        ) {
            self.check_baseline(
                &loaded,
                &request.operation_id,
                &request.version.fingerprint,
                &current.body,
            )?;
        }
        request.version.check_revision(&current.summary)?;
        let target = loaded.memo(&request.version.id)?;
        let command = DocumentPatchCommand::Remove {
            path: loaded.logical_path.clone(),
            expected_fingerprint: loaded.document.source().fingerprint().clone(),
            identity: target.identity().clone(),
        };
        let changed = loaded.apply(
            request.operation_id.clone(),
            MemoIdentityChange::Remove(request.version.id.clone()),
            &command,
        )?;
        let fingerprint = changed.document.source().fingerprint().as_str();
        let projection = project_memo(
            &path,
            &request.version.id,
            fingerprint,
            target,
            &self.config.time_zone,
        )?;
        let trashed_at = request.trashed_at_ms.map_or_else(epoch_millis, Ok)?;
        let trash = trash_snapshot(&projection, target.time_part(), trashed_at)?;
        let mut files = loaded.files(&changed);
        let control_commit = PendingControlCommit {
            identity: Some(changed.identities),
            state_changes: vec![PendingControlStateChange {
                memo_id: request.version.id.clone(),
                change: PendingStateChangeKind::Trash {
                    trashed_at_ms: trashed_at,
                },
                operation_id: request.operation_id.clone(),
                updated_at_ms: trashed_at,
            }],
            ..PendingControlCommit::default()
        };
        let trash_path = RelativeWorkspacePath::parse(
            trash_record_relative_path(request.version.id.as_str(), &trash.source_path)?.as_str(),
        )?;
        let previous = self.io().read(&trash_path)?;
        files.push(PlannedFile::new(
            trash_path,
            previous.as_ref(),
            encode_trash_record(&trash)?,
        ));
        let mutation = SafProjectionMutation {
            operation_id: request.operation_id.as_str().to_owned(),
            kind: SafProjectionMutationKind::Delete,
            memo_id: request.version.id.as_str().to_owned(),
            expected_revision: current.summary.content_revision,
            expected_fingerprint: Some(current.summary.file_fingerprint),
            projection: Some(projection),
            trashed_at_ms: Some(trashed_at),
            batch_targets: Vec::new(),
        };
        let receipt = self.commit_transaction(
            &held,
            TransactionInput {
                operation_id: request.operation_id,
                memo_id: request.version.id,
                path,
                payload_digest: digest,
                files,
                mutations: vec![DocumentPublication {
                    mutation,
                    history: None,
                }],
                staging: Vec::new(),
                control: Some(control_commit),
            },
        )?;
        drop(held);
        Ok(delete_result(receipt))
    }

    /// Writes durable pin state, then publishes its query projection.
    ///
    /// # Errors
    /// Rejects operation reuse and invalid source identities or pin timestamps.
    pub fn pin_memo(&self, request: PinMemoRequest) -> Result<PinMemoResult, LomoError> {
        request.validate()?;
        self.require_verified_projection()?;
        let digest = payload_digest(&request)?;
        let held = self.write_behind.exclusive()?;
        let (operation_id, memo_id, pin) = request.into_parts();
        if let Some(receipt) = self.replay(&held, &operation_id, &digest)? {
            return Ok(PinMemoResult {
                commit_result: receipt,
            });
        }
        let (current, path, loaded) = self.load_active_memo_for_mutation(&held, &memo_id)?;
        loaded.memo(&memo_id)?;
        let now = epoch_millis()?;
        let pinned_at = match pin {
            PinPolicy::Unpinned => None,
            PinPolicy::Pinned { at_ms } => Some(at_ms.unwrap_or(now)),
        };
        let control_commit = PendingControlCommit {
            state_changes: vec![PendingControlStateChange {
                memo_id: memo_id.clone(),
                change: PendingStateChangeKind::Pin {
                    pinned_at_ms: pinned_at,
                },
                operation_id: operation_id.clone(),
                updated_at_ms: now,
            }],
            ..PendingControlCommit::default()
        };
        let mutation = pin_mutation(
            operation_id.as_str().to_owned(),
            &memo_id,
            pin.is_pinned(),
            current.summary.content_revision,
            loaded.fingerprint(),
        );
        let commit_result = self.commit_transaction(
            &held,
            TransactionInput {
                operation_id,
                memo_id,
                path,
                payload_digest: digest,
                files: Vec::new(),
                mutations: vec![DocumentPublication {
                    mutation,
                    history: None,
                }],
                staging: Vec::new(),
                control: Some(control_commit),
            },
        )?;
        drop(held);
        Ok(PinMemoResult { commit_result })
    }

    /// Captures unique source documents from this session's private projection for sync.
    ///
    /// The workspace root is not a projection directory. Every digest is checked against
    /// the live source before it reaches a remote planner; multiple memos share one file fact.
    ///
    /// # Errors
    /// Projection, source-read and stale-source failures are surfaced before remote publication.
    pub fn snapshot_sync_documents(&self) -> Result<crate::SessionSyncSnapshot, LomoError> {
        // A document snapshot has no external visitor. We can discard it atomically if a
        // concurrent publication wins while we read and hash the physical files.
        let before = self.settled_sync_clock()?;
        let documents = self
            .with_reader(StoreReader::sync_document_fingerprints)?
            .into_iter()
            .map(|(path, fingerprint)| {
                Ok(crate::SyncDocumentFact {
                    path: RelativeWorkspacePath::parse(&path)?,
                    fingerprint: lomo_workspace::SourceFingerprint::parse(&fingerprint)?,
                })
            })
            .collect::<Result<Vec<_>, LomoError>>()?;
        let io = WorkspaceIo::physical(&self.config, &self.executor);
        for chunk in documents.chunks(crate::workspace_io::MAX_WORKSPACE_READ_BATCH) {
            let paths: Vec<_> = chunk.iter().map(|document| document.path.clone()).collect();
            for (document, source) in chunk.iter().zip(io.require_batch(&paths)?) {
                let digest = lomo_workspace::SourceFingerprint::of_bytes(&source.bytes);
                if document.fingerprint != digest {
                    return Err(crate::error::conflict(
                        "sync_snapshot_fingerprint_mismatch",
                        "sync source changed since projection publication",
                    ));
                }
            }
        }
        if self.settled_sync_clock()? != before {
            return Err(crate::error::conflict(
                "sync_snapshot_fingerprint_mismatch",
                "workspace changed while verifying sync sources",
            ));
        }
        Ok(crate::SessionSyncSnapshot {
            generation: self.config.workspace_generation.clone(),
            documents,
        })
    }

    fn settled_sync_clock(&self) -> Result<ProjectionClock, LomoError> {
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        self.projection_clock()
    }

    /// Takes a generation-fenced inventory of admitted physical workspace files for sync.
    ///
    /// # Errors
    /// An incomplete listing, missing file or failed digest observation prevents publication.
    pub fn snapshot_sync_workspace_files(
        &self,
        includes: impl Fn(&str) -> bool,
        descend: impl Fn(&str) -> bool,
    ) -> Result<crate::SessionSyncSnapshot, LomoError> {
        let mut documents = Vec::new();
        let generation = self.visit_sync_workspace_files(includes, descend, |document| {
            documents.push(document);
            Ok(())
        })?;
        Ok(crate::SessionSyncSnapshot {
            generation,
            documents,
        })
    }

    /// Visits one page at a time while observations share the same workspace generation.
    ///
    /// # Errors
    /// Incomplete listing, invalid evidence, stale source, or visitor failure.
    pub fn visit_sync_workspace_files(
        &self,
        includes: impl Fn(&str) -> bool,
        descend: impl Fn(&str) -> bool,
        mut visit: impl FnMut(crate::SyncDocumentFact) -> Result<(), LomoError>,
    ) -> Result<lomo_workspace::WorkspaceGenerationId, LomoError> {
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        let io = self.io();
        io.visit_workspace_files(
            lomo_core::ListingView::Workspace,
            (),
            descend,
            |(), page| self.observe_sync_file_page(&io, page, &includes, &mut visit),
        )?;
        Ok(self.config.workspace_generation.clone())
    }

    /// Visits directory metadata while descending only the selected namespaces.
    ///
    /// # Errors
    /// Inconsistent workspace state or incomplete directories.
    pub fn observe_sync_directories(
        &self,
        observe: impl FnMut(&str, &lomo_core::DocumentMetadata) -> Result<bool, LomoError>,
    ) -> Result<lomo_workspace::WorkspaceGenerationId, LomoError> {
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        self.io().observe_workspace_directories(observe)?;
        Ok(self.config.workspace_generation.clone())
    }

    /// Visits the files in the requested disjoint workspace partitions.
    ///
    /// # Errors
    /// Inconsistent workspace state, incomplete listing or stale file evidence.
    pub fn visit_sync_subtrees(
        &self,
        roots: &[RelativeWorkspacePath],
        includes: impl Fn(&str) -> bool,
        mut visit: impl FnMut(crate::SyncDocumentFact) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        let io = self.io();
        for root in roots {
            if let Some(entry) = io.inspect(root)? {
                if entry.kind() != lomo_core::DocumentKind::Directory {
                    return Err(crate::error::conflict(
                        "sync_partition_not_directory",
                        "sync partition is occupied by a file",
                    ));
                }
                io.visit_workspace_subtree(
                    root,
                    (),
                    |path| path.split('/').all(|component| !component.starts_with('.')),
                    |(), page| self.observe_sync_file_page(&io, page, &includes, &mut visit),
                )?;
            }
        }
        Ok(())
    }

    fn observe_sync_file_page(
        &self,
        io: &WorkspaceIo<'_>,
        page: &[lomo_core::DocumentMetadata],
        includes: &impl Fn(&str) -> bool,
        visit: &mut impl FnMut(crate::SyncDocumentFact) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        let admitted: Vec<_> = page
            .iter()
            .filter_map(|item| match item.target() {
                lomo_core::WorkspaceTarget::Relative(path) if includes(path.as_str()) => {
                    let handle = item.document_handle().as_str();
                    let evidence = item.evidence();
                    let observation = format!(
                        "{}:{}:{handle}:{}",
                        evidence.length(),
                        handle.len(),
                        evidence.fingerprint()
                    );
                    Some((path, item, observation))
                }
                lomo_core::WorkspaceTarget::Root | lomo_core::WorkspaceTarget::Relative(_) => None,
            })
            .collect();
        let observations: Vec<_> = admitted
            .iter()
            .map(|(path, _, observation)| (path.as_str(), observation.as_str()))
            .collect();
        let cached = self
            .store
            .read(|store| store.cached_sync_file_digests(&observations))?;
        let mut changed = Vec::new();
        for ((path, item, token), cached) in admitted.iter().zip(cached) {
            let digest = if let Some(digest) = item.evidence().verified_digest().cloned().or(cached)
            {
                digest
            } else {
                let digest = stat_sync_file(io, path, item)?;
                changed.push((path.as_str(), token.as_str(), digest.clone()));
                digest
            };
            visit(crate::SyncDocumentFact {
                path: (*path).clone(),
                fingerprint: lomo_workspace::SourceFingerprint::parse(digest.as_str())?,
            })?;
        }
        if !changed.is_empty() {
            self.store
                .write(|store| store.record_sync_file_digests(&changed))?;
        }
        Ok(())
    }

    /// Reads an active memo from the disposable query projection.
    ///
    /// # Errors
    /// Propagates projection access failures.
    pub fn get_memo(&self, id: &MemoId) -> Result<Option<MemoSnapshot>, LomoError> {
        Ok(self
            .projected_memo(id.as_str())?
            .filter(|memo| !memo.summary.is_trashed))
    }

    /// Live projection publication clock for the mounted session store.
    ///
    /// # Errors
    /// Propagates projection access failures.
    pub fn projection_clock(&self) -> Result<ProjectionClock, LomoError> {
        self.with_reader(StoreReader::projection_clock)
    }

    /// Queries a bounded projection page.
    ///
    /// # Errors
    /// Propagates query validation and storage failures.
    pub fn list_memos(&self, query: &MemoQuery) -> Result<MemoPage, LomoError> {
        self.query_memos_page(query, None, None, PageSize::new(256)?)
    }

    /// Queries one page from the session projection, including an optional sort boundary.
    ///
    /// # Errors
    /// Propagates query validation and storage failures.
    pub fn query_memos_page(
        &self,
        query: &MemoQuery,
        boundary: Option<&MemoQueryBoundary>,
        cursor: Option<&PageCursor>,
        page_size: PageSize,
    ) -> Result<MemoPage, LomoError> {
        crate::search::validate_filters(&query.filters)?;
        self.with_query_reader(query, |store| {
            store.query_memos_with_boundary(query, boundary, cursor, page_size)
        })
    }

    /// Queries one page from an explicit start in the current query order.
    ///
    /// # Errors
    /// Propagates query validation and storage failures.
    pub fn query_memos_starting_at(
        &self,
        query: &MemoQuery,
        boundary: Option<&MemoQueryBoundary>,
        start: MemoQueryStart<'_>,
        page_size: PageSize,
    ) -> Result<MemoPage, LomoError> {
        crate::search::validate_filters(&query.filters)?;
        self.with_query_reader(query, |store| {
            store.query_memos_starting_at(query, boundary, start, page_size)
        })
    }

    /// Queries one lightweight gallery page from `idx_memo_gallery`.
    ///
    /// # Errors
    /// Propagates cursor validation, JSON/revision corruption, and projection storage failures.
    pub fn query_gallery_page(
        &self,
        start: MemoQueryStart<'_>,
        page_size: PageSize,
        whole_bands: bool,
    ) -> Result<lomo_store::GalleryPage, LomoError> {
        if whole_bands {
            let zone = crate::calendar::resolve_zone(&self.config.time_zone)?;
            return self
                .with_reader(|store| store.query_gallery_grid_page(start, page_size, &zone));
        }
        self.with_reader(|store| store.query_gallery_page(start, page_size))
    }

    /// Counts rows accepted by the same predicate as [`Self::query_memos_page`].
    ///
    /// # Errors
    /// Propagates query validation and storage failures.
    pub fn query_count(&self, query: &MemoQuery) -> Result<u64, LomoError> {
        crate::search::validate_filters(&query.filters)?;
        self.with_query_reader(query, |store| store.query_count(query))
    }

    /// Which of `memo_ids` still satisfy `query`, split by where they sort
    /// relative to a refresh reply's window — strictly above its head bound /
    /// strictly below its tail bound, each side in live query order.
    ///
    /// The merge replays this order over the loaded set: a loaded card absent
    /// from both sides and the reply has left the result set, and the sides
    /// give every survivor its live rank instead of a stale slot.
    ///
    /// # Errors
    /// Propagates query validation and storage failures.
    pub fn matching_memo_window(
        &self,
        query: &MemoQuery,
        memo_ids: &[String],
        head: Option<&PageCursor>,
        tail: Option<&PageCursor>,
    ) -> Result<MemoWindowSides, LomoError> {
        crate::search::validate_filters(&query.filters)?;
        self.with_query_reader(query, |store| {
            store.matching_memo_window(query, memo_ids, head, tail)
        })
    }

    /// Which of `memo_ids` satisfy `query` and `mode`, split above `head` and below `tail`.
    ///
    /// # Errors
    /// Propagates filter validation and projection storage failures.
    pub fn search_window_sides(
        &self,
        query: &MemoQuery,
        mode: crate::search::SearchMode,
        memo_ids: &[String],
        head: Option<&PageCursor>,
        tail: Option<&PageCursor>,
    ) -> Result<MemoWindowSides, LomoError> {
        crate::search::validate_filters(&query.filters)?;
        let store_mode = StoreSearchMode::from(mode);
        self.with_search_reader(|reader| {
            reader.search_window_sides(query, store_mode, memo_ids, head, tail)
        })
    }

    /// Reads the sidebar aggregate from the session projection.
    ///
    /// # Errors
    /// Propagates projection storage failures.
    pub fn sidebar_projection(&self) -> Result<SidebarProjection, LomoError> {
        self.with_reader(StoreReader::sidebar_projection)
    }

    /// Reads active tag names in descending popularity.
    ///
    /// # Errors
    /// Propagates projection storage failures.
    pub fn active_tag_names(&self) -> Result<Vec<String>, LomoError> {
        let tags = self.with_reader(StoreReader::active_tag_counts)?;
        Ok(tags.into_iter().map(|tag| tag.name).collect())
    }

    /// Reads one projected snapshot, including trashed rows.
    ///
    /// # Errors
    /// Propagates projection storage failures.
    pub fn projected_memo(&self, memo_id: &str) -> Result<Option<MemoSnapshot>, LomoError> {
        self.with_reader(|store| store.get_projected_memo(memo_id))
    }

    /// Renders bounded memo body previews from persisted projection rows in request order.
    ///
    /// # Errors
    /// Propagates schema validation, batch-limit, memo-id validation, projection storage, or
    /// Markdown presentation budget errors.
    pub fn render_memo_previews(
        &self,
        items: &[MemoPreviewRenderRequest],
        schema_version: u32,
    ) -> Result<Vec<MemoPreviewRenderOutcome>, LomoError> {
        lomo_workspace::RenderDocumentV1::reject_unknown_schema(schema_version)?;
        if items.len() > MAX_PREVIEW_RENDER_BATCH_SIZE {
            return Err(crate::error::resource_limit(
                "preview_render_batch_too_large",
                format!("preview render batch exceeds {MAX_PREVIEW_RENDER_BATCH_SIZE} item limit"),
            ));
        }
        if items.is_empty() {
            return Ok(Vec::new());
        }
        let mut unique_ids = Vec::with_capacity(items.len());
        for item in items {
            if item.memo_id.trim().is_empty() {
                return Err(validation("invalid_memo_id", "memo_id must not be blank"));
            }
            if !unique_ids.iter().any(|seen| seen == &item.memo_id) {
                unique_ids.push(item.memo_id.clone());
            }
        }
        let sources = self.with_reader(|store| store.get_memo_preview_sources(&unique_ids))?;
        let mut outcomes = Vec::with_capacity(items.len());
        for item in items {
            let Some(source) = sources.get(&item.memo_id) else {
                outcomes.push(MemoPreviewRenderOutcome::NotFound {
                    memo_id: item.memo_id.clone(),
                });
                continue;
            };
            if source.content_revision != item.expected_content_revision {
                outcomes.push(MemoPreviewRenderOutcome::RevisionMismatch {
                    memo_id: item.memo_id.clone(),
                    actual_content_revision: source.content_revision,
                });
                continue;
            }
            let bytes = lomo_workspace::SourceBytes::try_from_str(&source.body_preview)?;
            let document = lomo_workspace::render_markdown(&bytes)?;
            let source_byte_length = u64::try_from(source.body_preview.len()).map_err(|error| {
                crate::error::resource_limit("preview_render_size_overflow", error.to_string())
            })?;
            outcomes.push(MemoPreviewRenderOutcome::Rendered {
                memo_id: source.memo_id.clone(),
                content_revision: source.content_revision,
                source_byte_length,
                document,
            });
        }
        Ok(outcomes)
    }

    /// Live projection word/character rows for every active memo.
    ///
    /// # Errors
    /// Propagates projection storage failures.
    pub fn memo_statistics_rows(&self) -> Result<Vec<lomo_store::MemoStatisticsRow>, LomoError> {
        self.with_reader(StoreReader::memo_statistics_rows)
    }

    /// Canonical source-document fingerprint from the session projection.
    ///
    /// # Errors
    /// Propagates projection storage failures.
    pub fn source_document_fingerprint(
        &self,
        source_path: &str,
    ) -> Result<Option<String>, LomoError> {
        self.with_reader(|store| store.source_document_fingerprint(source_path))
    }

    /// Active memo ids projected from one source document path.
    ///
    /// # Errors
    ///
    /// Propagates path validation and projection storage failures.
    pub fn active_memo_ids_for_source_path(
        &self,
        source_path: &str,
    ) -> Result<Vec<String>, LomoError> {
        self.with_reader(|store| store.active_memo_ids_for_source_path(source_path))
    }

    /// Reconstructs the cache from portable physical facts under transaction exclusion.
    ///
    /// # Errors
    /// Unresolved identities and corrupt facts leave the previous projection intact.
    pub fn rebuild_projection(&self) -> Result<RebuildResult, LomoError> {
        let held = self.write_behind.exclusive()?;
        self.recover_pending(&held)?;
        let result = self.rebuild_locked(false)?;
        self.evict_stale_baselines()?;
        self.projection_verified.store(true, Ordering::Release);
        Ok(result)
    }

    /// Reconciles the projection using watcher-supplied changed paths.
    ///
    /// The observed set scopes the listing diff: only those paths are re-verified against the
    /// committed snapshot, and any path whose projection scope cannot be proven falls back to
    /// the full scan. Anything the watcher failed to report stays certified until the next
    /// digest-diff reconcile.
    ///
    /// # Errors
    /// Propagates scan and projection storage failures.
    pub fn reconcile_observed_paths(
        &self,
        changed_paths: &[RelativeWorkspacePath],
    ) -> Result<RebuildResult, LomoError> {
        let held = self.write_behind.exclusive()?;
        self.recover_pending(&held)?;
        self.reconcile_locked(false, Some(changed_paths))
    }

    pub(crate) fn rebuild_locked(&self, force_scan: bool) -> Result<RebuildResult, LomoError> {
        self.reconcile_locked(force_scan, None)
    }

    /// One reconcile pass: cheap listing, digest short-circuit, path-scoped incremental apply,
    /// and full materialize as the truth rebuilder when scope cannot be proven.
    fn reconcile_locked(
        &self,
        force_scan: bool,
        observed: Option<&[RelativeWorkspacePath]>,
    ) -> Result<RebuildResult, LomoError> {
        if self.with_control(ControlStore::workspace_layout_migration_active)? {
            return Err(crate::error::conflict(
                "workspace_migration_active",
                "finish the layout migration before reconciling the projection",
            ));
        }
        // Projection facts are only derivable under a supported layout. Presentation of a
        // retained projection consumes no workspace facts and therefore skips this check.
        crate::record_plan::validate_workspace_layout(&self.io())?;
        self.ensure_legacy_import_ready()?;
        if !force_scan && let Some(result) = self.try_reconcile_observed_journals(observed)? {
            return self.record_mount(result);
        }
        let evidence = crate::rebuild::list_workspace_listing(&self.config, &self.executor)?;
        let skipped_sync = evidence.skipped_sync_subtrees();
        let listing = evidence.admitted_listing()?;
        self.observe_workspace_layout(listing)?;
        let incomplete_projection = self
            .store
            .read(|store| Ok(store.high_water_revision() == 0 || store.has_empty_time_part()?))?;
        if !force_scan && !incomplete_projection {
            if let Some(digest) = evidence.listing_digest() {
                let matched = self.store.read(|store| {
                    Ok(
                        store.workspace_listing_digest()?.as_deref() == Some(digest.as_str())
                            && !crate::rebuild_incremental::control_state_diverged(
                                &self.control,
                                store,
                            )?,
                    )
                })?;
                if matched {
                    // Digest-matched reconciles stay write-free: telemetry counters
                    // persist only on passes that committed a projection write.
                    let result = self.store.read(Store::reconciled_live_result)?;
                    return self.record_mount(result);
                }
            }
            let scoped = crate::rebuild_incremental::reconcile_scoped(
                &self.config,
                &self.executor,
                &self.control,
                &self.store,
                listing,
                observed,
            )?;
            if let Some(result) = scoped {
                self.store
                    .write(|store| store.record_reconcile_telemetry(false, skipped_sync))?;
                return self.record_mount(result);
            }
        }
        let staged = crate::rebuild::stage_projection_from_listing(
            &self.config,
            &self.executor,
            &self.control,
            listing,
        )?;
        let (staged, reconciled) = self.compare_staged_projection(staged)?;
        if let Some(result) = reconciled {
            let listing_rows = staged.discard()?;
            self.store.write(|store| {
                crate::rebuild_incremental::align_listing_snapshot(store, &listing_rows)?;
                store.record_reconcile_telemetry(false, skipped_sync)
            })?;
            return self.record_mount(result);
        }
        // Build, index, verify, and COMMIT the temp DB before taking read_gate.write() so
        // foreground queries stay unblocked except during the atomic file swap and reopen.
        let prepared = staged.prepare_for_replace()?;
        let _read_exclusion = self
            .read_gate
            .write()
            .map_err(|error| storage("projection_gate_poisoned", error.to_string()))?;
        self.readers.clear_idle()?;
        self.search_readers.clear_idle()?;
        let result = self.store.replace(prepared)?;
        self.store
            .write(|store| store.record_reconcile_telemetry(true, skipped_sync))?;
        // The build commit already carried `workspace_listing_digest` derived from the exact
        // `file_listing` rows it wrote — no post-promote write exists to lose to a crash.
        self.record_mount(result)
    }

    fn try_reconcile_observed_journals(
        &self,
        observed: Option<&[RelativeWorkspacePath]>,
    ) -> Result<Option<RebuildResult>, LomoError> {
        let Some(paths) = observed.filter(|_| self.projection_is_verified()) else {
            return Ok(None);
        };
        let Some(mode) = self.workspace_layout_mode()? else {
            return Ok(None);
        };
        if self.with_control(ControlStore::workspace_layout_rebuild_pending)? {
            return Ok(None);
        }
        crate::rebuild_incremental::reconcile_observed_journals(
            &self.config,
            &self.executor,
            &self.control,
            &self.store,
            mode,
            paths,
        )
    }

    fn compare_staged_projection(
        &self,
        staged: crate::rebuild::StagedProjection,
    ) -> Result<(crate::rebuild::StagedProjection, Option<RebuildResult>), LomoError> {
        let rebuilt_layout = self.with_control(ControlStore::workspace_layout_rebuild_pending)?;
        let reconciled = if rebuilt_layout {
            None
        } else {
            match self.store.read(|store| staged.try_reconcile(store)) {
                Ok(reconciled) => reconciled,
                Err(error) => return Err(staged.abort_after(error)),
            }
        };
        Ok((staged, reconciled))
    }

    fn record_mount(&self, result: RebuildResult) -> Result<RebuildResult, LomoError> {
        if let Some(binding) = &self.presentation_binding {
            self.store
                .read(|store| store.bind_presentation_workspace(binding))?;
        }
        *self
            .mount
            .lock()
            .map_err(|error| storage("store_lock_poisoned", error.to_string()))? =
            Some(result.clone());
        Ok(result)
    }

    pub(crate) fn load_active_memo_for_mutation(
        &self,
        held: &crate::write_behind::Exclusive<'_>,
        memo_id: &MemoId,
    ) -> Result<(MemoSnapshot, RelativeWorkspacePath, LoadedDocument), LomoError> {
        self.recover_pending(held)?;
        let current = self.current_memo(memo_id)?;
        let path = RelativeWorkspacePath::parse(&current.summary.source_path)?;
        let loaded = self.load_active_document(memo_id, path.clone())?;
        Ok((current, path, loaded))
    }

    pub(crate) fn load_active_document(
        &self,
        id: &MemoId,
        path: RelativeWorkspacePath,
    ) -> Result<LoadedDocument, LomoError> {
        self.ensure_legacy_state_for_memo(id)?;
        LoadedDocument::load(&self.io(), &self.control, path, DocumentRead::ActiveMemo)
    }

    pub(crate) fn current_memo(&self, id: &MemoId) -> Result<MemoSnapshot, LomoError> {
        self.get_memo(id)?
            .ok_or_else(|| validation("memo_not_found", "memo has no active projection"))
    }

    pub(crate) fn check_baseline(
        &self,
        document: &LoadedDocument,
        operation_id: &OperationId,
        expected: &str,
        draft: &str,
    ) -> Result<(), LomoError> {
        if let Err(error) = document.check_baseline(expected) {
            self.draft_store.save_conflict_evidence(
                &ConflictEvidence {
                    operation_id: operation_id.clone(),
                    path: document.path.clone(),
                    baseline_fingerprint: expected.to_owned(),
                    disk_fingerprint: document.fingerprint().to_owned(),
                    draft_content: draft.to_owned(),
                    recorded_at_ms: epoch_millis()?,
                },
                document
                    .original
                    .as_ref()
                    .map(|snapshot| snapshot.bytes.as_slice()),
            )?;
            return Err(error);
        }
        Ok(())
    }

    /// Retires CAS baseline blobs no live fingerprint can cite: the keep-set is retained
    /// conflict evidence ∪ committed `memo` fingerprints (trashed identities carry theirs on
    /// the same `memo` row). Runs once per open after the projection mounts so the criterion
    /// is never a stale snapshot.
    fn evict_stale_baselines(&self) -> Result<(), LomoError> {
        let mut keep = self.draft_store.referenced_fingerprints()?;
        keep.extend(self.store.read(Store::live_document_fingerprints)?);
        crate::private_io::evict_unreferenced_baselines(
            &lomo_workspace::SessionStateLayout::for_state_dir(&self.config.state_dir).baselines,
            &keep,
        )?;
        Ok(())
    }

    pub(crate) fn io(&self) -> WorkspaceIo<'_> {
        WorkspaceIo::committed(&self.config, &self.executor, &self.write_behind)
    }

    pub(crate) fn with_reader<R>(
        &self,
        read: impl FnOnce(&StoreReader) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        self.read_from_pool(&self.readers, read)
    }

    pub(crate) fn with_query_reader<R>(
        &self,
        query: &MemoQuery,
        read: impl FnOnce(&StoreReader) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        if query.has_search_text() {
            self.with_search_reader(read)
        } else {
            self.with_reader(read)
        }
    }

    pub(crate) fn with_search_reader<R>(
        &self,
        read: impl FnOnce(&StoreReader) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        let result = self.read_from_pool(&self.search_readers, read)?;
        self.maybe_compact_search_changelog()?;
        Ok(result)
    }

    fn read_from_pool<R>(
        &self,
        pool: &StoreReaderPool,
        read: impl FnOnce(&StoreReader) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        let _admission = self
            .read_gate
            .try_read()
            .map_err(|error| storage("projection_read_unavailable", error.to_string()))?;
        let lease = pool.checkout()?;
        read(lease.reader()?)
    }

    /// Maintenance checks have their own connection, independent of query and search leases.
    pub(crate) fn with_standalone_reader<R>(
        &self,
        read: impl FnOnce(&StoreReader) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        let _admission = self
            .read_gate
            .try_read()
            .map_err(|error| storage("projection_read_unavailable", error.to_string()))?;
        let reader = StoreReader::open(&self.config.cache_dir)?;
        read(&reader)
    }

    pub(crate) fn with_control<R>(
        &self,
        read: impl FnOnce(&ControlStore) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        let guard = self
            .control
            .lock()
            .map_err(|error| storage("control_lock_poisoned", error.to_string()))?;
        let result = read(&guard);
        drop(guard);
        result
    }

    pub(crate) fn with_control_mut<R>(
        &self,
        write: impl FnOnce(&mut ControlStore) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        let mut guard = self
            .control
            .lock()
            .map_err(|error| storage("control_lock_poisoned", error.to_string()))?;
        let result = write(&mut guard);
        drop(guard);
        result
    }
}

/// Maximum preview render items processed per batched session call.
pub const MAX_PREVIEW_RENDER_BATCH_SIZE: usize = 8;

/// Request to render one memo's stored `body_preview` only if `expected_content_revision` still matches.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct MemoPreviewRenderRequest {
    pub memo_id: String,
    pub expected_content_revision: u64,
}

/// Outcome of rendering one requested preview item, preserving caller request order.
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum MemoPreviewRenderOutcome {
    Rendered {
        memo_id: String,
        content_revision: u64,
        source_byte_length: u64,
        document: lomo_workspace::RenderDocumentV1,
    },
    RevisionMismatch {
        memo_id: String,
        actual_content_revision: u64,
    },
    NotFound {
        memo_id: String,
    },
}

/// A create the engine admitted: identity minted and pending row published, no workspace I/O
/// performed yet. Exactly one of [`Self::commit`] or drop settles it.
pub struct AcceptedCreate<'session> {
    session: &'session WorkspaceSession,
    state: AcceptedState<'session>,
}

enum AcceptedState<'session> {
    Replayed(CreateMemoResult),
    Pending(Box<PendingCreate<'session>>),
    Settled,
}

struct PendingCreate<'session> {
    _lock: crate::write_behind::Exclusive<'session>,
    publication: lomo_store::SafProjectionCommitResult,
    plan: CreatePlan,
}

/// Inputs frozen at acceptance; the commit derives every durable byte from them.
struct CreatePlan {
    request: CreateMemoRequest,
    digest: String,
    path: RelativeWorkspacePath,
    time_part: String,
    chronology: i64,
    now: i64,
    memo_id: MemoId,
}

/// A create whose durable commit failed after acceptance.
///
/// `withdrawal` is the outcome of removing its pending row: the removal publication, `None` when
/// the row was already gone, or the projection failure that left it until the next open sweeps it.
#[derive(Debug)]
pub struct WithdrawnCreate {
    pub error: LomoError,
    pub withdrawal: Result<Option<lomo_store::SafMemoPublication>, LomoError>,
}

impl WithdrawnCreate {
    /// The failure a caller must act on: a projection fault that left the pending row visible
    /// outranks the commit failure it was cleaning up after.
    #[must_use]
    pub fn into_error(self) -> LomoError {
        match self.withdrawal {
            Ok(_) => self.error,
            Err(withdrawal_error) => withdrawal_error,
        }
    }
}

impl AcceptedCreate<'_> {
    /// The projection publication that made the accepted memo visible: the pending row's clock,
    /// or the committed receipt for a replayed operation.
    #[must_use]
    pub fn publication(&self) -> &lomo_store::SafProjectionCommitResult {
        match &self.state {
            AcceptedState::Replayed(result) => &result.commit_result,
            AcceptedState::Pending(pending) => &pending.publication,
            AcceptedState::Settled => unreachable!("a settled acceptance is consumed"),
        }
    }

    /// Runs the durable transaction and upgrades the pending row in place.
    ///
    /// # Errors
    /// The commit failure together with the publication that withdrew the pending row.
    pub fn commit(mut self) -> Result<CreateMemoResult, Box<WithdrawnCreate>> {
        match std::mem::replace(&mut self.state, AcceptedState::Settled) {
            AcceptedState::Replayed(result) => Ok(result),
            AcceptedState::Pending(pending) => {
                let PendingCreate {
                    _lock: lock,
                    publication,
                    plan,
                } = *pending;
                let outcome = self.session.commit_create(&lock, plan).map_err(|error| {
                    Box::new(WithdrawnCreate {
                        error,
                        withdrawal: self.session.withdraw_pending_create(&publication),
                    })
                });
                drop(lock);
                outcome
            }
            AcceptedState::Settled => unreachable!("a settled acceptance is consumed"),
        }
    }
}

impl Drop for AcceptedCreate<'_> {
    fn drop(&mut self) {
        if let AcceptedState::Pending(pending) =
            std::mem::replace(&mut self.state, AcceptedState::Settled)
        {
            // An abandoned acceptance has no caller to report to; a row this withdrawal cannot
            // remove is swept by the next projection open, the same path a crash takes.
            drop(self.session.withdraw_pending_create(&pending.publication));
        }
    }
}

impl WorkspaceSession {
    fn withdraw_pending_create(
        &self,
        publication: &lomo_store::SafProjectionCommitResult,
    ) -> Result<Option<lomo_store::SafMemoPublication>, LomoError> {
        self.store.write(|store| {
            store.rollback_saf_memo_create(&publication.operation_id, &publication.memo_id)
        })
    }
}

fn pin_mutation(
    operation_id: String,
    id: &MemoId,
    pinned: bool,
    revision: u64,
    fingerprint: &str,
) -> SafProjectionMutation {
    SafProjectionMutation {
        operation_id,
        kind: if pinned {
            SafProjectionMutationKind::Pin
        } else {
            SafProjectionMutationKind::Unpin
        },
        memo_id: id.as_str().to_owned(),
        expected_revision: revision,
        expected_fingerprint: Some(fingerprint.to_owned()),
        projection: None,
        trashed_at_ms: None,
        batch_targets: Vec::new(),
    }
}

pub fn update_result(receipt: lomo_store::SafProjectionCommitResult) -> UpdateMemoResult {
    UpdateMemoResult {
        file_fingerprint: receipt.file_fingerprint.clone(),
        event_sequence: receipt.event_sequence,
        commit_result: receipt,
    }
}

fn delete_result(receipt: lomo_store::SafProjectionCommitResult) -> DeleteMemoResult {
    DeleteMemoResult {
        file_fingerprint: receipt.file_fingerprint.clone(),
        event_sequence: receipt.event_sequence,
        commit_result: receipt,
    }
}

fn load_or_create_device_id(path: &std::path::Path) -> Result<String, LomoError> {
    if let Some(bytes) = read_optional(path)? {
        let value = String::from_utf8(bytes)
            .map_err(|error| validation("invalid_device_identity", error.to_string()))?;
        lomo_core::CapabilityToken::parse(&value)?;
        return Ok(value);
    }
    let value = generate_device_id()?;
    write_atomic(path, value.as_bytes())?;
    Ok(value)
}

fn stat_sync_file(
    io: &WorkspaceIo<'_>,
    path: &RelativeWorkspacePath,
    listed: &lomo_core::DocumentMetadata,
) -> Result<lomo_core::Sha256Digest, LomoError> {
    let changed = || {
        crate::error::conflict(
            "sync_source_listing_changed",
            "a workspace file changed during sync observation",
        )
    };
    let hashed = io.stat(path)?.ok_or_else(changed)?;
    let verified = io.inspect(path)?.ok_or_else(changed)?;
    if listed.evidence() != verified.evidence()
        || listed.document_handle() != verified.document_handle()
        || hashed.evidence().length() != listed.evidence().length()
    {
        return Err(changed());
    }
    hashed.evidence().verified_digest().cloned().ok_or_else(|| {
        storage(
            "sync_source_digest_unverified",
            "workspace stat returned no verified digest",
        )
    })
}

fn require_new_memo_content(content: &str) -> Result<(), LomoError> {
    if content.trim().is_empty() {
        return Err(crate::error::cancelled(
            "memo_creation_cancelled",
            "empty draft does not create a memo",
        ));
    }
    Ok(())
}
