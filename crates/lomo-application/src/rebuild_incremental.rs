//! Path-scoped projection reconcile backed by `control.db` for identity, pins, history, and
//! purge authority.
//!
//! Invariant: reconcile cost is proportional to the changed set, never the library size.

use std::{
    collections::{BTreeMap, BTreeSet},
    sync::{Arc, Mutex},
};

use lomo_core::{
    DocumentKind, DocumentMetadata, LomoError, PlatformActionExecutor, RelativeWorkspacePath,
    WorkspaceTarget,
};
use lomo_store::{
    ControlStore, ProjectionWriter, RebuildResult, ScannedHistoryProjection,
    ScannedIncrementalFacts, ScannedListingRow, ScannedMemoHistoryReplace, ScannedPinProjection,
    ScannedTrashProjection, Store,
};
use lomo_workspace::{MemoId, WorkspaceLayoutMode, trash_record_path_matches_identity};

use crate::{
    config::WorkspaceSessionConfig,
    error::storage,
    rebuild::{decode_trash_projection, has_extension, listing_token_map, scan_markdown_files},
    workspace_io::WorkspaceIo,
};

use lomo_workspace::layout::relative as lomo_rel;

const TRASH_RECORDS: &str = lomo_rel::TRASH_V1_PREFIX;

/// Checks whether `control.db` purges or pin states diverge from the committed projection,
/// validating `memo_state` rows fail-closed along the way.
///
/// # Errors
/// Propagates SQLite, validation, and corruption failures.
pub fn control_state_diverged(
    control: &Mutex<ControlStore>,
    store: &Store,
) -> Result<bool, LomoError> {
    let guard = control
        .lock()
        .map_err(|error| storage("control_lock_poisoned", error.to_string()))?;
    store.control_state_diverged(&guard)
}

/// Reconciles a trustworthy watcher batch consisting solely of existing journal files.
pub fn reconcile_observed_journals(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    control: &Mutex<ControlStore>,
    store_lock: &ProjectionWriter,
    mode: WorkspaceLayoutMode,
    paths: &[RelativeWorkspacePath],
) -> Result<Option<RebuildResult>, LomoError> {
    if paths.is_empty()
        || paths.iter().any(|path| {
            let path = path.as_str();
            crate::workspace_layout::daily_file(path).is_none_or(|(_, date)| match mode {
                WorkspaceLayoutMode::FlatLegacy => path.contains('/'),
                WorkspaceLayoutMode::Sharded => {
                    !crate::workspace_layout::is_sharded_journal(path, date)
                }
            })
        })
    {
        return Ok(None);
    }
    let ready = store_lock.read(|store| {
        Ok(store.workspace_listing_digest()?.is_some()
            && store.can_reconcile_observed_journals(paths)?
            && !control_state_diverged(control, store)?)
    })?;
    if !ready {
        return Ok(None);
    }
    let io = WorkspaceIo::physical(config, executor);
    let mut scope = PathScope::default();
    let mut predicted = BTreeMap::new();
    for path in paths {
        let Some(item) = io.inspect(path)? else {
            return Ok(None);
        };
        if item.kind() != DocumentKind::File
            || !matches!(item.target(), WorkspaceTarget::Relative(observed) if observed == path)
        {
            return Ok(None);
        }
        scope.classify_present(path.as_str());
        predicted.insert(
            path.as_str().to_owned(),
            item.evidence().fingerprint().to_owned(),
        );
    }
    let delta = ListingDelta {
        current: predicted.clone(),
        scope,
        upsert_tokens: predicted,
        removed_paths: Vec::new(),
    };
    let Some(facts) = gather_facts(config, executor, control, store_lock, delta)? else {
        return Ok(None);
    };
    store_lock.write(|store| Ok(Some(store.apply_scanned_incremental(&facts)?)))
}

