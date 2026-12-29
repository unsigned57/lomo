use std::collections::{BTreeMap, BTreeSet};
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, Mutex};

use lomo_core::{
    ActionId, DocumentKind, DocumentMetadata, ListingView, LomoError, PageSize, PlatformAction,
    PlatformActionBatch, PlatformActionExecutor, PlatformActionOutput, RelativeWorkspacePath,
    WorkspaceTarget,
};
use lomo_store::{
    ControlStore, RebuildResult, SafProjectionRebuild, ScannedListingRow, ScannedMemoProjection,
    ScannedTrashProjection, Store,
};
use lomo_workspace::{
    MemoIdentityMap, ReminderReference, SourceBytes, WorkspaceRelativePath, decode_trash_record,
    parse_workspace_document, trash_record_relative_path,
};

use lomo_workspace::layout::relative as lomo_rel;

use crate::{
    calendar::memo_chronology,
    config::WorkspaceSessionConfig,
    csprng::{generate_hex_token, mint_memo_id},
    error::{corruption, storage},
    types::is_attachment_namespace,
    workspace_io::{FileSnapshot, MAX_WORKSPACE_READ_BATCH, WorkspaceIo, deadline},
};

/// Completed staging scan awaiting certification or atomic publication.
pub(crate) struct StagedProjection {
    build: SafProjectionRebuild,
}

impl StagedProjection {
    pub(crate) fn try_reconcile(&self, store: &Store) -> Result<Option<RebuildResult>, LomoError> {
        self.build.reconcile_live(store)
    }

    pub(crate) fn discard(self) -> Result<Vec<ScannedListingRow>, LomoError> {
        match self.build.listing_snapshot() {
            Ok(listing) => {
                self.build.abort()?;
                Ok(listing)
            }
            Err(error) => Err(self.abort_after(error)),
        }
    }

    pub(crate) fn abort_after(self, error: LomoError) -> LomoError {
        rebuild_abort_error(self.build, error)
    }

    pub(crate) fn prepare_for_replace(
        self,
    ) -> Result<lomo_store::PreparedSafRebuildReplace, LomoError> {
        self.build.prepare_for_replace()
    }
}

fn rebuild_abort_error(build: SafProjectionRebuild, original: LomoError) -> LomoError {
    match build.abort() {
        Ok(()) => original,
        Err(cleanup) => storage(
            "projection_rebuild_abort_failed",
            format!("{original}; {cleanup}"),
        ),
    }
}

/// One workspace enumeration used to admit a projection reconcile or skip.
///
/// Incomplete pages never become `Complete` with an empty listing. `ContentDigest::Unknown`
/// means the platform did not hash bytes. A verified SHA-256 of an empty file is a real digest.
#[derive(Clone, Debug)]
pub(crate) struct ScanEvidence {
    enumeration: ScanEnumeration,
    listing: Vec<DocumentMetadata>,
    skipped_sync_subtrees: u64,
}

#[derive(Clone, Debug)]
enum ScanEnumeration {
    Complete,
    Incomplete(LomoError),
}

impl ScanEvidence {
    const fn complete(listing: Vec<DocumentMetadata>, skipped_sync_subtrees: u64) -> Self {
        Self {
            enumeration: ScanEnumeration::Complete,
            listing,
            skipped_sync_subtrees,
        }
    }

    const fn incomplete(
        error: LomoError,
        listing: Vec<DocumentMetadata>,
        skipped_sync_subtrees: u64,
    ) -> Self {
        Self {
            enumeration: ScanEnumeration::Incomplete(error),
            listing,
            skipped_sync_subtrees,
        }
    }

    /// `.lomo/sync` subtrees the enumeration excluded — the sync carrier is never
    /// reconciled as workspace content.
    pub(crate) const fn skipped_sync_subtrees(&self) -> u64 {
        self.skipped_sync_subtrees
    }

    /// Listing admitted for reconcile, materialize, or digest persist.
    ///
    /// # Errors
    /// Incomplete enumeration cannot certify an empty or partial directory.
    pub(crate) fn admitted_listing(&self) -> Result<&[DocumentMetadata], LomoError> {
        match &self.enumeration {
            ScanEnumeration::Complete => Ok(&self.listing),
            ScanEnumeration::Incomplete(error) => Err(error.clone()),
        }
    }

    /// Listing-evidence digest of a complete enumeration, or `None` when it is incomplete.
    ///
    /// The digest covers each file's listing fingerprint — a verified content digest on
    /// hashing platforms or a metadata change token on stat-only listings — so it is cheap
    /// on every platform while still flipping on any content-bearing change.
    #[must_use]
    pub(crate) fn listing_digest(&self) -> Option<String> {
        match &self.enumeration {
            ScanEnumeration::Incomplete(_) => None,
            ScanEnumeration::Complete => Some(listing_evidence_digest(&self.listing)),
        }
    }
}

