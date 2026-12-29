package com.lomo.app.feature.gallery

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberConstraintsSizeResolver
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.app.feature.image.lomoSizedImageRequest
import com.lomo.app.presentation.markdown.MemoVideoPoster
import com.lomo.app.util.isVideoAttachment
import com.lomo.domain.model.ImagePreviewTier
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.ui.benchmark.benchmarkAnchor
import com.lomo.ui.component.image.ImageLayoutRatios
import com.lomo.ui.component.image.RetainedAsyncImage
import com.lomo.ui.component.image.imagePreviewTier
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.util.LocalAppHapticFeedback
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import kotlin.math.roundToInt

private val GALLERY_GRID_ITEM_SPACING = 8.dp
private val GALLERY_GRID_CELL_SHAPE = AppShapes.LargeIncreased
private const val GALLERY_MOSAIC_CONTENT_TYPE = "gallery-mosaic"

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GalleryGridContent(
    memos: List<GalleryUiItem>,
    onItemAccess: (Int) -> Unit,
    contentPadding: PaddingValues,
    onCellClick: (GallerySelection) -> Unit,
    onShowMenu: (GalleryUiItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val memoIndexById = remember(memos) {
        buildMap(memos.size) { memos.forEachIndexed { index, item -> put(item.memoId, index) } }
    }
    val ratios = remember(memos) {
        val known = mutableStateMapOf<String, Float>()
        for (item in memos) {
            val ratio = item.primaryImageGeometry?.aspectRatio
                ?: item.imageUrls.firstOrNull()?.let(ImageLayoutRatios::get)
            if (ratio != null) known[item.memoId] = ratio
        }
        known
    }
    val aspectByMemoId = ratios.toMap()
    val mosaicPlanner = remember { IncrementalGalleryMosaicPlanner() }
    val decodeDispatcher = koinInject<DispatcherProvider>().default
    val layout =
        remember(mosaicPlanner, memos, aspectByMemoId) {
            mosaicPlanner.plan(memos, aspectByMemoId)
        }
    val cellContext =
        remember(memos, onCellClick, onShowMenu, decodeDispatcher) {
            GalleryMosaicCellContext(
                itemForId = { id -> memos[memoIndexById.getValue(id)] },
                onDecoded = { id, source, ratio ->
                    if (ratio.isFinite() && ratio > 0f && id !in ratios) {
                        ImageLayoutRatios.record(source, ratio)
                        ratios[id] = ratio
                    }
                },
                decodeDispatcher = decodeDispatcher,
                onCellClick = { id, image ->
                    onCellClick(GallerySelection(id, memoIndexById.getValue(id), image))
                },
                onShowMenu = onShowMenu,
            )
        }

    val listState = rememberLazyListState()
    GalleryGridPreheatEffect(
        bands = layout,
        listState = listState,
    )
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        state = listState,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(GALLERY_GRID_ITEM_SPACING),
    ) {
        items(
            items = layout,
            key = { mosaicLayout -> mosaicLayout.key },
            contentType = { GALLERY_MOSAIC_CONTENT_TYPE },
        ) { mosaicLayout ->
            LaunchedEffect(mosaicLayout, memoIndexById) {
                val first = galleryBandFirstPagingIndex(mosaicLayout, memoIndexById)
                val last = galleryBandPagingIndex(mosaicLayout, memoIndexById)
                onItemAccess(first)
                if (last != first) onItemAccess(last)
            }
            GalleryMosaicBand(
                mosaicLayout = mosaicLayout,
                cellContext = cellContext,
            )
        }
    }
}

private data class GalleryMosaicCellContext(
    val itemForId: (String) -> GalleryUiItem,
    val onDecoded: (String, String, Float) -> Unit,
    val decodeDispatcher: CoroutineDispatcher,
    val onCellClick: (memoId: String, imageIndex: Int) -> Unit,
    val onShowMenu: (GalleryUiItem) -> Unit,
)