/// One reconcile attempt over the current listing against the committed `file_listing` snapshot.
///
/// # Errors
/// Propagates listing, read, decode, and storage failures. Scope ambiguity returns `Ok(None)`
/// so callers fall back to full rebuild.
pub fn reconcile_scoped(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    control: &Mutex<ControlStore>,
    store_lock: &ProjectionWriter,
    listing: &[DocumentMetadata],
    observed: Option<&[RelativeWorkspacePath]>,
) -> Result<Option<RebuildResult>, LomoError> {
    let current = listing_token_map(listing);
    let preflight = store_lock.read(|store| {
        if store.high_water_revision() == 0 || store.has_empty_time_part()? {
            return Ok(None);
        }
        let control_diverged = control_state_diverged(control, store)?;
        let changes = store.diff_workspace_listing(
            current
                .iter()
                .map(|(path, token)| (path.as_str(), token.as_str())),
        )?;
        Ok(Some((control_diverged, changes)))
    })?;
    let Some((control_diverged, changes)) = preflight else {
        return Ok(None);
    };
    let covered = observed.map(|paths| {
        paths
            .iter()
            .map(RelativeWorkspacePath::as_str)
            .collect::<BTreeSet<_>>()
    });
    let upsert_tokens: BTreeMap<_, _> = changes
        .upserts
        .into_iter()
        .filter(|row| {
            covered
                .as_ref()
                .is_none_or(|paths| is_observed(&row.path, paths))
        })
        .map(|row| (row.path, row.digest))
        .collect();
    let removed_paths = changes.removed;
    if upsert_tokens.is_empty() && removed_paths.is_empty() && !control_diverged {
        return store_lock.write(|store| {
            Ok(Some(store.apply_scanned_incremental(
                &ScannedIncrementalFacts::default(),
            )?))
        });
    }
    if !changes.has_baseline {
        return Ok(None);
    }

    let mut scope = PathScope::default();
    for path in upsert_tokens.keys() {
        scope.classify_present(path);
    }
    for path in &removed_paths {
        scope.classify_removed(path);
    }
    if scope.unclassifiable {
        return Ok(None);
    }

    let delta = ListingDelta {
        current,
        scope,
        upsert_tokens,
        removed_paths,
    };
    let Some(facts) = gather_facts(config, executor, control, store_lock, delta)? else {
        return Ok(None);
    };
    store_lock.write(|store| Ok(Some(store.apply_scanned_incremental(&facts)?)))
}

/// Realigns the committed `file_listing` rows after a non-rewriting reconcile.
///
/// # Errors
/// Propagates storage failures.
pub fn align_listing_snapshot(
    store: &mut Store,
    rows: &[ScannedListingRow],
) -> Result<(), LomoError> {
    let changes = store.diff_workspace_listing(
        rows.iter()
            .map(|row| (row.path.as_str(), row.digest.as_str())),
    )?;
    let facts = ScannedIncrementalFacts {
        listing_upserts: changes.upserts,
        listing_removes: changes.removed,
        ..ScannedIncrementalFacts::default()
    };
    store.apply_scanned_incremental(&facts)?;
    Ok(())
}

fn is_observed(path: &str, observed: &BTreeSet<&str>) -> bool {
    std::iter::successors(Some(path), |path| {
        path.rsplit_once('/').map(|(parent, _)| parent)
    })
    .any(|path| observed.contains(path))
}

#[derive(Default)]
struct PathScope {
    docs_changed: BTreeSet<String>,
    docs_removed: BTreeSet<String>,
    trash_reads: BTreeSet<String>,
    trash_removed: Vec<String>,
    unclassifiable: bool,
}

impl PathScope {
    fn classify_present(&mut self, path: &str) {
        if path.starts_with(TRASH_RECORDS) && has_extension(path, "md") {
            self.trash_reads.insert(path.to_owned());
            return;
        }
        if !path.starts_with(lomo_rel::ROOT_PREFIX) {
            if has_extension(path, "md") {
                self.docs_changed.insert(path.to_owned());
            }
            return;
        }
        if !is_inert_lomo_path(path) {
            self.unclassifiable = true;
        }
    }