/// Rebuilds the entire SQLite query projection from Markdown and `control.db` physical facts.
///
/// # Errors
/// Returns `Storage` or `Corruption` error if scanning or SQLite indexing fails.
pub fn rebuild_projection(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
) -> Result<RebuildResult, LomoError> {
    let mut control = ControlStore::open(&config.state_dir)?;
    control.import_legacy_lomo_dir(&config.state_dir.join(lomo_workspace::LOMO_DIR_NAME), 256)?;
    let io = WorkspaceIo::physical(config, executor);
    control.import_workspace_legacy_records(
        &crate::legacy_migration::WorkspaceLegacyRecords(&io),
        &AtomicBool::new(false),
    )?;
    let control = Mutex::new(control);
    let evidence = list_workspace_listing(config, executor)?;
    stage_projection_from_listing(config, executor, &control, evidence.admitted_listing()?)?
        .prepare_for_replace()?
        .commit_replace()
}

/// Lists workspace files with platform evidence. Content digests are present on Direct listings.
///
/// # Errors
/// Propagates listing I/O and protocol failures that are not an incomplete page.
pub(crate) fn list_workspace_listing(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
) -> Result<ScanEvidence, LomoError> {
    list_recursive(config, executor)
}

/// The (path, listing fingerprint) map one enumeration produces — the same view
/// `file_listing` rows, the workspace-listing digest, and the incremental differ all compare.
pub(crate) fn listing_token_map(listing: &[DocumentMetadata]) -> BTreeMap<String, String> {
    listing_tokens(listing)
        .map(|(path, token)| (path.to_owned(), token.to_owned()))
        .collect()
}

fn listing_tokens(listing: &[DocumentMetadata]) -> impl Iterator<Item = (&str, &str)> {
    listing
        .iter()
        .filter_map(|item| match (item.kind(), item.target()) {
            (DocumentKind::File, WorkspaceTarget::Relative(path)) => {
                Some((path.as_str(), item.evidence().fingerprint()))
            }
            _ => None,
        })
}

/// Aggregate digest over every listed file's evidence fingerprint.
#[must_use]
pub(crate) fn listing_evidence_digest(listing: &[DocumentMetadata]) -> String {
    let tokens: BTreeMap<_, _> = listing_tokens(listing).collect();
    lomo_store::directory_listing_digest(tokens)
}

const PROJECTION_PAGE_SIZE: usize = 256;

/// Scans workspace facts into a temporary projection while the live store remains readable.
pub(crate) fn stage_projection_from_listing(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    control: &Mutex<ControlStore>,
    listing: &[DocumentMetadata],
) -> Result<StagedProjection, LomoError> {
    let mut build = SafProjectionRebuild::begin(&config.cache_dir)?;
    match stage_workspace_facts(config, executor, control, listing, &mut build) {
        Ok(()) => Ok(StagedProjection { build }),
        Err(error) => Err(rebuild_abort_error(build, error)),
    }
}

fn with_control<R>(
    control: &Mutex<ControlStore>,
    f: impl FnOnce(&ControlStore) -> Result<R, LomoError>,
) -> Result<R, LomoError> {
    let guard = control
        .lock()
        .map_err(|error| storage("control_lock_poisoned", error.to_string()))?;
    let result = f(&guard);
    drop(guard);
    result
}

fn with_control_mut<R>(
    control: &Mutex<ControlStore>,
    f: impl FnOnce(&mut ControlStore) -> Result<R, LomoError>,
) -> Result<R, LomoError> {
    let mut guard = control
        .lock()
        .map_err(|error| storage("control_lock_poisoned", error.to_string()))?;
    let result = f(&mut guard);
    drop(guard);
    result
}

