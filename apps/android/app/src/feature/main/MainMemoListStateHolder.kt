package com.lomo.app.feature.main

import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import com.lomo.app.feature.common.LoadingAwarePagingSource
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.memoPager
import com.lomo.app.feature.gallery.GalleryImageProjection
import com.lomo.app.feature.gallery.GalleryUiItem
import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.GalleryMemo
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.MainMemoListQueryUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

private const val SEARCH_DEBOUNCE_MILLIS = 150L

// First presentation maps one page; placeholders retain absolute ranks and prefetch extends it.
internal const val DEFAULT_MAIN_LIST_PAGE_SIZE = 20
private const val DEFAULT_MAIN_LIST_PREFETCH_DISTANCE = 10
private const val DEFAULT_MAIN_LIST_ENABLE_PLACEHOLDERS = true

sealed interface GalleryUiMemosState {
    data object Loading : GalleryUiMemosState

    data class Loaded(val memos: List<GalleryUiItem>) : GalleryUiMemosState
}

/** Inputs for the main memo list state holder: the query sources plus the current media mapping. */
internal data class MainMemoListStateHolderDependencies(
    val scope: CoroutineScope,
    val mainMemoListQueryUseCase: MainMemoListQueryUseCase,
    val memoUiMapper: MemoUiMapper,
    val galleryImages: GalleryImageProjection,
    val searchQuery: StateFlow<String>,
    val memoListFilter: StateFlow<MemoListFilter>,
    val mount: StateFlow<WorkspaceMount>,
    val rootDirectory: StateFlow<String?>,
    val imageDirectory: StateFlow<String?>,
    val imageMap: StateFlow<MediaLocations>,
    val dispatcherProvider: DispatcherProvider,
)

internal class MainMemoListStateHolder(dependencies: MainMemoListStateHolderDependencies) {
    private val scope = dependencies.scope
    private val mainMemoListQueryUseCase = dependencies.mainMemoListQueryUseCase
    private val memoUiMapper = dependencies.memoUiMapper
    private val galleryImages = dependencies.galleryImages
    private val searchQuery = dependencies.searchQuery
    private val memoListFilter = dependencies.memoListFilter
    private val mount = dependencies.mount
    private val rootDirectory = dependencies.rootDirectory
    private val imageDirectory = dependencies.imageDirectory
    private val imageMap = dependencies.imageMap
    private val mediaDispatcher = dependencies.dispatcherProvider.io

    /** Complete viewer snapshots track commits independently of the gallery's loaded page. */
    fun observeMemoUiModel(memoId: String): Flow<MemoUiModel?> =
        combine(mappingInput, mainMemoListQueryUseCase.observeListProjection()) { mapping, _ -> mapping }
            .map { mapping ->
                mainMemoListQueryUseCase.getMemoById(memoId)?.let { memo ->
                    memoUiMapper.peekOrMapToCachedUiModel(
                        memo = memo,
                        rootPath = mapping.rootDirectory,
                        imagePath = mapping.imageDirectory,
                        imageMap = mapping.imageMap,
                        reminders = memo.reminders,
                    )
                }
            }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private val mainMemoQueryInput: StateFlow<MemoQueryInput> =
        combine(
            searchQuery.debounce(SEARCH_DEBOUNCE_MILLIS).distinctUntilChanged(),
            memoListFilter,
        ) { query: String, filter: MemoListFilter ->
            MemoQueryInput(query = query, filter = filter)
        }.stateIn(
            scope,
            appWhileSubscribed(),
            MemoQueryInput(query = "", filter = MemoListFilter()),
        )

