package com.lomo.app.feature.main

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.app.feature.common.AppConfigStateProvider
import com.lomo.app.feature.common.toUserMessage
import com.lomo.app.provider.MediaResolver
import com.lomo.domain.model.Memo
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MemoQueryRepository
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.koin.compose.koinInject

/**
 * One expand request: the memo identity, the content revision the user expanded from, and the
 * workspace epoch that owns the fact. `revision` is the store-owned [Memo.contentRevision] — the
 * only row-visible fact that actually changes on every content write (`updatedAt` can survive a
 * preserved-mtime sync write); a request keyed to a superseded revision can never publish.
 */
internal data class MemoExpandRequest(val memoId: String, val revision: Long, val workspaceEpoch: String)

/** Explicit expand lifecycle — a row is collapsed, loading, showing a full snapshot, or failed. */
internal sealed interface MemoExpandEntry {
    data object Loading : MemoExpandEntry

    data class Expanded(val model: MemoUiModel) : MemoExpandEntry

    /** Last confirmed full body stays visible while its replacement loads; its task actions are disabled. */
    data class Refreshing(val previous: MemoUiModel) : MemoExpandEntry

    data class Failed(val message: String) : MemoExpandEntry
}

/**
 * Drives row expansion as a state machine instead of an id→model cache.
 *
 * `sync` reconciles the desired expanded set every time the expand intent, the observed preview
 * revisions, or the workspace epoch move:
 * - a request whose revision changed retains a verified full snapshot in Refreshing until the
 *   replacement loads; an epoch change clears every old snapshot;
 * - a published snapshot whose own content revision cannot satisfy a resolved request is
 *   reloaded rather than served stale;
 * - a row that leaves the expanded set cancels its load and releases terminal failures; cached
 *   Expanded snapshots survive collapse for same-version re-expansion;
 * - a result only publishes while its request key is still the desired one — a late result for a
 *   superseded revision or an old workspace is discarded;
 * - Expanded snapshots are byte-bounded, but the budget only reclaims rows that left the desired
 *   set — a still-requested row keeps its snapshot rather than dropping into a spinner-only void.
 */
