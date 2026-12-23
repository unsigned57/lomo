package com.lomo.app.feature.main

import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import com.lomo.app.feature.common.LoadingAwarePagingSource
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.memoPages
import com.lomo.app.feature.common.memoPagingConfig
import com.lomo.app.feature.gallery.GalleryImageProjection
import com.lomo.app.feature.gallery.GalleryUiItem
import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.GalleryMemo
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.MainMemoListQueryUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

private const val SEARCH_DEBOUNCE_MILLIS = 150L

// First presentation maps one page; placeholders retain absolute ranks and prefetch extends it.
internal const val DEFAULT_MAIN_LIST_PAGE_SIZE = 20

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
        combine(mappingInput, mainMemoListQueryUseCase.observeListProjection()) { mapping, _ ->
            mainMemoListQueryUseCase.getMemoById(memoId)?.let { memo ->
                memoUiMapper.mapToUiModel(
                    memo = memo,
                    rootPath = mapping.rootDirectory,
                    imagePath = mapping.imageDirectory,
                    imageMap = mapping.imageMap,
                )
            }
        }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private val mainMemoQueryInput: StateFlow<MemoQuerySpec> =
        combine(
            searchQuery.debounce(SEARCH_DEBOUNCE_MILLIS).distinctUntilChanged(),
            memoListFilter,
        ) { query: String, filter: MemoListFilter ->
            MemoQuerySpec.fromFilter(query, filter)
        }.stateIn(
            scope,
            appWhileSubscribed(),
            MemoQuerySpec.fromFilter(),
        )

    private val mappingInput = memoMedia(rootDirectory, imageDirectory, imageMap)
    private val memoPages = combine(mount, mainMemoQueryInput) { session, input ->
        session.admittedAuthority?.let { AuthorizedMemoQueryInput(it, input) }
    }.memoPages(scope, memoPagingConfig(initialLoadSize = DEFAULT_MAIN_LIST_PAGE_SIZE)) { input ->
        LoadingAwarePagingSource(
            delegate = mainMemoListQueryUseCase.getMainListPagingSource(input.query),
            onPageLoaded = { memos -> prefetchMedia(memos.asSequence().flatMap(Memo::imageUrls)) },
        )
    }

    val pagedUiMemos: Flow<PagingData<MemoUiModel>> =
        combine(mappingInput, memoPages, memoUiMapper::mapPage).cachedIn(scope)

    private fun galleryPageFlow(pagerScope: CoroutineScope, anchorMemoId: String?) = mount
        .map { it.admittedAuthority }
        .memoPages(
            scope = pagerScope,
            config = memoPagingConfig(initialLoadSize = DEFAULT_MAIN_LIST_PAGE_SIZE, enablePlaceholders = false),
            initialKey = anchorMemoId,
        ) {
            LoadingAwarePagingSource(
                delegate = mainMemoListQueryUseCase.getGalleryItemsPagingSource(),
                onPageLoaded = { memos -> prefetchMedia(memos.asSequence().flatMap(GalleryMemo::imageUrls)) },
            )
        }

    private suspend fun prefetchMedia(destinations: Sequence<String>) = withContext(mediaDispatcher) {
        val imageRoot = imageDirectory.value
        if (!imageRoot.isNullOrBlank()) {
            imageMap.value.prefetch(destinations.flatMap(::imageLocationQueries), imageRoot != rootDirectory.value)
        }
    }

    /**
     * Gallery rows re-map in place when media dependencies move: the pager's identity is the
     * admitted workspace authority alone, while the per-row image-map signature in
     * [MemoMedia] decides which resolved URLs invalidate — without rendering Markdown.
     */
    val galleryPagedUiItems: Flow<PagingData<GalleryUiItem>> =
        mapGalleryPages(galleryPageFlow(scope, null)).cachedIn(scope)

    fun galleryReelPagedUiItems(anchorMemoId: String, pagerScope: CoroutineScope): Flow<PagingData<GalleryUiItem>> =
        mapGalleryPages(galleryPageFlow(pagerScope, anchorMemoId)).cachedIn(pagerScope)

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

private data class AuthorizedMemoQueryInput(val authority: WorkspaceAuthority, val query: MemoQuerySpec)