fn stage_workspace_facts(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    control: &Mutex<ControlStore>,
    listing: &[DocumentMetadata],
    build: &mut SafProjectionRebuild,
) -> Result<(), LomoError> {
    let all_files = listing_file_paths(listing);

    let mut markdown_files = Vec::new();
    let mut trash_files = Vec::new();

    for path in all_files {
        let path_str = path.as_str();
        if path_str.starts_with(lomo_rel::TRASH_PREFIX) && has_extension(path_str, "md") {
            trash_files.push(path);
        } else if has_extension(path_str, "md") && !path_str.starts_with(lomo_rel::ROOT_PREFIX) {
            markdown_files.push(path);
        }
    }

    let mut memo_page = Vec::with_capacity(PROJECTION_PAGE_SIZE);
    scan_markdown_files(config, executor, control, &markdown_files, |_, scanned| {
        for memo in scanned.memos {
            memo_page.push(memo);
            if memo_page.len() == PROJECTION_PAGE_SIZE {
                build.append_page(&memo_page)?;
                memo_page.clear();
            }
        }
        Ok(())
    })?;
    if !memo_page.is_empty() {
        build.append_page(&memo_page)?;
    }
    drop(memo_page);

    let purged_ids = with_control(control, ControlStore::list_purged_ids)?;
    stage_trash_files(config, executor, &trash_files, &purged_ids, build)?;
    with_control(control, |ctrl| {
        ctrl.stream_history_for_projection(PROJECTION_PAGE_SIZE, |chunk| {
            build.append_history_page(chunk)
        })
    })?;
    with_control(control, |ctrl| {
        ctrl.visit_pin_states(|memo_id, pinned_at| build.attest_pin(&memo_id, pinned_at))
    })?;
    build.project_attested_pins()?;
    let mut listing_page = Vec::with_capacity(PROJECTION_PAGE_SIZE);
    for (path, digest) in listing_tokens(listing) {
        listing_page.push(ScannedListingRow {
            path: path.to_owned(),
            digest: digest.to_owned(),
        });
        if listing_page.len() == PROJECTION_PAGE_SIZE {
            build.append_listing_page(&listing_page)?;
            listing_page.clear();
        }
    }
    if !listing_page.is_empty() {
        build.append_listing_page(&listing_page)?;
    }
    let purged_page: Vec<_> = purged_ids.iter().cloned().collect();
    for chunk in purged_page.chunks(PROJECTION_PAGE_SIZE) {
        build.append_purged_page(chunk)?;
    }
    Ok(())
}

/// Parse in parallel, then commit the bounded batch before admitting any projection rows.
pub(crate) fn scan_markdown_files(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    control: &Mutex<ControlStore>,
    markdown_files: &[RelativeWorkspacePath],
    mut admit: impl FnMut(&[RelativeWorkspacePath], ScannedBatch) -> Result<(), LomoError>,
) -> Result<(), LomoError> {
    let io = WorkspaceIo::physical(config, executor);
    for chunk in markdown_files.chunks(MAX_WORKSPACE_READ_BATCH) {
        let snapshots = io.require_batch(chunk)?;
        let scanned = scan_batch(chunk.iter().zip(snapshots).collect(), |(path, snapshot)| {
            scan_document(&io, control, path, snapshot)
        })?;
        let mut changed_maps = Vec::new();
        let mut memos = Vec::new();
        for (changed_map, document_memos) in scanned {
            changed_maps.extend(changed_map);
            memos.extend(document_memos);
        }
        let updated_at_ms = crate::workspace_io::epoch_millis()?;
        let initial_history = with_control_mut(control, |ctrl| {
            ctrl.commit_scan_batch(&changed_maps, &memos, updated_at_ms)
        })?;
        admit(
            chunk,
            ScannedBatch {
                memos,
                initial_history,
            },
        )?;
    }
    Ok(())
}

/// Join every bounded worker, including after failure, before admitting any batch facts.
fn scan_batch<T: Send, R: Send>(
    items: Vec<T>,
    scan: impl Fn(T) -> Result<R, LomoError> + Sync,
) -> Result<Vec<R>, LomoError> {
    if items.len() <= 1 {
        return items.into_iter().map(scan).collect();
    }
    let count = items.len();
    let worker_count = std::thread::available_parallelism()
        .map_or(1, |cpus| (cpus.get() / 2).max(1))
        .clamp(1, count.min(4));
    let jobs = Mutex::new(items.into_iter().enumerate());
    let workers = std::thread::scope(|scope| {
        let scan = &scan;
        let jobs = &jobs;
        let mut handles = Vec::with_capacity(worker_count);
        for _ in 0..worker_count {
            let handle = std::thread::Builder::new()
                .name("lomo-scan".to_owned())
                .spawn_scoped(scope, move || {
                    // Linux nice values are per thread. Do not change a shared Kotlin executor
                    // or lower the priority of the whole process on other Unix platforms.
                    #[cfg(any(target_os = "linux", target_os = "android"))]
                    if let Err(error) = rustix::process::nice(5) {
                        use std::io::Write as _;
                        // This scheduling hint has no bearing on the validity of a document.
                        let _logged = writeln!(
                            std::io::stderr(),
                            "lomo: scan worker priority unchanged: {error}"
                        );
                    }
                    let mut completed = Vec::with_capacity(count.div_ceil(worker_count));
                    loop {
                        let job = jobs
                            .lock()
                            .map_err(|error| {
                                storage("document_scan_queue_poisoned", error.to_string())
                            })?
                            .next();
                        let Some((index, item)) = job else {
                            break;
                        };
                        completed.push((index, scan(item)));
                    }
                    Ok::<_, LomoError>(completed)
                });
            handles.push(handle);
        }
        // Observe every spawn and join result before returning the first failure. The
        // per-worker batches retain ordering indices, with no mutex per input or result.
        handles
            .into_iter()
            .map(|handle| {
                let worker = handle
                    .map_err(|error| storage("document_scan_spawn_failed", error.to_string()))?;
                worker.join().map_err(|panic| {
                    storage("document_scan_panicked", format!("scan worker: {panic:?}"))
                })?
            })
            .collect::<Vec<_>>()
    });
    let mut outputs: Vec<_> = (0..count).map(|_| None).collect();
    for worker in workers {
        for (index, result) in worker? {
            let slot = outputs
                .get_mut(index)
                .ok_or_else(|| corruption("document_scan_index", "unexpected document index"))?;
            *slot = Some(result);
        }
    }
    outputs
        .into_iter()
        .map(|outcome| {
            outcome.ok_or_else(|| {
                storage(
                    "document_scan_missing_result",
                    "scan worker produced no output",
                )
            })?
        })
        .collect()
}