    private val mappingInput: Flow<UiMemoMappingInput> =
        combine(rootDirectory, imageDirectory, imageMap) {
                rootDir,
                imageDir,
                currentImageMap,
            ->
            UiMemoMappingInput(
                memos = emptyList(),
                rootDirectory = rootDir,
                imageDirectory = imageDir,
                imageMap = currentImageMap,
            )
        }.distinctUntilChanged { old, new ->
            old.hasSameUiDependencies(new)
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    // behavior-contract: uncached-paging-ok: private intermediate; public surfaces use cachedIn
    private val memoPagingData: StateFlow<PagingData<Memo>?> =
        combine(mount, mainMemoQueryInput) { session, queryInput ->
            session.admittedAuthority?.let { active ->
                AuthorizedMemoQueryInput(authority = active, query = queryInput)
            }
        }.filterNotNull()
            .distinctUntilChanged()
            .flatMapLatest { authorizedInput ->
                memoPager(
                    scope = scope,
                    pageSize = DEFAULT_MAIN_LIST_PAGE_SIZE,
                    initialLoadSize = DEFAULT_MAIN_LIST_PAGE_SIZE,
                    prefetchDistance = DEFAULT_MAIN_LIST_PREFETCH_DISTANCE,
                    enablePlaceholders = DEFAULT_MAIN_LIST_ENABLE_PLACEHOLDERS,
                    pagingSourceFactory = {
                        LoadingAwarePagingSource(
                            delegate = mainMemoListQueryUseCase.getMainListPagingSource(
                                authorizedInput.query.query,
                                authorizedInput.query.filter,
                            ),
                            onPageLoaded = { memos -> prefetchMedia(memos.asSequence().flatMap(Memo::imageUrls)) },
                        )
                    },
                )
            }.stateIn(scope, appWhileSubscribed(), null)

    val pagedUiMemos: Flow<PagingData<MemoUiModel>> =
        combine(
            mappingInput,
            memoPagingData.filterNotNull(),
        ) { currentMappingInput, pagingData ->
            pagingData.map { memo ->
                memoUiMapper.peekOrMapToCachedUiModel(
                    memo = memo,
                    rootPath = currentMappingInput.rootDirectory,
                    imagePath = currentMappingInput.imageDirectory,
                    imageMap = currentMappingInput.imageMap,
                    reminders = memo.reminders,
                )
            }
        }.cachedIn(scope)

    // behavior-contract: uncached-paging-ok: private intermediate; public surfaces use cachedIn
    private val galleryPagingData: StateFlow<PagingData<GalleryMemo>?> =
        galleryPageFlow(scope, null).stateIn(scope, appWhileSubscribed(), null)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun galleryPageFlow(pagerScope: CoroutineScope, anchorMemoId: String?) = mount
        .map { it.admittedAuthority }
        .distinctUntilChanged()
        .flatMapLatest { authority ->
            if (authority == null) {
                flowOf(null)
            } else {
                // Media mapping can collect this generation again after promotion/inventory.
                // Cache the source events before those repeatable presentation transforms.
                memoPager(
                    scope = pagerScope,
                    pageSize = DEFAULT_MAIN_LIST_PAGE_SIZE,
                    initialLoadSize = DEFAULT_MAIN_LIST_PAGE_SIZE,
                    prefetchDistance = DEFAULT_MAIN_LIST_PREFETCH_DISTANCE,
                    enablePlaceholders = false,
                    initialKey = anchorMemoId,
                    pagingSourceFactory = {
                        LoadingAwarePagingSource(
                            delegate = mainMemoListQueryUseCase.getGalleryItemsPagingSource(),
                            onPageLoaded = { memos ->
                                prefetchMedia(
                                    memos.asSequence().flatMap(GalleryMemo::imageUrls),
                                )
                            },
                        )
                    },
                )
            }
        }

    private suspend fun prefetchMedia(destinations: Sequence<String>) = withContext(mediaDispatcher) {
        val imageRoot = imageDirectory.value
        val dedicatedRoot = !imageRoot.isNullOrBlank() && imageRoot != rootDirectory.value
        imageMap.value.prefetch(destinations.flatMap(::imageLocationQueries), dedicatedRoot)
    }

    /**
     * Gallery rows re-map in place when media dependencies move: the pager's identity is the
     * admitted workspace authority alone, while the per-row image-map signature in
     * [UiMemoMappingInput] decides which resolved URLs invalidate — without rendering Markdown.
     */
    val galleryPagedUiItems: Flow<PagingData<GalleryUiItem>> =
        mapGalleryPages(galleryPagingData.filterNotNull()).cachedIn(scope)

    fun galleryReelPagedUiItems(anchorMemoId: String, pagerScope: CoroutineScope): Flow<PagingData<GalleryUiItem>> =
        mapGalleryPages(galleryPageFlow(pagerScope, anchorMemoId).filterNotNull()).cachedIn(pagerScope)

    private fun mapGalleryPages(pages: Flow<PagingData<GalleryMemo>>) = combine(
        mappingInput,
        pages,
    ) { currentMappingInput, pagingData ->
        pagingData.map { item ->
            val images = memoUiMapper.resolveProjectedImageUrls(
                imageUrls = item.imageUrls,
                rootPath = currentMappingInput.rootDirectory,
                imagePath = currentMappingInput.imageDirectory,
                imageMap = currentMappingInput.imageMap,
            )
            GalleryUiItem(
                memoId = item.id,
                timestamp = item.timestamp,
                updatedAt = item.updatedAt,
                dateKey = item.dateKey,
                timePart = item.timePart,
                imageUrls = images,
                isPinned = item.isPinned,
                layoutBandId = item.layoutBandId,
                primaryImageGeometry = galleryImages.resolve(images.firstOrNull(), item.primaryImageGeometry),
            )
        }
    }
}

private data class MemoQueryInput(val query: String, val filter: MemoListFilter)

private data class AuthorizedMemoQueryInput(val authority: WorkspaceAuthority, val query: MemoQueryInput)
