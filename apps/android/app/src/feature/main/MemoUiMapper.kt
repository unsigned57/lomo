package com.lomo.app.feature.main

import androidx.collection.LruCache
import androidx.paging.PagingData
import androidx.paging.map
import com.lomo.app.feature.gallery.GalleryUiItem
import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.GalleryMemo
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoContentKind
import com.lomo.domain.model.MemoPreviewRenderRequest
import com.lomo.domain.model.MemoPreviewRenderState
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.ui.component.card.buildMemoCardCollapsedSummary
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

class MemoUiMapper(
    dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    private val markdownWorkspaceRepository: MarkdownWorkspaceRepository,
    private val workspaceAuthorityProvider: () -> WorkspaceAuthority? = { null },
) {
    private val backgroundDispatcher = dispatcherProvider.default
    private val ioDispatcher = dispatcherProvider.io
    private val renderDispatcher = ioDispatcher.limitedParallelism(RENDER_PARALLELISM)
    private val pageExecutor = renderDispatcher.asExecutor()

    private val imageContentResolver = MemoUiImageContentResolver()

    // A media refresh invalidates the card without re-rendering its Markdown.
    private val rawRenderCache = LruCache<RawRenderCacheKey, CachedRawRenderDocument>(DEFAULT_CACHE_SIZE)
    private val cachedModels = LruCache<String, CachedMemoUiModel>(DEFAULT_CACHE_SIZE)

    // Paging dispatches each page event once. Mapping may probe uncached attachment locations.
    internal fun mapPage(media: MemoMedia, page: PagingData<Memo>): PagingData<MemoUiModel> =
        page.map(pageExecutor) { memo ->
            mapCachedModelInBackground(memo, media.rootDirectory, media.imageDirectory, media.imageMap)
        }

    suspend fun prefetchPreviews(memos: List<Memo>) {
        if (memos.none { memo ->
                memo.contentKind == MemoContentKind.Preview &&
                    memo.previewRenderState is MemoPreviewRenderState.OnDemand &&
                    memo.contentRevision != null
            }
        ) {
            return
        }
        withContext(backgroundDispatcher) {
            val authority = workspaceAuthorityProvider()
            // The batch API returns documents by ID. Distinct versions of one ID must render independently.
            val pending = memos.filter { memo ->
                memo.contentKind == MemoContentKind.Preview &&
                    memo.previewRenderState is MemoPreviewRenderState.OnDemand &&
                    memo.contentRevision != null &&
                    rawRenderCache[buildRawRenderKey(memo, authority)]?.exactContent != memo.content
            }.distinctBy { Triple(it.id, it.contentRevision, it.content) }
                .groupBy(Memo::id).values.mapNotNull { it.singleOrNull() }
            if (pending.isEmpty()) return@withContext
            val requests = pending.map { memo ->
                MemoPreviewRenderRequest(
                    memoId = memo.id,
                    contentRevision = checkNotNull(memo.contentRevision),
                    expectedBodyPreview = memo.content,
                    contentKind = memo.contentKind,
                )
            }
            val rendered = markdownWorkspaceRepository.loadMemoPreviews(requests)
            if (workspaceAuthorityProvider() != authority) return@withContext
            for (memo in pending) {
                val document = rendered[memo.id] ?: continue
                rawRenderCache.put(buildRawRenderKey(memo, authority), CachedRawRenderDocument(memo.content, document))
            }
        }
    }

    /** Picker rows need preview text only. Skip attachment probes and card measurement. */
    internal suspend fun plainTextPreview(memo: Memo): String = withContext(backgroundDispatcher) {
        resolveRawRenderDocument(memo, workspaceAuthorityProvider()).plainText
    }

    suspend fun mapToUiModels(
        memos: List<Memo>,
        rootPath: String?,
        imagePath: String?,
        imageMap: MediaLocations,
    ): List<MemoUiModel> = withContext(renderDispatcher) {
        prefetchPreviews(memos)
        prefetchMissingImageLocations(
            imageUrls = memos.flatMap(Memo::imageUrls),
            imagePath = imagePath,
            imageMap = imageMap,
        )
        fun render(memo: Memo) = mapCachedModelInBackground(memo, rootPath, imagePath, imageMap)
        val results = ArrayList<MemoUiModel>(memos.size)
        val first = memos.take(INITIAL_PARALLEL_PRECOMPUTE_COUNT)
        results += first.map { memo -> async { render(memo) } }.awaitAll()
        for (i in first.size until memos.size) results += render(memos[i])
        results
    }

    /** Cache hits for text-only rows need no dispatcher hop. Image lookups and parsing stay off the UI lane. */
    suspend fun mapToUiModel(
        memo: Memo,
        rootPath: String?,
        imagePath: String?,
        imageMap: MediaLocations,
    ): MemoUiModel {
        if (memo.imageUrls.isEmpty()) {
            val inputs = memo.renderInputs(rootPath, imagePath, imageMap, workspaceAuthorityProvider())
            cachedModels[memo.id]?.reuseFor(memo, inputs)?.let { return it }
        } else {
            prefetchMissingImageLocations(memo.imageUrls, imagePath, imageMap)
        }
        return withContext(renderDispatcher) {
            mapCachedModelInBackground(memo, rootPath, imagePath, imageMap)
        }
    }

    private suspend fun prefetchMissingImageLocations(
        imageUrls: List<String>,
        imagePath: String?,
        imageMap: MediaLocations,
    ) {
        if (imagePath.isNullOrBlank() || imageUrls.isEmpty()) return
        val queries = imageUrls.flatMap(::imageLocationQueries)
        if (queries.isEmpty() || !imageMap.hasMissing(queries)) return
        withContext(ioDispatcher) {
            imageMap.prefetch(queries.asSequence())
        }
    }

    private fun mapCachedModelInBackground(
        memo: Memo,
        rootPath: String?,
        imagePath: String?,
        imageMap: MediaLocations,
    ): MemoUiModel {
        val authority = workspaceAuthorityProvider()
        val inputs = memo.renderInputs(rootPath, imagePath, imageMap, authority)
        val model = cachedModels[memo.id]?.reuseFor(memo, inputs) ?: assembleUiModel(
            memo,
            resolveRawRenderDocument(memo, authority),
            rootPath,
            imagePath,
            imageMap,
        )
        cachedModels.put(memo.id, CachedMemoUiModel(inputs, model))
        return model
    }

    private fun assembleUiModel(
        memo: Memo,
        rawDocument: MarkdownRenderDocument,
        rootPath: String?,
        imagePath: String?,
        imageMap: MediaLocations,
    ): MemoUiModel {
        val processedContent = memo.content
        val resolvedImages =
            imageContentResolver.resolveMemoImages(
                document = rawDocument,
                imageUrls = memo.imageUrls,
                rootPath = rootPath,
                imagePath = imagePath,
                imageMap = imageMap,
            )
        val renderDocument = resolvedImages.document
        val imageUrls = resolvedImages.imageUrls
        val presentationPlan =
            com.lomo.ui.component.markdown.buildMarkdownIrPresentationPlan(
                document = renderDocument,
                policy = com.lomo.ui.component.markdown.MarkdownPresentationPolicy.MEMO_CARD,
            )
        val shouldShowExpand =
            memo.isTruncatedPreview()
        val collapsedSummary =
            if (processedContent.isBlank()) {
                buildMemoCardCollapsedSummary(presentationPlan)
            } else {
                ""
            }

        return MemoUiModel(
            memo = memo,
            processedContent = processedContent,
            renderDocument = renderDocument,
            presentationPlan = presentationPlan,
            tags = memo.tags.toImmutableList(),
            imageUrls = imageUrls,
            shouldShowExpand = shouldShowExpand,
            collapsedSummary = collapsedSummary,
            reminders = memo.reminders.toImmutableList(),
        )
    }

    /**
     * Resolves gallery image URLs against workspace/image-directory storage without parsing or
     * rendering Markdown.
     */
    // Mapping a page must never open or decode every source. Coil requests only visible
    // and preheated tiles. Projected geometry is valid for the exact resolved source.
    internal fun mapGalleryPage(media: MemoMedia, page: PagingData<GalleryMemo>): PagingData<GalleryUiItem> =
        page.map(pageExecutor) { item ->
            val images = imageContentResolver.resolveProjectedImageUrls(
                item.imageUrls,
                media.rootDirectory,
                media.imageDirectory,
                media.imageMap,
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
                primaryImageGeometry = item.primaryImageGeometry?.takeIf { it.sourceKey == images.firstOrNull() },
            )
        }

    private fun resolveRawRenderDocument(memo: Memo, authority: WorkspaceAuthority?): MarkdownRenderDocument {
        val key = buildRawRenderKey(memo, authority)
        val ready = memo.previewRenderState as? MemoPreviewRenderState.Ready
        val document = ready?.document
            ?: rawRenderCache[key]?.takeIf { it.exactContent == memo.content }?.document
            ?: markdownWorkspaceRepository.renderMarkdown(memo.content)
        rawRenderCache.put(key, CachedRawRenderDocument(memo.content, document))
        return document
    }

    private companion object {
        private const val RENDER_PARALLELISM = 2
        private const val INITIAL_PARALLEL_PRECOMPUTE_COUNT = 6
        private const val DEFAULT_CACHE_SIZE = 512
    }
}