pub(crate) struct ScannedBatch {
    pub(crate) memos: Vec<ScannedMemoProjection>,
    pub(crate) initial_history: Vec<lomo_store::ScannedHistoryProjection>,
}

fn scan_document(
    io: &WorkspaceIo<'_>,
    control: &Mutex<ControlStore>,
    md_path: &RelativeWorkspacePath,
    snapshot: FileSnapshot,
) -> Result<(Option<MemoIdentityMap>, Vec<ScannedMemoProjection>), LomoError> {
    let config = io.config;
    let source = SourceBytes::try_from_bytes(snapshot.bytes)?;
    let stem = crate::document_plan::filename_stem(md_path)?;
    let document = parse_workspace_document(&source, stem)?;
    let chronologies = document
        .memos()
        .iter()
        .map(|memo| memo_chronology(stem, memo.time_part(), &config.time_zone))
        .collect::<Result<Vec<_>, _>>()?;
    let path = WorkspaceRelativePath::parse(md_path.as_str())?;
    let (identity_map, changed) = reconcile_identity(io, control, &path, &document)?;
    let mut memos = Vec::with_capacity(identity_map.bindings().len());
    for binding in identity_map.bindings() {
        let memo = binding
            .locator()
            .resolve(config.root_id, &path, &document)?;
        let chronology = *chronologies
            .get(binding.locator().block_index() as usize)
            .ok_or_else(|| {
                corruption(
                    "memo_chronology_missing",
                    "validated block chronology is absent",
                )
            })?;
        memos.push(ScannedMemoProjection {
            memo_id: binding.memo_id().as_str().to_owned(),
            source_path: md_path.as_str().to_owned(),
            time_part: memo.time_part().to_owned(),
            file_fingerprint: source.fingerprint().as_str().to_owned(),
            chronology_epoch_ms: chronology,
            body: memo.content().to_owned(),
            tags: memo.tags().to_vec(),
            attachment_paths: memo.attachments().to_vec(),
            has_todo: memo.has_todo(),
            has_url: memo.has_url(),
            reminders: memo
                .reminders()
                .iter()
                .map(ReminderReference::from)
                .collect(),
        });
    }
    Ok((changed.then_some(identity_map), memos))
}

fn reconcile_identity(
    io: &WorkspaceIo<'_>,
    control: &Mutex<ControlStore>,
    path: &WorkspaceRelativePath,
    document: &lomo_workspace::WorkspaceDocument,
) -> Result<(MemoIdentityMap, bool), LomoError> {
    let operation = lomo_core::OperationId::parse(&format!("scan-{}", generate_hex_token(16)?))?;
    let existing = with_control(control, |ctrl| {
        ctrl.get_identity_map_for_path(io.config.root_id, path.as_str())
    })?;
    let mut map = if let Some(prev) = &existing {
        prev.reconcile_external(operation, document)?
    } else {
        let ids = document
            .memos()
            .iter()
            .map(|_| mint_memo_id())
            .collect::<Result<Vec<_>, _>>()?;
        MemoIdentityMap::initialize(operation, io.config.root_id, path.clone(), document, ids)?
    };
    if !map.conflicts().is_empty() {
        map = map.detach_conflicts(lomo_core::OperationId::parse(&format!(
            "detach-{}",
            generate_hex_token(16)?
        ))?)?;
    }
    if !map.unbound().is_empty() {
        let ids = map
            .unbound()
            .iter()
            .map(|_| mint_memo_id())
            .collect::<Result<Vec<_>, _>>()?;
        map = map.assign_discovered(
            lomo_core::OperationId::parse(&format!("discover-{}", generate_hex_token(16)?))?,
            document,
            ids,
        )?;
    }
    let changed = existing.as_ref() != Some(&map);
    Ok((map, changed))
}

/// Decodes one trash record and proves the file sits at its canonical source-labelled identity path.
///
/// Shared by the full scan and the path-scoped reconcile so both admit exactly the same
/// durable facts. `ScannedTrashProjection::from_record` is the single record→projection
/// construction: attachment evidence derives from the recoverable body — the declared
/// `attachments` payload is never proof — and a body that cannot render fails closed.
pub(crate) fn decode_trash_projection(
    bytes: &[u8],
    trash_path: &str,
) -> Result<ScannedTrashProjection, LomoError> {
    let trash = decode_trash_record(bytes)?;
    let expected = trash_record_relative_path(&trash.memo_id, &trash.source_path)?;
    if trash_path != expected.as_str() {
        return Err(corruption(
            "trash_record_path_mismatch",
            "durable trash record is not stored at its canonical source-labelled path",
        ));
    }
    ScannedTrashProjection::from_record(&trash)
}

