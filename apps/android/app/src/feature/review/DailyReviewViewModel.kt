package com.lomo.app.feature.review

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lomo.app.feature.common.EditableMemoCollectionDependencies
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.newMemoOperationId
import com.lomo.app.feature.common.reportUserFailure
import com.lomo.app.feature.main.MemoUiModel
import com.lomo.app.feature.memo.MemoEditorUpdateSubmission
import com.lomo.app.feature.preferences.AppPreferencesState
import com.lomo.app.provider.MediaLocations
import com.lomo.app.util.runSuspendCatching
import com.lomo.domain.model.DailyReviewCollectionSource
import com.lomo.domain.model.DailyReviewOptions
import com.lomo.domain.model.DailyReviewSession
import com.lomo.domain.model.Memo
import com.lomo.domain.usecase.DailyReviewQueryUseCase
import com.lomo.domain.usecase.DailyReviewSessionUseCase
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

sealed interface DailyReviewScreenState {
    data object Loading : DailyReviewScreenState

    data class Ready(
        val memos: List<MemoUiModel>,
        val isLoadingMore: Boolean,
        val pageIndex: Int,
        val firstPageIndex: Int,
        val errorMessage: String?,
        val options: DailyReviewOptions = DailyReviewOptions(),
    ) : DailyReviewScreenState

    data class Failed(val message: String, val throwable: Throwable? = null) : DailyReviewScreenState
}