private fun buildRawRenderKey(memo: Memo, authority: WorkspaceAuthority?): RawRenderCacheKey = RawRenderCacheKey(
    workspaceId = authority?.workspaceId,
    generation = authority?.generation,
    memoId = memo.id,
    contentRevision = memo.contentRevision,
    contentKind = memo.contentKind,
    schemaVersion = MarkdownRenderDocument.SCHEMA_VERSION,
)

private fun Memo.renderInputs(
    rootPath: String?,
    imagePath: String?,
    imageMap: MediaLocations,
    authority: WorkspaceAuthority?,
): MemoUiRenderInputs = MemoUiRenderInputs(
    raw = buildRawRenderKey(this, authority),
    content = content,
    imageUrls = imageUrls.toList(),
    rootPath = rootPath,
    imagePath = imagePath,
    projectedCharCount = projectedCharCount,
    imageLocations = imageDependencies(
        imageUrls.toSet(),
        imageMap,
        rootPath,
        imagePath,
    ),
)

/**
 * A preview row hides the rest of its memo exactly when the store's UTF-16 char count of the whole
 * body exceeds the preview's own length; expanding is then the only way to reach the cut content.
 */
private fun Memo.isTruncatedPreview(): Boolean = contentKind == MemoContentKind.Preview &&
    projectedCharCount?.let { total -> total > content.length } == true

private data class RawRenderCacheKey(
    val workspaceId: String?,
    val generation: Long?,
    val memoId: String,
    val contentRevision: Long?,
    val contentKind: MemoContentKind,
    val schemaVersion: UInt,
)

private data class CachedRawRenderDocument(val exactContent: String, val document: MarkdownRenderDocument)

private data class MemoUiRenderInputs(
    val raw: RawRenderCacheKey,
    val content: String,
    val imageUrls: List<String>,
    val rootPath: String?,
    val imagePath: String?,
    val projectedCharCount: Long?,
    val imageLocations: Map<String, String>,
)

private data class CachedMemoUiModel(val inputs: MemoUiRenderInputs, val model: MemoUiModel) {
    fun reuseFor(memo: Memo, current: MemoUiRenderInputs): MemoUiModel? = when {
        inputs != current -> null

        model.memo == memo -> model

        else -> model.copy(
            memo = memo,
            tags = memo.tags.toImmutableList(),
            reminders = memo.reminders.toImmutableList(),
        )
    }
}