fn stage_trash_files(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    trash_files: &[RelativeWorkspacePath],
    purged_ids: &BTreeSet<String>,
    build: &mut SafProjectionRebuild,
) -> Result<(), LomoError> {
    let mut page = Vec::with_capacity(PROJECTION_PAGE_SIZE);
    for trash_path in trash_files {
        let bytes = read_workspace_file(config, executor, trash_path)?;
        let trash = decode_trash_projection(&bytes, trash_path.as_str())?;
        if !purged_ids.contains(&trash.memo.memo_id) {
            page.push(trash);
            if page.len() == PROJECTION_PAGE_SIZE {
                build.append_trash_page(&page)?;
                page.clear();
            }
        }
    }
    if !page.is_empty() {
        build.append_trash_page(&page)?;
    }
    Ok(())
}

fn listing_file_paths(listing: &[DocumentMetadata]) -> Vec<RelativeWorkspacePath> {
    listing
        .iter()
        .filter_map(|item| {
            if item.kind() != DocumentKind::File {
                return None;
            }
            match item.target() {
                WorkspaceTarget::Relative(path) => Some(path.clone()),
                WorkspaceTarget::Root => None,
            }
        })
        .collect()
}

/// Page size for workspace scans — the largest page the platform contract admits, so a directory
/// re-queried per page (SAF) enumerates in one round trip where smaller pages would chain.
const WORKSPACE_SCAN_PAGE_SIZE: u32 = 512;

/// Independent listing chains the engine joins into one platform batch — the same bound the
/// engine's parallel read lane enforces, so a wider batch would only queue serially while a
/// narrower one wastes provider round trips.
const LISTING_BATCH_WIDTH: usize = 8;

/// One fully-paged listing for a single target.
pub(crate) enum ListingPage {
    /// Every item under the target.
    Items(Vec<DocumentMetadata>),
    /// The platform rejected the listing mid-enumeration; partial rows are not evidence.
    Rejected(LomoError),
}

/// One open cursor chain over a listing target. A chain only ever continues through the cursor
/// the provider issued for its previous page — never a guessed offset — so chains over
/// independent directories can share a batch without breaking provider cursor semantics.
struct ListingChain<Tag> {
    /// Caller-chosen correlation returned with the settled page (`list_targets_pages` uses the
    /// target index; the recursive walk distinguishes the trash root).
    tag: Tag,
    target: WorkspaceTarget,
    view: ListingView,
    cursor: Option<String>,
    items: Vec<DocumentMetadata>,
}

impl<Tag> ListingChain<Tag> {
    const fn new(tag: Tag, target: WorkspaceTarget, view: ListingView) -> Self {
        Self {
            tag,
            target,
            view,
            cursor: None,
            items: Vec::new(),
        }
    }

    fn next_action(&self, config: &WorkspaceSessionConfig) -> Result<PlatformAction, LomoError> {
        let action_id = ActionId::parse(&format!("list-{}", generate_hex_token(8)?))?;
        let page_size = PageSize::new(WORKSPACE_SCAN_PAGE_SIZE)?;
        Ok(PlatformAction::list_directory(
            action_id,
            config.capability.clone(),
            self.target.clone(),
            self.cursor.clone(),
            page_size,
            self.view,
        ))
    }
}