class DailyReviewViewModel(
    private val notes: EditableMemoCollectionDependencies,
    private val dailyReviewQueryUseCase: DailyReviewQueryUseCase,
    private val dailyReviewSessionUseCase: DailyReviewSessionUseCase,
) : ViewModel() {
    private val reviewData = MutableStateFlow<DailyReviewData>(DailyReviewData.Loading)
    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()
    private val draftId = com.lomo.domain.model.DraftId.mint()
    internal val editorSubmission =
        MemoEditorUpdateSubmission(
            draftId = { draftId },
            scope = viewModelScope,
            updateMemo = { attempt ->
                notes.edits.update(attempt)
                refreshVisibleMemo(attempt.snapshot.memo.id)
            },
            onFailure = { throwable ->
                _errorMessage.value = notes.diagnostics.reportUserFailure(
                    "review.update",
                    throwable,
                    "Failed to update memo",
                )
            },
        )
    private var loadJob: Job? = null
    private val nextSessionGeneration = AtomicLong(0L)

    val appPreferences: StateFlow<AppPreferencesState> = notes.appConfigStateProvider.appPreferences

    val rootDirectory: StateFlow<String?> = notes.appConfigStateProvider.rootDirectory

    val imageDirectory: StateFlow<String?> = notes.appConfigStateProvider.imageDirectory

    val imageMap: StateFlow<MediaLocations> = notes.imageMapProvider.imageMap

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val mappedBatch: StateFlow<MappedReviewBatch> =
        combine(
            reviewData.map { publication ->
                when (publication) {
                    is DailyReviewData.Loaded -> publication.sessionGeneration to publication.memos
                    DailyReviewData.Loading, is DailyReviewData.Failed -> 0L to emptyList()
                }
            }.distinctUntilChanged(),
            com.lomo.app.feature.main.memoMedia(
                rootDirectory,
                imageDirectory,
                notes.imageMapProvider.imageMap,
            ),
            ::Pair,
        ).map { (batch, media) ->
            val (generation, memos) = batch
            if (generation == 0L || memos.isEmpty()) {
                MappedReviewBatch(generation, emptyList())
            } else {
                MappedReviewBatch(
                    generation = generation,
                    memos = notes.memoUiMapper.mapToUiModels(
                        memos = memos,
                        rootPath = media.rootDirectory,
                        imagePath = media.imageDirectory,
                        imageMap = media.imageMap,
                    ),
                )
            }
        }.stateIn(viewModelScope, appWhileSubscribed(), MappedReviewBatch(0L, emptyList()))

    val uiState: StateFlow<DailyReviewScreenState> =
        combine(reviewData, mappedBatch, _errorMessage) { publication, batch, snackbar ->
            when (publication) {
                DailyReviewData.Loading -> DailyReviewScreenState.Loading

                is DailyReviewData.Failed -> publication.failure

                is DailyReviewData.Loaded -> {
                    if (publication.sessionGeneration != batch.generation) {
                        DailyReviewScreenState.Loading
                    } else if (publication.memos.isEmpty()) {
                        DailyReviewScreenState.Ready(
                            memos = emptyList(),
                            isLoadingMore = publication.isLoadingMore,
                            pageIndex = 0,
                            firstPageIndex = publication.firstPageIndex,
                            errorMessage = snackbar,
                            options = publication.session.options,
                        )
                    } else {
                        val mappedById = batch.memos.associateBy { it.memo.id }
                        val visibleMemos = publication.memos.mapNotNull { mappedById[it.id] }
                        if (visibleMemos.isEmpty()) {
                            DailyReviewScreenState.Loading
                        } else {
                            DailyReviewScreenState.Ready(
                                memos = visibleMemos,
                                isLoadingMore = publication.isLoadingMore,
                                pageIndex = publication.localPageIndex.coerceIn(0, visibleMemos.lastIndex),
                                firstPageIndex = publication.firstPageIndex,
                                errorMessage = snackbar,
                                options = publication.session.options,
                            )
                        }
                    }
                }
            }
        }.stateIn(viewModelScope, appWhileSubscribed(), DailyReviewScreenState.Loading)

    init {
        loadDailyReview()
    }

    val updateReviewOptions: (DailyReviewOptions) -> Unit = { options -> loadDailyReview(options) }
    val retry: () -> Unit = { loadDailyReview() }

    private fun loadDailyReview(options: DailyReviewOptions? = null) {
        loadJob?.cancel()
        val generation = nextSessionGeneration.incrementAndGet()
        loadJob =
            viewModelScope.launch {
                reviewData.value = DailyReviewData.Loading
                runSuspendCatching {
                    val restored = dailyReviewSessionUseCase.prepareSession()
                    val session = if (options == null || options == restored.options) {
                        restored
                    } else {
                        restored.copy(pageIndex = 0, options = options)
                    }
                    if (session != restored) {
                        dailyReviewSessionUseCase.updateCurrentPage(session.seed, 0, session.options)
                    }
                    restoreWindow(session, generation)
                }.onFailure { throwable ->
                    reviewData.value = DailyReviewData.Failed(
                        DailyReviewScreenState.Failed("Failed to load daily review", throwable),
                    )
                }.onSuccess { restored ->
                    reviewData.value = restored
                }
            }
    }

    private suspend fun restoreWindow(session: DailyReviewSession, generation: Long): DailyReviewData.Loaded {
        var source = DailyReviewCollectionSource.fromSession(session)
        var firstPageIndex = 0
        var memos = emptyList<Memo>()
        do {
            // behavior-contract: loop-io-ok: restore a saved position by streaming bounded cursor pages
            val page = dailyReviewQueryUseCase.loadPage(source)
            val combined = memos + page.memos
            val discard = (combined.size - DAILY_REVIEW_WINDOW_SIZE).coerceAtLeast(0)
            firstPageIndex += discard
            memos = combined.drop(discard)
            source = page.nextSource
        } while (!source.exhausted && session.pageIndex >= firstPageIndex + memos.size)
        val restoredIndex = session.pageIndex.coerceIn(
            firstPageIndex,
            firstPageIndex + memos.lastIndex.coerceAtLeast(0),
        )
        if (restoredIndex != session.pageIndex) {
            dailyReviewSessionUseCase.updateCurrentPage(session.seed, restoredIndex, session.options)
        }
        return DailyReviewData.Loaded(
            sessionGeneration = generation,
            memos = memos,
            session = session.copy(pageIndex = restoredIndex),
            source = source,
            firstPageIndex = firstPageIndex,
        )
    }

    fun loadMore() {
        val current = reviewData.value as? DailyReviewData.Loaded ?: return
        if (current.source.exhausted || loadJob?.isActive == true || current.isLoadingMore) return
        if (current.memos.size - current.localPageIndex + current.source.pageSize > DAILY_REVIEW_WINDOW_SIZE) return
        loadJob = viewModelScope.launch {
            reviewData.value = current.copy(isLoadingMore = true)
            runSuspendCatching {
                dailyReviewQueryUseCase.loadPage(current.source)
            }.onFailure { throwable ->
                reviewData.update { latest ->
                    if (latest is DailyReviewData.Loaded) latest.copy(isLoadingMore = false) else latest
                }
                _errorMessage.value = notes.diagnostics.reportUserFailure(
                    "review.load_more",
                    throwable,
                    "Failed to load more memos",
                )
            }.onSuccess { page ->
                reviewData.update { latest ->
                    if (latest is DailyReviewData.Loaded) {
                        val merged = mergeLoadedMemos(current.memos, latest.memos, page.memos)
                        val discard = (merged.size - DAILY_REVIEW_WINDOW_SIZE).coerceAtLeast(0)
                        if (discard <= latest.localPageIndex) {
                            latest.copy(
                                memos = merged.drop(discard),
                                source = page.nextSource,
                                firstPageIndex = latest.firstPageIndex + discard,
                                isLoadingMore = false,
                            )
                        } else {
                            latest.copy(isLoadingMore = false)
                        }
                    } else {
                        latest
                    }
                }
            }
        }
    }

    fun onPageChanged(pageIndex: Int) {
        val current = reviewData.value as? DailyReviewData.Loaded ?: return
        if (pageIndex !in current.memos.indices || pageIndex == current.localPageIndex) return
        val session = current.session.copy(pageIndex = current.firstPageIndex + pageIndex)
        reviewData.value = current.copy(session = session)
        viewModelScope.launch {
            dailyReviewSessionUseCase.updateCurrentPage(session.seed, session.pageIndex, session.options)
        }
    }

    /** After a durable write the next click needs the new revision, fingerprint and render facts. */
    private suspend fun refreshVisibleMemo(memoId: String) {
        val visible = reviewData.value as? DailyReviewData.Loaded ?: return
        val previous = visible.memos.firstOrNull { it.id == memoId } ?: return
        runSuspendCatching { dailyReviewQueryUseCase.getMemoById(memoId) }
            .onSuccess { latest ->
                reviewData.update { current ->
                    if (current is DailyReviewData.Loaded && current.session.seed == visible.session.seed) {
                        current.copy(memos = current.memos.mapNotNull { if (it == previous) latest else it })
                    } else {
                        current
                    }
                }
            }.onFailure(::reportError)
    }

    fun toggleTodo(memo: Memo, actionSpan: com.lomo.domain.model.markdown.MarkdownSourceSpan) {
        viewModelScope.launch {
            runSuspendCatching {
                notes.toggleMemoCheckboxUseCase(memo, actionSpan)
            }.onSuccess {
                refreshVisibleMemo(memo.id)
            }.onFailure { throwable ->
                _errorMessage.value = notes.diagnostics.reportUserFailure(
                    "review.toggle_task",
                    throwable,
                    "Failed to update todo",
                )
            }
        }
    }

    fun deleteMemo(memo: Memo, anchoredAfterKey: String?) {
        anchoredAfterKey?.let {
            // behavior-contract: silent-result-ok: no-op for non-animated daily review list
        }
        val operationId = newMemoOperationId()
        viewModelScope.launch {
            runSuspendCatching {
                notes.edits.delete(memo, operationId)
            }.onSuccess {
                reviewData.update { publication ->
                    if (publication is DailyReviewData.Loaded) {
                        publication.copy(memos = publication.memos.filterNot { it.id == memo.id })
                    } else {
                        publication
                    }
                }
            }.onFailure { throwable ->
                _errorMessage.value = notes.diagnostics.reportUserFailure(
                    "review.delete",
                    throwable,
                    "Failed to delete memo",
                )
            }
        }
    }

    fun saveImages(
        uris: List<android.net.Uri>,
        draftId: com.lomo.domain.model.DraftId,
        onResult: (List<String>) -> Unit,
        onError: (() -> Unit)? = null,
    ) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            notes.imageImporter.importImages(uris, draftId, onResult) { throwable ->
                _errorMessage.value = notes.diagnostics.reportUserFailure(
                    "review.save_image",
                    throwable,
                    "Failed to save image",
                )
                onError?.invoke()
            }
        }
    }

    /** The draft identity this surface's media leases belong to. */
    internal val ownerDraftId: com.lomo.domain.model.DraftId
        get() = draftId

    /** Surfaces a non-mutation failure (e.g. editor open) on the shared error channel. */
    fun reportError(throwable: Throwable) {
        _errorMessage.value = notes.diagnostics.reportUserFailure("review.open_memo", throwable, "Failed to open memo")
    }

    fun clearError() {
        _errorMessage.value = null
    }

    val updateInputToolbarToolOrder: (List<String>) -> Unit = { toolIds ->
        viewModelScope.launch {
            notes.appConfigUiCoordinator.updateInputToolbarToolOrder(toolIds)
        }
    }
}