    fn classify_removed(&mut self, path: &str) {
        if path.starts_with(TRASH_RECORDS) && has_extension(path, "md") {
            self.trash_removed.push(path.to_owned());
            return;
        }
        if !path.starts_with(lomo_rel::ROOT_PREFIX) {
            if has_extension(path, "md") {
                self.docs_removed.insert(path.to_owned());
            }
            return;
        }
        if !is_inert_lomo_path(path) {
            self.unclassifiable = true;
        }
    }
}

fn is_inert_lomo_path(path: &str) -> bool {
    path == lomo_rel::LAYOUT_HEAD
        || path.starts_with(lomo_rel::OPERATIONS_PREFIX)
        || path.starts_with(lomo_rel::MIGRATION_STAGING_PREFIX)
        || path == lomo_rel::LOCAL
        || path.starts_with(lomo_rel::LOCAL_PREFIX)
        || path == lomo_rel::SYNC
        || path.starts_with(lomo_rel::SYNC_PREFIX)
        || path.starts_with(lomo_rel::HISTORY_PREFIX)
        || path.starts_with(lomo_rel::STATE_PREFIX)
        || path.starts_with(lomo_rel::IDENTITY_V1_PREFIX)
        || path.starts_with(lomo_rel::PURGED_V1_PREFIX)
}

fn trash_owner(committed_ids: &BTreeSet<String>, path: &str) -> Option<String> {
    committed_ids
        .iter()
        .find(|id| trash_record_path_matches_identity(path, id))
        .cloned()
}

struct Gather<'a> {
    io: &'a WorkspaceIo<'a>,
    control: &'a Mutex<ControlStore>,
    store_lock: &'a ProjectionWriter,
    current: &'a BTreeMap<String, String>,
    scope: &'a mut PathScope,
    facts: ScannedIncrementalFacts,
    memo_removes: BTreeSet<String>,
    history_memos: BTreeSet<String>,
    state_memos: BTreeSet<String>,
    purged_ids: BTreeSet<String>,
    initial_history: BTreeMap<String, ScannedHistoryProjection>,
    emitted_ids: BTreeSet<String>,
    decoded_trash: BTreeMap<String, ScannedTrashProjection>,
    committed_trashed: Option<BTreeSet<String>>,
}