/// Executes one platform batch that advances every open `chains` entry by one listing page.
///
/// Settled chains — cursor proven complete, action rejected, or page slot unwitnessed by a
/// truncated result prefix — are returned as `(tag, ListingPage)` pairs in `chains` order; the
/// rest stay open in `chains` for the next round. Per-page results stay aligned with the chain
/// that requested them, so parallel chains can never cross-attribute rows.
fn page_round<Tag>(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    chains: &mut Vec<ListingChain<Tag>>,
) -> Result<Vec<(Tag, ListingPage)>, LomoError> {
    debug_assert!(!chains.is_empty());
    let actions = chains
        .iter()
        .map(|chain| chain.next_action(config))
        .collect::<Result<Vec<_>, _>>()?;
    let job_id = lomo_core::JobId::parse(&format!("job-list-{}", generate_hex_token(8)?))?;
    let batch_id = lomo_core::BatchId::parse(&format!("batch-list-{}", generate_hex_token(8)?))?;
    let batch = PlatformActionBatch::new(job_id, batch_id, 1, deadline()?, actions)?;
    let result = executor.execute(&batch)?;
    result.validate_against(&batch)?;
    let results = result.action_results();

    let mut settled = Vec::new();
    let mut kept = Vec::with_capacity(chains.len());
    for (index, mut chain) in chains.drain(..).enumerate() {
        match results.get(index).map(lomo_core::ActionResult::outcome) {
            Some(
                lomo_core::ActionOutcome::Applied(PlatformActionOutput::Listed { page })
                | lomo_core::ActionOutcome::AlreadySatisfied(PlatformActionOutput::Listed { page }),
            ) => {
                chain.items.extend(page.items().iter().cloned());
                chain.cursor = page.next_cursor().map(|c| c.as_str().to_owned());
                if chain.cursor.is_some() {
                    kept.push(chain);
                } else {
                    settled.push((chain.tag, ListingPage::Items(chain.items)));
                }
            }
            Some(lomo_core::ActionOutcome::Failed(error)) => {
                settled.push((chain.tag, ListingPage::Rejected(error.clone())));
            }
            Some(
                lomo_core::ActionOutcome::Applied(_)
                | lomo_core::ActionOutcome::AlreadySatisfied(_),
            ) => {
                return Err(corruption("invalid_list_output", "expected Listed output"));
            }
            None => {
                settled.push((
                    chain.tag,
                    ListingPage::Rejected(storage(
                        "list_batch_truncated",
                        "provider ended the listing batch without a result for every requested page",
                    )),
                ));
            }
        }
    }
    *chains = kept;
    Ok(settled)
}

/// Pages every `targets` chain to completion, batching independent cursor chains up to
/// [`LISTING_BATCH_WIDTH`] wide. The returned vector preserves `targets` order; each entry is the
/// terminal page for that target only — a rejected chain never contaminates its neighbors.
fn list_targets_pages(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    targets: &[WorkspaceTarget],
    view: ListingView,
) -> Result<Vec<ListingPage>, LomoError> {
    let mut settled: Vec<Option<ListingPage>> = targets.iter().map(|_| None).collect();
    let mut seeds: Vec<usize> = (0..targets.len()).collect();
    let mut chains = Vec::new();
    loop {
        while chains.len() < LISTING_BATCH_WIDTH {
            let Some(index) = seeds.pop() else {
                break;
            };
            let Some(target) = targets.get(index) else {
                break;
            };
            chains.push(ListingChain::new(index, target.clone(), view));
        }
        if chains.is_empty() {
            break;
        }
        for (tag, page) in page_round(config, executor, &mut chains)? {
            if let Some(slot) = settled.get_mut(tag) {
                *slot = Some(page);
            }
        }
    }
    Ok(settled
        .into_iter()
        .map(|page| {
            page.unwrap_or_else(|| {
                ListingPage::Rejected(storage(
                    "list_chain_unsettled",
                    "listing chain ended without a settled page",
                ))
            })
        })
        .collect())
}

/// Pages one listing target to completion.
///
/// A `Failed` action outcome becomes [`ListingPage::Rejected`] so the workspace-wide walk can
/// degrade to incomplete evidence while callers that need a certified single directory treat it
/// as an error.
pub(crate) fn list_target_pages(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    target: &WorkspaceTarget,
) -> Result<ListingPage, LomoError> {
    Ok(list_targets_pages(
        config,
        executor,
        std::slice::from_ref(target),
        ListingView::Workspace,
    )?
    .into_iter()
    .next()
    .unwrap_or_else(|| {
        ListingPage::Rejected(storage(
            "list_empty_result",
            "missing action result for list",
        ))
    }))
}

/// Admits one entry of a completed directory listing: files join the workspace listing,
/// directories queue for their own listing chains, and carrier subtrees (`.git`,
/// `.lomo/local`, `.lomo/sync`) never enter the walk.
fn admit_listing_item(
    item: &DocumentMetadata,
    files: &mut Vec<DocumentMetadata>,
    pending: &mut Vec<WorkspaceTarget>,
    skipped_sync_subtrees: &mut u64,
) {
    if let WorkspaceTarget::Relative(path) = item.target() {
        if outside_projection(path.as_str(), item.kind()) {
            return;
        }
        if is_retired_control_path(path.as_str()) {
            return;
        }
        match path.as_str() {
            lomo_workspace::GIT_ROOT_NAME
            | lomo_rel::ROOT
            | lomo_rel::LOCAL
            | lomo_media::STAGE_DIR_NAME
            | lomo_media::MEDIA_TRASH_DIR_NAME
            | lomo_media::MEDIA_DELETE_INTENT_DIR_NAME => return,
            // The sync control tree is a carrier, not workspace content: it never enters the
            // admitted listing and its churn can never wake a reconcile.
            lomo_rel::SYNC => {
                *skipped_sync_subtrees += 1;
                return;
            }
            _ => {}
        }
    }
    match item.kind() {
        DocumentKind::File => files.push(item.clone()),
        DocumentKind::Directory => pending.push(item.target().clone()),
    }
}