private data class MappedReviewBatch(val generation: Long, val memos: List<MemoUiModel>)

private sealed interface DailyReviewData {
    data object Loading : DailyReviewData
    data class Failed(val failure: DailyReviewScreenState.Failed) : DailyReviewData
    data class Loaded(
        val sessionGeneration: Long,
        val memos: List<Memo>,
        val session: DailyReviewSession,
        val source: DailyReviewCollectionSource,
        val firstPageIndex: Int,
        val isLoadingMore: Boolean = false,
    ) : DailyReviewData {
        val localPageIndex: Int
            get() = (session.pageIndex - firstPageIndex).coerceIn(0, memos.lastIndex.coerceAtLeast(0))
    }
}

private const val DAILY_REVIEW_WINDOW_SIZE = 100

private fun mergeLoadedMemos(
    visibleAtRequestStart: List<Memo>,
    latestVisibleMemos: List<Memo>,
    loadedMemos: List<Memo>,
): List<Memo> {
    val latestIds = latestVisibleMemos.mapTo(linkedSetOf()) { memo -> memo.id }
    val removedDuringRequestIds =
        visibleAtRequestStart
            .asSequence()
            .map { memo -> memo.id }
            .filterNot { id -> id in latestIds }
            .toSet()
    val appendableMemos =
        loadedMemos.filterNot { memo ->
            memo.id in latestIds || memo.id in removedDuringRequestIds
        }
    return latestVisibleMemos + appendableMemos
}