impl Gather<'_> {
    fn store<R>(&self, read: impl FnOnce(&Store) -> Result<R, LomoError>) -> Result<R, LomoError> {
        self.store_lock.read(read)
    }

    fn committed_trashed(&mut self) -> Result<BTreeSet<String>, LomoError> {
        if let Some(cached) = &self.committed_trashed {
            return Ok(cached.clone());
        }
        let loaded = self.store(Store::trashed_memo_ids)?;
        self.committed_trashed = Some(loaded.clone());
        Ok(loaded)
    }

    fn read(&self, path: &str) -> Result<Vec<u8>, LomoError> {
        Ok(self.io.require(&RelativeWorkspacePath::parse(path)?)?.bytes)
    }

    fn retire_memo(&mut self, memo_id: &str) {
        if !self.memo_removes.insert(memo_id.to_owned()) {
            return;
        }
        self.state_memos.insert(memo_id.to_owned());
        self.queue_trash_reads(memo_id);
    }

    fn queue_trash_reads(&mut self, memo_id: &str) {
        let trash_start = TRASH_RECORDS.to_owned();
        let trash_end = ".trash0".to_owned();
        self.scope.trash_reads.extend(
            self.current
                .range(trash_start..trash_end)
                .map(|(path, _)| path)
                .filter(|path| trash_record_path_matches_identity(path, memo_id))
                .cloned(),
        );
    }

    fn sync_purges(&mut self) -> Result<(), LomoError> {
        let committed = self.store(Store::purged_memo_ids)?;
        let desired = {
            let guard = self
                .control
                .lock()
                .map_err(|error| storage("control_lock_poisoned", error.to_string()))?;
            guard.list_purged_ids()?
        };
        for memo_id in desired.difference(&committed) {
            self.facts.purged_upserts.push(memo_id.clone());
        }
        for memo_id in committed.difference(&desired) {
            self.facts.purged_removes.push(memo_id.clone());
            self.queue_trash_reads(memo_id);
        }
        self.purged_ids = desired;
        Ok(())
    }

    fn disambiguate_trash_claims(&mut self) -> Result<(), LomoError> {
        let committed_trashed = self.committed_trashed()?;
        for path in self.scope.trash_reads.clone() {
            let projection = decode_trash_projection(&self.read(&path)?, &path)?;
            let memo_id = projection.memo.memo_id.clone();
            self.decoded_trash.insert(path, projection);
            if self.purged_ids.contains(&memo_id) || !committed_trashed.contains(&memo_id) {
                continue;
            }
            self.widen_document_lane(&memo_id)?;
        }
        for path in self.scope.trash_removed.clone() {
            if let Some(owner) = trash_owner(&committed_trashed, &path) {
                self.widen_document_lane(&owner)?;
            }
        }
        for memo_id in self.facts.purged_upserts.clone() {
            if committed_trashed.contains(&memo_id) {
                self.widen_document_lane(&memo_id)?;
            }
        }
        Ok(())
    }

    fn widen_document_lane(&mut self, memo_id: &str) -> Result<(), LomoError> {
        let Some(source_path) = self.store(|store| store.memo_source_path(memo_id))? else {
            return Ok(());
        };
        if self.current.contains_key(&source_path)
            && !source_path.starts_with(lomo_rel::ROOT_PREFIX)
            && has_extension(&source_path, "md")
        {
            self.scope.docs_changed.insert(source_path);
        }
        Ok(())
    }

    fn documents(
        &mut self,
        config: &WorkspaceSessionConfig,
        executor: &Arc<dyn PlatformActionExecutor>,
    ) -> Result<(), LomoError> {
        let paths = self
            .scope
            .docs_changed
            .iter()
            .map(|path| RelativeWorkspacePath::parse(path))
            .collect::<Result<Vec<_>, _>>()?;
        scan_markdown_files(config, executor, self.control, &paths, |chunk, batch| {
            for projection in batch.initial_history {
                self.initial_history
                    .insert(projection.memo_id.clone(), projection);
            }
            // Keep empty documents in the batch: removing the final block retires its ID.
            let mut documents: BTreeMap<_, Vec<_>> = chunk
                .iter()
                .map(|path| (path.as_str(), Vec::new()))
                .collect();
            for memo in batch.memos {
                documents
                    .get_mut(memo.source_path.as_str())
                    .ok_or_else(|| {
                        storage(
                            "unexpected_document",
                            "scan returned a document outside its batch",
                        )
                    })?
                    .push(memo);
            }
            for (path, memos) in documents {
                if self.store(|store| store.matches_active_document(path, &memos))? {
                    continue;
                }
                let ids: BTreeSet<_> = memos.iter().map(|memo| memo.memo_id.as_str()).collect();
                for old_id in self.store(|store| store.memo_ids_for_source_path(path))? {
                    if !ids.contains(old_id.as_str()) {
                        self.retire_memo(&old_id);
                    }
                }
                self.emitted_ids
                    .extend(memos.iter().map(|memo| memo.memo_id.clone()));
                self.facts.memo_upserts.extend(memos);
            }
            Ok(())
        })?;
        for path in self.scope.docs_removed.clone() {
            for old_id in self.store(|store| store.memo_ids_for_source_path(path.as_str()))? {
                self.retire_memo(&old_id);
            }
        }
        Ok(())
    }

    fn trash(&mut self) -> Result<bool, LomoError> {
        let committed_trashed = self.committed_trashed()?;
        for path in self.scope.trash_reads.clone() {
            let projection = match self.decoded_trash.remove(&path) {
                Some(projection) => projection,
                None => decode_trash_projection(&self.read(&path)?, &path)?,
            };
            if self.purged_ids.contains(&projection.memo.memo_id) {
                continue;
            }
            let memo_id = projection.memo.memo_id.clone();
            if committed_trashed.contains(&memo_id) && !self.emitted_ids.contains(&memo_id) {
                self.retire_memo(&memo_id);
            }
            if self.emitted_ids.contains(&memo_id)
                || (!committed_trashed.contains(&memo_id)
                    && !self.memo_removes.contains(&memo_id)
                    && self
                        .store(|store| store.memo_source_path(&memo_id))?
                        .is_some())
            {
                self.facts.doc_attested_ids.insert(memo_id);
            }
            self.facts.trash_upserts.push(projection);
        }
        for path in self.scope.trash_removed.clone() {
            if let Some(owner) = trash_owner(&committed_trashed, &path) {
                self.retire_memo(&owner);
            } else if trash_owner(&self.purged_ids, &path).is_none() {
                return Ok(false);
            }
        }
        for memo_id in self.facts.purged_upserts.clone() {
            if committed_trashed.contains(&memo_id) && self.emitted_ids.contains(&memo_id) {
                self.state_memos.insert(memo_id);
            }
        }
        Ok(true)
    }

    fn memo_row_survives(
        &self,
        memo_id: &str,
        committed_trashed: &BTreeSet<String>,
    ) -> Result<bool, LomoError> {
        if self.emitted_ids.contains(memo_id)
            || self
                .facts
                .trash_upserts
                .iter()
                .any(|trash| trash.memo.memo_id == memo_id)
        {
            return Ok(true);
        }
        if self.memo_removes.contains(memo_id)
            || (self.facts.purged_upserts.iter().any(|id| id == memo_id)
                && committed_trashed.contains(memo_id))
        {
            return Ok(false);
        }
        self.store(|store| store.memo_source_path(memo_id))
            .map(|path| path.is_some())
    }

    fn rewalk(&mut self) -> Result<(), LomoError> {
        for memo in self.history_memos.clone() {
            let revisions = {
                let guard = self
                    .control
                    .lock()
                    .map_err(|error| storage("control_lock_poisoned", error.to_string()))?;
                guard.memo_history_for_projection(&memo)?
            };
            self.facts.history_replaces.push(ScannedMemoHistoryReplace {
                memo_id: memo,
                revisions,
            });
        }
        for (memo, projection) in std::mem::take(&mut self.initial_history) {
            if self.history_memos.contains(&memo) {
                continue;
            }
            self.facts.history_replaces.push(ScannedMemoHistoryReplace {
                memo_id: memo,
                revisions: vec![projection],
            });
        }
        self.rewalk_pins()?;
        self.facts.memo_removes = self.memo_removes.iter().cloned().collect();
        Ok(())
    }

    fn rewalk_pins(&mut self) -> Result<(), LomoError> {
        let committed_trashed = self.committed_trashed()?;
        let committed_pins = self.store(Store::pinned_memo_timestamps)?;
        for memo_id in committed_pins.keys() {
            if MemoId::parse(memo_id).is_ok() {
                self.state_memos.insert(memo_id.clone());
            } else {
                self.facts.pin_removes.push(memo_id.clone());
            }
        }
        let control_pins = {
            let guard = self
                .control
                .lock()
                .map_err(|error| storage("control_lock_poisoned", error.to_string()))?;
            guard.list_pin_states()?
        };
        for (memo_id, desired_pin) in control_pins {
            let differs = desired_pin.map_or_else(
                || committed_pins.contains_key(&memo_id),
                |ts| committed_pins.get(&memo_id).copied() != Some(ts),
            );
            if differs && MemoId::parse(&memo_id).is_ok() {
                self.state_memos.insert(memo_id);
            }
        }
        let recreated_ids = self
            .emitted_ids
            .iter()
            .chain(
                self.facts
                    .trash_upserts
                    .iter()
                    .map(|trash| &trash.memo.memo_id),
            )
            .filter(|memo_id| !self.state_memos.contains(*memo_id))
            .filter(|memo_id| MemoId::parse(memo_id).is_ok())
            .cloned()
            .collect::<Vec<_>>();
        for memo_id in recreated_ids {
            if self
                .store(|store| store.memo_source_path(&memo_id))?
                .is_none()
            {
                self.state_memos.insert(memo_id);
            }
        }
        for memo in self.state_memos.clone() {
            let state = {
                let guard = self
                    .control
                    .lock()
                    .map_err(|error| storage("control_lock_poisoned", error.to_string()))?;
                guard.get_state(&memo)?
            };
            match state {
                Some(entry)
                    if entry.is_pinned && self.memo_row_survives(&memo, &committed_trashed)? =>
                {
                    let pinned_at = entry.pinned_at_ms.unwrap_or(entry.updated_at_ms);
                    if pinned_at > 0 {
                        self.facts.pin_upserts.push(ScannedPinProjection {
                            memo_id: memo,
                            pinned_at_ms: pinned_at,
                        });
                    }
                }
                Some(_) => {
                    self.facts.pin_removes.push(memo);
                }
                None => {
                    if !self.memo_row_survives(&memo, &committed_trashed)? {
                        self.facts.pin_removes.push(memo);
                    } else if let Some(pinned_at_ms) = committed_pins.get(&memo)
                        && *pinned_at_ms > 0
                    {
                        self.facts.pin_upserts.push(ScannedPinProjection {
                            memo_id: memo,
                            pinned_at_ms: *pinned_at_ms,
                        });
                    }
                }
            }
        }
        Ok(())
    }

    fn finish_listing(
        mut self,
        upsert_tokens: BTreeMap<String, String>,
        removed_paths: &[String],
    ) -> ScannedIncrementalFacts {
        self.facts.listing_removes = removed_paths.to_vec();
        self.facts.listing_upserts = upsert_tokens
            .into_iter()
            .map(|(path, digest)| ScannedListingRow { path, digest })
            .collect();
        self.facts
    }
}