fn is_retired_control_path(path: &str) -> bool {
    path == lomo_rel::HISTORY_PREFIX.trim_end_matches('/')
        || path.starts_with(lomo_rel::HISTORY_PREFIX)
        || path == lomo_rel::STATE_PREFIX.trim_end_matches('/')
        || path.starts_with(lomo_rel::STATE_PREFIX)
        || path == lomo_rel::IDENTITY_V1_PREFIX.trim_end_matches("/v1/")
        || path.starts_with(lomo_rel::IDENTITY_V1_PREFIX)
        || path == lomo_rel::PURGED_PREFIX.trim_end_matches('/')
        || path.starts_with(lomo_rel::PURGED_PREFIX)
}

fn outside_projection(path: &str, kind: DocumentKind) -> bool {
    if is_attachment_namespace(path) {
        return true;
    }
    if kind != DocumentKind::File || !has_extension(path, "md") {
        return false;
    }
    if path.starts_with(lomo_rel::TRASH_PREFIX) {
        return !lomo_workspace::is_trash_record_path(path);
    }
    if path.starts_with(lomo_rel::ROOT_PREFIX) {
        return false;
    }
    std::path::Path::new(path)
        .file_stem()
        .and_then(std::ffi::OsStr::to_str)
        .is_none_or(|stem| crate::calendar::parse_date_key(stem).is_err())
}

fn list_recursive(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
) -> Result<ScanEvidence, LomoError> {
    let mut files = Vec::new();
    let mut pending = vec![WorkspaceTarget::Root];
    // The private control root is a different capability from the document listing.
    let control = RelativeWorkspacePath::parse(lomo_rel::ROOT)?;
    if WorkspaceIo::physical(config, executor)
        .inspect(&control)?
        .is_some()
    {
        pending.push(WorkspaceTarget::Relative(control));
    }
    let mut skipped_sync_subtrees = 0u64;
    // The walk keeps up to LISTING_BATCH_WIDTH independent cursor chains open: directories the
    // listing discovers are fanned into shared platform batches while each chain still advances
    // strictly through the cursor its own provider page issued. Only independent directories
    // interleave — page order inside one chain is untouched.
    let mut chains = Vec::new();
    loop {
        while chains.len() < LISTING_BATCH_WIDTH {
            match pending.pop() {
                Some(target) => {
                    let trash = matches!(&target, WorkspaceTarget::Relative(path) if path.as_str() == lomo_rel::TRASH_V1);
                    chains.push(ListingChain::new(trash, target, ListingView::Notes));
                }
                None => break,
            }
        }
        if chains.is_empty() {
            break;
        }
        for (trash_root, page) in page_round(config, executor, &mut chains)? {
            match page {
                ListingPage::Items(mut items) => {
                    if trash_root && normalize_plain_trash(config, executor, &items)? {
                        let trash = WorkspaceTarget::Relative(RelativeWorkspacePath::parse(
                            lomo_rel::TRASH_V1,
                        )?);
                        items = match list_target_pages(config, executor, &trash)? {
                            ListingPage::Items(updated) => updated,
                            ListingPage::Rejected(error) => return Err(error),
                        };
                    }
                    for item in &items {
                        admit_listing_item(
                            item,
                            &mut files,
                            &mut pending,
                            &mut skipped_sync_subtrees,
                        );
                    }
                }
                ListingPage::Rejected(error) => {
                    return Ok(ScanEvidence::incomplete(
                        error,
                        files,
                        skipped_sync_subtrees,
                    ));
                }
            }
        }
    }

    Ok(ScanEvidence::complete(files, skipped_sync_subtrees))
}

/// Older `.trash` daily Markdown is still user content. Admit it as individual recoverable
/// documents before scanning, without reading or importing any external `.lomo` records.
fn normalize_plain_trash(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    listing: &[DocumentMetadata],
) -> Result<bool, LomoError> {
    let io = WorkspaceIo::physical(config, executor);
    let mut changed = false;
    for item in listing {
        if item.kind() != DocumentKind::File {
            continue;
        }
        let WorkspaceTarget::Relative(path) = item.target() else {
            return Err(corruption(
                "invalid_trash_path",
                "trash listing contains a root entry",
            ));
        };
        if has_extension(path.as_str(), "md") {
            if lomo_workspace::is_trash_record_path(path.as_str()) {
                // Only the previous bare digest form needs admission. Dated records incur no
                // extra reads here; their facts/path are checked by the ordinary scan.
                if path
                    .as_str()
                    .strip_prefix(lomo_rel::TRASH_PREFIX)
                    .is_some_and(|name| name.len() == 67)
                {
                    normalize_trash_record_name(&io, path)?;
                    changed = true;
                }
            } else if crate::calendar::parse_date_key(crate::document_plan::filename_stem(path)?)
                .is_ok()
            {
                normalize_plain_trash_document(&io, path)?;
                changed = true;
            }
        }
    }
    Ok(changed)
}