internal class MemoListExpandCoordinator(
    private val scope: CoroutineScope,
    private val loadFullMemo: suspend (String) -> Memo?,
    private val mapFullMemo: suspend (Memo) -> MemoUiModel,
    maxConcurrentLoads: Int = DEFAULT_MAX_CONCURRENT_EXPAND_LOADS,
    private val maxExpandedBodyBytes: Long = DEFAULT_MAX_EXPANDED_BODY_BYTES,
) {
    private class Tracked(val request: MemoExpandRequest, entry: MemoExpandEntry, var job: Job?, var touchedAt: Long) {
        var bodyBytes: Long = computeBodyBytes(entry)
            private set
        var entry: MemoExpandEntry = entry
            set(value) {
                field = value
                bodyBytes = computeBodyBytes(value)
            }
    }

    private val lock = Any()
    private val tracked = LinkedHashMap<String, Tracked>()
    private val loadGate = Semaphore(maxConcurrentLoads)
    private val _states = MutableStateFlow<PersistentMap<String, MemoExpandEntry>>(persistentMapOf())
    val states: StateFlow<PersistentMap<String, MemoExpandEntry>> = _states.asStateFlow()
    private var epoch: String? = null
    private var desiredIds: Set<String> = emptySet()
    private var touchCounter = 0L

    /**
     * Reconcile the desired expanded set. `requestedRevisions` carries the latest preview revision
     * observed per expanded memo; a null revision keeps the last requested revision (the preview
     * row can leave the loaded window while expansion stays wanted).
     */
    fun sync(workspaceEpoch: String, requestedRevisions: Map<String, Long?>) {
        synchronized(lock) {
            if (workspaceEpoch != epoch) {
                epoch = workspaceEpoch
                tracked.values.forEach { it.job?.cancel() }
                tracked.clear()
            }
            val desired =
                requestedRevisions.mapValues { (memoId, revision) ->
                    MemoExpandRequest(
                        memoId = memoId,
                        revision = revision ?: tracked[memoId]?.run { request.revision } ?: UNRESOLVED_REVISION,
                        workspaceEpoch = workspaceEpoch,
                    )
                }
            desiredIds = desired.keys
            for (memoId in tracked.keys.toList()) {
                val existing = tracked.getValue(memoId)
                val want = desired[memoId]
                when {
                    want == existing.request -> {
                        val snapshot = existing.entry as? MemoExpandEntry.Expanded
                        if (snapshot != null && snapshot.model.memo.contentRevision != want.revision) {
                            // The published snapshot cannot prove it carries the requested content
                            // revision — an unversioned or mismatched body must never masquerade as
                            // the current one, so it is reloaded rather than kept. An unresolved
                            // request revision is no exemption: no real or absent snapshot revision
                            // can equal UNRESOLVED_REVISION, so an unprovable snapshot always
                            // reloads instead of silently skipping validation.
                            existing.job?.cancel()
                            tracked[memoId] =
                                Tracked(
                                    request = want,
                                    entry = MemoExpandEntry.Loading,
                                    job = startLoad(want),
                                    touchedAt = ++touchCounter,
                                )
                        } else {
                            existing.touchedAt = ++touchCounter
                        }
                    }

                    want == null -> {
                        when (existing.entry) {
                            is MemoExpandEntry.Loading, is MemoExpandEntry.Refreshing -> {
                                existing.job?.cancel()
                                tracked.remove(memoId)
                            }

                            // Collapse releases a terminal failure exactly like it cancels a load:
                            // a failure for a row the user no longer expanded must not keep
                            // publishing into the states map. Expanded snapshots stay cached for
                            // same-revision re-expansion.
                            is MemoExpandEntry.Failed -> tracked.remove(memoId)

                            is MemoExpandEntry.Expanded -> Unit
                        }
                    }

                    else -> {
                        existing.job?.cancel()
                        val loading = when (val previous = existing.entry) {
                            is MemoExpandEntry.Expanded ->
                                if (previous.model.memo.contentRevision == existing.request.revision) {
                                    MemoExpandEntry.Refreshing(previous.model)
                                } else {
                                    MemoExpandEntry.Loading
                                }

                            is MemoExpandEntry.Refreshing -> previous

                            is MemoExpandEntry.Loading, is MemoExpandEntry.Failed -> MemoExpandEntry.Loading
                        }
                        tracked[memoId] =
                            Tracked(
                                request = want,
                                entry = loading,
                                job = startLoad(want),
                                touchedAt = ++touchCounter,
                            )
                    }
                }
            }
            for ((memoId, request) in desired) {
                if (memoId !in tracked) {
                    tracked[memoId] =
                        Tracked(
                            request = request,
                            entry = MemoExpandEntry.Loading,
                            job = startLoad(request),
                            touchedAt = ++touchCounter,
                        )
                }
            }
            evictOverflow()
            publish()
        }
    }

    /** Re-issue a failed expand while its request is still desired. */
    fun retryExpand(memoId: String) {
        synchronized(lock) {
            val existing = tracked[memoId] ?: return
            if (existing.entry !is MemoExpandEntry.Failed) return
            existing.job?.cancel()
            tracked[memoId] =
                Tracked(
                    request = existing.request,
                    entry = MemoExpandEntry.Loading,
                    job = startLoad(existing.request),
                    touchedAt = ++touchCounter,
                )
            publish()
        }
    }

    private fun startLoad(request: MemoExpandRequest): Job = scope.launch {
        val entry =
            try {
                loadGate.withPermit {
                    when (val memo = loadFullMemo(request.memoId)) {
                        null -> MemoExpandEntry.Failed("Memo is no longer available")
                        else -> MemoExpandEntry.Expanded(mapFullMemo(memo))
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                MemoExpandEntry.Failed(error.toUserMessage("Failed to expand memo"))
            }
        synchronized(lock) {
            val current = tracked[request.memoId] ?: return@synchronized
            if (current.request != request ||
                (current.entry !is MemoExpandEntry.Loading && current.entry !is MemoExpandEntry.Refreshing)
            ) {
                return@synchronized
            }
            current.entry = entry
            current.job = null
            current.touchedAt = ++touchCounter
            evictOverflow()
            publish()
        }
    }

    private fun evictOverflow() {
        var expandedBytes = tracked.values.sumOf { it.bodyBytes }
        if (expandedBytes <= maxExpandedBodyBytes) return
        // Only snapshots for rows no longer requested are reclaimable. A still-desired Expanded
        // row must keep its snapshot — evicting it would drop the states key while the UI still
        // renders a spinner with no load in flight and no retry affordance. When the desired set
        // alone exceeds the budget the rows keep their snapshots; the bound applies again as soon
        // as rows leave the set.
        val evictionOrder =
            tracked.entries
                .filter { it.value.entry is MemoExpandEntry.Expanded && it.key !in desiredIds }
                .sortedBy { it.value.touchedAt }
        for ((memoId, trackedEntry) in evictionOrder) {
            if (expandedBytes <= maxExpandedBodyBytes) break
            expandedBytes -= trackedEntry.bodyBytes
            tracked.remove(memoId)
        }
    }

    private fun publish() {
        _states.value =
            tracked.entries.fold(persistentMapOf<String, MemoExpandEntry>()) { acc, (memoId, trackedEntry) ->
                acc.putting(memoId, trackedEntry.entry)
            }
    }

    private companion object {
        private fun computeBodyBytes(entry: MemoExpandEntry): Long = when (entry) {
            is MemoExpandEntry.Expanded -> entry.model.memo.content.encodeToByteArray().size.toLong()
            is MemoExpandEntry.Refreshing -> entry.previous.memo.content.encodeToByteArray().size.toLong()
            else -> 0L
        }
        private const val DEFAULT_MAX_CONCURRENT_EXPAND_LOADS = 4
        private const val DEFAULT_MAX_EXPANDED_BODY_BYTES = 4L * 1024 * 1024
        private const val UNRESOLVED_REVISION = Long.MIN_VALUE
    }
}

@Immutable
internal class MemoListExpandPresentation(
    val states: PersistentMap<String, MemoExpandEntry>,
    val onRetry: (String) -> Unit,
)

@Composable
internal fun rememberMainMemoListExpandCoordinator(): MemoListExpandCoordinator {
    val repository = koinInject<MemoQueryRepository>()
    val mapper = koinInject<MemoUiMapper>()
    val appConfig = koinInject<AppConfigStateProvider>()
    val imageMapProvider = koinInject<MediaResolver>()
    val scope = rememberCoroutineScope()
    return remember(scope, repository, mapper, appConfig, imageMapProvider) {
        MemoListExpandCoordinator(
            scope = scope,
            loadFullMemo = repository::getMemoById,
            mapFullMemo = { memo ->
                mapper.mapToUiModel(
                    memo = memo,
                    rootPath = appConfig.rootDirectory.value,
                    imagePath = appConfig.imageDirectory.value,
                    imageMap = imageMapProvider.imageMap.value,
                )
            },
        )
    }
}

/**
 * Compose bridge: keeps the coordinator's desired set in sync with the expand intent and the
 * preview revisions the list currently observes, bound to the mounted workspace identity.
 */
@Composable
internal fun rememberMemoListExpandStates(
    expandedMemoIds: Set<String>,
    previewMemos: List<MemoUiModel>,
    coordinator: MemoListExpandCoordinator? = null,
): MemoListExpandPresentation {
    val resolvedCoordinator = coordinator ?: rememberMainMemoListExpandCoordinator()
    val readinessRepository = koinInject<EngineReadinessRepository>()
    val mount by readinessRepository.mount.collectAsStateWithLifecycle()
    // contentRevision is the row-visible content identity: it changes on every write, while
    // updatedAt can survive a preserved-mtime sync apply or a same-millisecond edit.
    val requestedRevisions =
        remember(expandedMemoIds, previewMemos) {
            if (expandedMemoIds.isEmpty()) {
                emptyMap()
            } else {
                val previewById = previewMemos.associateBy { it.memo.id }
                buildMap(expandedMemoIds.size) {
                    expandedMemoIds.forEach { memoId ->
                        put(memoId, previewById[memoId]?.run { memo.contentRevision })
                    }
                }
            }
        }
    val workspaceEpoch = mount.location?.raw.orEmpty()
    LaunchedEffect(resolvedCoordinator, workspaceEpoch, requestedRevisions) {
        resolvedCoordinator.sync(
            workspaceEpoch = workspaceEpoch,
            requestedRevisions = requestedRevisions,
        )
    }
    val states by resolvedCoordinator.states.collectAsStateWithLifecycle()
    return remember(resolvedCoordinator, states) {
        MemoListExpandPresentation(
            states = states,
            onRetry = resolvedCoordinator::retryExpand,
        )
    }
}