struct ListingDelta {
    current: BTreeMap<String, String>,
    scope: PathScope,
    upsert_tokens: BTreeMap<String, String>,
    removed_paths: Vec<String>,
}

fn gather_facts(
    config: &WorkspaceSessionConfig,
    executor: &Arc<dyn PlatformActionExecutor>,
    control: &Mutex<ControlStore>,
    store_lock: &ProjectionWriter,
    mut delta: ListingDelta,
) -> Result<Option<ScannedIncrementalFacts>, LomoError> {
    let io = WorkspaceIo::physical(config, executor);
    let mut gather = Gather {
        io: &io,
        control,
        store_lock,
        current: &delta.current,
        scope: &mut delta.scope,
        facts: ScannedIncrementalFacts::default(),
        memo_removes: BTreeSet::new(),
        history_memos: BTreeSet::new(),
        state_memos: BTreeSet::new(),
        purged_ids: BTreeSet::new(),
        initial_history: BTreeMap::new(),
        emitted_ids: BTreeSet::new(),
        decoded_trash: BTreeMap::new(),
        committed_trashed: None,
    };
    gather.sync_purges()?;
    gather.disambiguate_trash_claims()?;
    gather.documents(config, executor)?;
    if !gather.trash()? {
        return Ok(None);
    }
    gather.rewalk()?;
    Ok(Some(
        gather.finish_listing(delta.upsert_tokens, &delta.removed_paths),
    ))
}