fn normalize_trash_record_name(
    io: &WorkspaceIo<'_>,
    path: &RelativeWorkspacePath,
) -> Result<(), LomoError> {
    let source = io.require(path)?;
    let record = decode_trash_record(&source.bytes)?;
    let canonical = trash_record_relative_path(&record.memo_id, &record.source_path)?;
    let digest_name = canonical
        .as_str()
        .rsplit_once('-')
        .ok_or_else(|| {
            corruption(
                "invalid_trash_path",
                "canonical trash name requires an identity suffix",
            )
        })?
        .1;
    if path.as_str() != format!("{}{digest_name}", lomo_rel::TRASH_PREFIX) {
        return Err(corruption(
            "trash_record_path_mismatch",
            "trash filename does not match its recovery identity",
        ));
    }
    let destination = RelativeWorkspacePath::parse(canonical.as_str())?;
    if let Some(existing) = io.read(&destination)? {
        if existing.bytes != source.bytes {
            return Err(crate::error::conflict(
                "trash_admission_conflict",
                "dated trash already contains different recovery facts",
            ));
        }
    } else {
        io.write(&destination, None, &source.bytes)?;
    }
    // Write the complete verified snapshot first; source CAS makes interrupted admission resumable.
    io.delete(path, &source)
}

fn normalize_plain_trash_document(
    io: &WorkspaceIo<'_>,
    path: &RelativeWorkspacePath,
) -> Result<(), LomoError> {
    let mut control = ControlStore::open(&io.config.state_dir)?;
    control.import_legacy_lomo_dir(
        &io.config.state_dir.join(lomo_workspace::LOMO_DIR_NAME),
        256,
    )?;
    let control = Mutex::new(control);
    let source = io.require(path)?;
    let logical = WorkspaceRelativePath::parse(path.as_str())?;
    let document = parse_workspace_document(
        &SourceBytes::try_from_bytes(source.bytes.clone())?,
        crate::document_plan::filename_stem(path)?,
    )?;
    let (identities, changed) = reconcile_identity(io, &control, &logical, &document)?;
    if changed {
        // Trash admission must be resumable before writing its first recovery file.
        let updated_at = crate::workspace_io::epoch_millis()?;
        with_control_mut(&control, |ctrl| {
            ctrl.upsert_identity_map(&identities, updated_at)
        })?;
    }
    let destination = RelativeWorkspacePath::parse(
        path.as_str()
            .strip_prefix(lomo_rel::TRASH_PREFIX)
            .ok_or_else(|| {
                corruption("invalid_trash_path", "daily trash must live under .trash")
            })?,
    )?;
    for binding in identities.bindings() {
        let memo = document
            .memos()
            .get(binding.locator().block_index() as usize)
            .ok_or_else(|| {
                corruption("invalid_trash_binding", "trash identity has no memo block")
            })?;
        let projection = crate::document_plan::project_memo(
            &destination,
            binding.memo_id(),
            document.source().fingerprint().as_str(),
            memo,
            &io.config.time_zone,
        )?;
        // Daily files carry no deletion timestamp. Their first admission is the recorded event;
        // a resumed admission keeps the timestamp of the already-written snapshot.
        let trash = crate::record_plan::trash_snapshot(
            &projection,
            memo.time_part(),
            crate::workspace_io::epoch_millis()?,
        )?;
        admit_plain_trash_snapshot(io, trash)?;
    }
    // Each complete recoverable body is durable first. Source CAS prevents a concurrent edit
    // from being unlinked; a crash resumes with the same private identity map and exact snapshots.
    io.delete(path, &source)
}

fn admit_plain_trash_snapshot(
    io: &WorkspaceIo<'_>,
    mut trash: lomo_workspace::TrashRecordV1,
) -> Result<(), LomoError> {
    let path = RelativeWorkspacePath::parse(
        trash_record_relative_path(&trash.memo_id, &trash.source_path)?.as_str(),
    )?;
    if let Some(previous) = io.read(&path)? {
        let admitted = decode_trash_record(&previous.bytes)?;
        trash.trashed_at_ms = admitted.trashed_at_ms;
        if trash != admitted {
            return Err(crate::error::conflict(
                "trash_admission_conflict",
                "daily trash changed while its recoverable documents were being admitted",
            ));
        }
        return Ok(());
    }
    io.write(&path, None, &lomo_workspace::encode_trash_record(&trash)?)?;
    Ok(())
}

/// Reads a workspace file via platform action and returns its byte contents.
///
/// # Errors
/// Returns `Storage` or `Corruption` error if read fails.
pub fn read_workspace_file(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    path: &RelativeWorkspacePath,
) -> Result<Vec<u8>, LomoError> {
    Ok(WorkspaceIo::physical(config, executor).require(path)?.bytes)
}

pub(crate) fn has_extension(path: &str, ext: &str) -> bool {
    std::path::Path::new(path)
        .extension()
        .is_some_and(|e| e.eq_ignore_ascii_case(ext))
}