@Composable
private fun GalleryMosaicBand(
    mosaicLayout: GalleryMosaicLayout,
    cellContext: GalleryMosaicCellContext,
    modifier: Modifier = Modifier,
) {
    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            mosaicLayout.tiles.forEach { tile ->
                key(tile.memoId) {
                    GalleryMosaicCell(
                        cellContext = cellContext,
                        tile = tile,
                    )
                }
            }
        },
    ) { measurables, constraints ->
        val spacingPx = GALLERY_GRID_ITEM_SPACING.roundToPx()
        val layoutWidth = constraints.galleryMosaicWidth()
        // Round shared edges, so the last tile reaches the far inset at every density.
        val pitch = (layoutWidth + spacingPx).toFloat() / GALLERY_MOSAIC_COLUMN_COUNT
        fun edge(unit: Int) = (unit * pitch).roundToInt()
        fun span(start: Int, length: Int) = (edge(start + length) - edge(start) - spacingPx).coerceAtLeast(0)

        val placeables = measurables.mapIndexed { index, measurable ->
            val tile = mosaicLayout.tiles[index]
            measurable.measure(
                Constraints.fixed(span(tile.column, tile.columnSpan), span(tile.row, tile.rowSpan)),
            )
        }
        layout(layoutWidth, constraints.galleryMosaicHeight(span(0, mosaicLayout.rowCount))) {
            placeables.forEachIndexed { index, placeable ->
                val tile = mosaicLayout.tiles[index]
                placeable.placeRelative(edge(tile.column), edge(tile.row))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GalleryMosaicCell(
    cellContext: GalleryMosaicCellContext,
    tile: GalleryMosaicTile,
    modifier: Modifier = Modifier,
) {
    val item = cellContext.itemForId(tile.memoId)
    val haptic = LocalAppHapticFeedback.current
    val imageUrls = item.imageUrls
    if (imageUrls.isEmpty()) return
    val onCellClick = cellContext.onCellClick
    val onShowMenu = cellContext.onShowMenu
    val geometry = item.primaryImageGeometry
    val thumbHashBitmap = if (geometry == null || geometry.thumbHash.isEmpty()) {
        null
    } else {
        key(geometry, cellContext.decodeDispatcher) {
            val cached = remember { peekThumbHashBitmap(geometry.thumbHash) }
            cached ?: produceState<ImageBitmap?>(initialValue = null) {
                value = withContext(cellContext.decodeDispatcher) { decodeThumbHashBitmap(geometry.thumbHash) }
            }.value
        }
    }

    val primaryPlaceholderColor =
        geometry?.placeholderArgb?.let(::Color)
            ?: MaterialTheme.colorScheme.surfaceContainerHigh
    val fallbackContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh

    val pager = if (imageUrls.size > 1) rememberPagerState { imageUrls.size } else null
    Box(
        modifier = modifier
            .benchmarkAnchor(BenchmarkAnchorContract.galleryCell(item.memoId))
            .clip(GALLERY_GRID_CELL_SHAPE)
            .combinedClickable(
                onClick = { onCellClick(item.memoId, (pager?.currentPage ?: 0).coerceAtMost(imageUrls.lastIndex)) },
                onLongClick = {
                    haptic.longPress()
                    onShowMenu(item)
                },
            ),
    ) {
        if (pager == null) {
            GalleryGridImage(
                memoId = item.memoId,
                imageUrl = tile.firstImageUrl,
                imageIndex = 0,
                placeholderColor = primaryPlaceholderColor,
                thumbHashBitmap = thumbHashBitmap,
                onDecoded = cellContext.onDecoded,
            )
        } else {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
                GalleryGridImage(
                    memoId = item.memoId,
                    imageUrl = imageUrls[page],
                    imageIndex = page,
                    placeholderColor = if (page == 0) primaryPlaceholderColor else fallbackContainerColor,
                    thumbHashBitmap = if (page == 0) thumbHashBitmap else null,
                    onDecoded = cellContext.onDecoded,
                )
            }
            Surface(
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                shape = AppShapes.Full,
                color = Color.Black.copy(alpha = 0.45f),
            ) {
                LomoIcon(
                    icon = LomoIcons.PhotoLibrary,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.padding(6.dp).size(16.dp),
                )
            }
        }
    }
}

private fun Constraints.galleryMosaicWidth(): Int = if (maxWidth == Constraints.Infinity) {
    minWidth
} else {
    maxWidth
}

private fun Constraints.galleryMosaicHeight(layoutHeight: Int): Int = if (maxHeight == Constraints.Infinity) {
    layoutHeight.coerceAtLeast(minHeight)
} else {
    layoutHeight.coerceIn(minHeight, maxHeight)
}

@Composable
private fun GalleryGridImage(
    memoId: String,
    imageUrl: String,
    imageIndex: Int,
    placeholderColor: Color,
    thumbHashBitmap: ImageBitmap?,
    onDecoded: (String, String, Float) -> Unit,
) {
    if (imageUrl.isVideoAttachment()) {
        MemoVideoPoster(imageUrl, Modifier.fillMaxSize())
        return
    }
    val sizeResolver = rememberConstraintsSizeResolver()
    val context = LocalContext.current
    var isLoaded by remember(imageUrl) { mutableStateOf(false) }
    val model = remember(imageUrl, context, sizeResolver) {
        lomoSizedImageRequest(context, imageUrl) {
            size(sizeResolver)
            imagePreviewTier(ImagePreviewTier.Grid)
        }
    }
    Box(
        modifier =
        Modifier
            .fillMaxSize()
            .then(
                if (isLoaded) {
                    Modifier.benchmarkAnchor(BenchmarkAnchorContract.GALLERY_IMAGE_READY)
                } else {
                    Modifier.background(placeholderColor)
                },
            ),
    ) {
        if (!isLoaded && thumbHashBitmap != null) {
            Image(
                bitmap = thumbHashBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        RetainedAsyncImage(
            model = model,
            retentionKey = imageUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            onState = { state ->
                if (state is AsyncImagePainter.State.Success) {
                    isLoaded = true
                    if (imageIndex == 0) {
                        val image = state.result.image
                        onDecoded(memoId, imageUrl, image.width.toFloat() / image.height)
                    }
                }
            },
            modifier =
            Modifier
                .fillMaxSize()
                .then(sizeResolver)
                .rememberGallerySharedElementModifier(
                    memoId = memoId,
                    imageIndex = imageIndex,
                ),
        )
    }
}

@Composable
private fun Modifier.rememberGallerySharedElementModifier(memoId: String, imageIndex: Int): Modifier {
    val sharedTransitionScope = com.lomo.ui.util.LocalSharedTransitionScope.current
    val animatedVisibilityScope = com.lomo.ui.util.LocalAnimatedVisibilityScope.current

    @OptIn(ExperimentalSharedTransitionApi::class)
    return if (sharedTransitionScope != null && animatedVisibilityScope != null) {
        with(sharedTransitionScope) {
            sharedElement(
                rememberSharedContentState(key = gallerySharedElementKey(memoId, imageIndex)),
                animatedVisibilityScope = animatedVisibilityScope,
            )
        }
    } else {
        this
    }
}
