package com.lomo.ui.component.common

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import kotlin.math.roundToInt

private const val SCROLLABLE_SPAN_EPSILON = 1e-4f
private const val DRAG_ANCHOR_EPSILON = 1e-4f
private const val BOTTOM_EDGE_EPSILON = 1e-3f

internal data class LazyListScrollbarVisibleItem(val index: Int, val offset: Int, val size: Int)

internal data class LazyListScrollbarSnapshot(
    val totalItemsCount: Int,
    val viewportStartOffset: Int,
    val viewportEndOffset: Int,
    val beforeContentPadding: Int = 0,
    val afterContentPadding: Int = 0,
    val mainAxisItemSpacing: Int = 0,
    val canScrollBackward: Boolean,
    val canScrollForward: Boolean,
    val visibleItems: List<LazyListScrollbarVisibleItem>,
)

internal data class LazyListScrollbarDragAnchor(
    val totalItemsCount: Int,
    val anchorFraction: Float,
    val anchorTopProgress: Float,
    val maxTopProgress: Float,
) {
    fun targetForFraction(
        fraction: Float,
        scrollTargetItemsCount: Int = totalItemsCount,
        currentMetrics: LazyListScrollbarMetrics? = null,
    ): LazyListScrollTarget {
        if (totalItemsCount <= 0 || scrollTargetItemsCount <= 0) {
            return LazyListScrollTarget(index = 0, scrollOffsetPx = 0)
        }
        val safeFraction = fraction.coerceIn(0f, 1f)
        if (safeFraction <= DRAG_ANCHOR_EPSILON) {
            return LazyListScrollTarget(index = 0, scrollOffsetPx = 0)
        }
        val maxTargetIndex =
            (scrollTargetItemsCount - 1)
                .coerceAtMost(totalItemsCount - 1)
                .coerceAtLeast(0)
        if (safeFraction >= 1f - BOTTOM_EDGE_EPSILON && scrollTargetItemsCount >= totalItemsCount) {
            return resolveBottomEdgeTarget(
                lastIndex = totalItemsCount - 1,
                currentMetrics = currentMetrics,
            )
        }

        val targetContinuousIndex =
            interpolateContinuousIndex(safeFraction)
                .coerceIn(0f, (totalItemsCount.toFloat() - DRAG_ANCHOR_EPSILON).coerceAtLeast(0f))
        val rawTargetIndex = targetContinuousIndex.toInt().coerceIn(0, totalItemsCount - 1)
        if (rawTargetIndex > maxTargetIndex) {
            return LazyListScrollTarget(index = maxTargetIndex, scrollOffsetPx = 0)
        }
        val intraFraction = (targetContinuousIndex - rawTargetIndex).coerceIn(0f, 1f)
        val targetStridePx = currentMetrics?.visibleItemStridePx(rawTargetIndex)
        val intraOffsetPx =
            if (targetStridePx != null && targetStridePx > 0) {
                (intraFraction * targetStridePx)
                    .roundToInt()
                    .coerceIn(0, (targetStridePx - 1).coerceAtLeast(0))
            } else {
                0
            }
        return LazyListScrollTarget(index = rawTargetIndex, scrollOffsetPx = intraOffsetPx)
    }

    private fun interpolateContinuousIndex(safeFraction: Float): Float = if (safeFraction <= anchorFraction) {
        if (anchorFraction <= DRAG_ANCHOR_EPSILON) {
            0f
        } else {
            (safeFraction / anchorFraction) * anchorTopProgress
        }
    } else {
        val remainingFraction = 1f - anchorFraction
        if (remainingFraction <= DRAG_ANCHOR_EPSILON) {
            maxTopProgress
        } else {
            anchorTopProgress +
                ((safeFraction - anchorFraction) / remainingFraction) *
                (maxTopProgress - anchorTopProgress)
        }
    }

    private fun resolveBottomEdgeTarget(
        lastIndex: Int,
        currentMetrics: LazyListScrollbarMetrics?,
    ): LazyListScrollTarget {
        val lastItemSizePx = currentMetrics?.visibleItemSizePx(lastIndex)
        val bottomOffsetPx =
            if (lastItemSizePx != null && currentMetrics.viewportSizePx > 0) {
                (lastItemSizePx - currentMetrics.viewportSizePx).coerceAtLeast(0)
            } else {
                0
            }
        return LazyListScrollTarget(index = lastIndex, scrollOffsetPx = bottomOffsetPx)
    }
}

internal data class LazyListScrollbarMetrics(
    val totalItemsCount: Int,
    val scrollTargetItemsCount: Int = totalItemsCount,
    val viewportSizePx: Int,
    val firstProgress: Float = 0f,
    val effectiveVisibleSpan: Float,
    val scrollFraction: Float,
    val mainAxisItemSpacing: Int = 0,
    val visibleItems: List<LazyListScrollbarVisibleItem> = emptyList(),
) {
    fun createDragAnchor(): LazyListScrollbarDragAnchor {
        val maxContinuousTop = (totalItemsCount.toFloat() - DRAG_ANCHOR_EPSILON).coerceAtLeast(0f)
        val estimatedEndTop =
            (totalItemsCount.toFloat() - effectiveVisibleSpan.coerceAtLeast(0f))
                .coerceIn(0f, maxContinuousTop)
        val safeAnchorTop = firstProgress.coerceIn(0f, maxContinuousTop)
        return LazyListScrollbarDragAnchor(
            totalItemsCount = totalItemsCount,
            anchorFraction = scrollFraction.coerceIn(0f, 1f),
            anchorTopProgress = safeAnchorTop,
            maxTopProgress = maxOf(safeAnchorTop, estimatedEndTop),
        )
    }

    fun targetForFraction(fraction: Float): LazyListScrollTarget = createDragAnchor().targetForFraction(
        fraction = fraction,
        scrollTargetItemsCount = scrollTargetItemsCount,
        currentMetrics = this,
    )

    internal fun visibleItemSizePx(index: Int): Int? {
        val item = visibleItems.firstOrNull { it.index == index } ?: return null
        return item.size.takeIf { it > 0 }
    }

    internal fun visibleItemStridePx(index: Int): Int? {
        val size = visibleItemSizePx(index) ?: return null
        val trailingSpacing = if (index < totalItemsCount - 1) mainAxisItemSpacing.coerceAtLeast(0) else 0
        return (size + trailingSpacing).coerceAtLeast(1)
    }
}

internal class LazyListScrollbarEstimator {
    fun update(
        snapshot: LazyListScrollbarSnapshot,
        totalItemsCountOverride: Int? = null,
        scrollTargetItemsCountOverride: Int? = null,
    ): LazyListScrollbarMetrics? {
        val totalItemsCount =
            resolveEffectiveTotalItemsCount(
                snapshotTotalItemsCount = snapshot.totalItemsCount,
                totalItemsCountOverride = totalItemsCountOverride,
            )
        val rawViewportSize =
            (snapshot.viewportEndOffset - snapshot.viewportStartOffset).coerceAtLeast(0)
        if (snapshot.visibleItems.isEmpty() || rawViewportSize <= 0 || totalItemsCount <= 0) {
            return null
        }
        val canScrollForward = snapshot.canScrollForward || totalItemsCount > snapshot.totalItemsCount
        if (!snapshot.canScrollBackward && !canScrollForward) {
            return null
        }

        val contentBounds = resolveContentBounds(snapshot)
        val contentViewportSize = (contentBounds.endOffset - contentBounds.startOffset).coerceAtLeast(1)
        val itemSpacing = snapshot.mainAxisItemSpacing.coerceAtLeast(0)

        val firstVisible =
            findFirstContentItem(
                visibleItems = snapshot.visibleItems,
                contentStartOffset = contentBounds.startOffset,
                totalItemsCount = totalItemsCount,
                itemSpacing = itemSpacing,
            )
        val firstStridePx = resolveItemStridePx(firstVisible, totalItemsCount, itemSpacing)
        val firstScrolledPx = (contentBounds.startOffset - firstVisible.offset).coerceIn(0, firstStridePx)
        val firstProgress =
            firstVisible.index.coerceAtLeast(0).toFloat() +
                firstScrolledPx.toFloat() / firstStridePx.toFloat()

        val lastVisible =
            findLastContentItem(
                visibleItems = snapshot.visibleItems,
                contentEndOffset = contentBounds.endOffset,
            )
        val lastStridePx = resolveItemStridePx(lastVisible, totalItemsCount, itemSpacing)
        val lastVisiblePx = (contentBounds.endOffset - lastVisible.offset).coerceIn(0, lastStridePx)
        val lastProgress =
            lastVisible.index.coerceAtLeast(0).toFloat() +
                lastVisiblePx.toFloat() / lastStridePx.toFloat()

        val itemsAbove = firstProgress.coerceAtLeast(0f)
        val itemsBelow = (totalItemsCount.toFloat() - lastProgress).coerceAtLeast(0f)
        val scrollableSpan = itemsAbove + itemsBelow
        val rawFraction =
            if (scrollableSpan <= SCROLLABLE_SPAN_EPSILON) {
                if (!snapshot.canScrollBackward) 0f else 1f
            } else {
                (itemsAbove / scrollableSpan).coerceIn(0f, 1f)
            }
        val boundaryFraction =
            resolveLazyListThumbFractionAtBoundaries(
                rawFraction = rawFraction,
                canScrollBackward = snapshot.canScrollBackward,
                canScrollForward = canScrollForward,
            )
        val effectiveSpan = (lastProgress - firstProgress).coerceAtLeast(0f)

        return LazyListScrollbarMetrics(
            totalItemsCount = totalItemsCount,
            scrollTargetItemsCount =
            resolveScrollTargetItemsCount(
                totalItemsCount = totalItemsCount,
                scrollTargetItemsCountOverride = scrollTargetItemsCountOverride,
            ),
            viewportSizePx = contentViewportSize,
            firstProgress = firstProgress,
            effectiveVisibleSpan = effectiveSpan,
            scrollFraction = boundaryFraction,
            mainAxisItemSpacing = itemSpacing,
            visibleItems = snapshot.visibleItems,
        )
    }

    /** Allocation-free scroll fraction for high-frequency scroll frames; full metrics are built on drag only. */
    fun estimateScrollFraction(
        layoutInfo: LazyListLayoutInfo,
        canScrollBackward: Boolean,
        canScrollForward: Boolean,
        totalItemsCountOverride: Int? = null,
    ): Float? {
        val visibleItems = layoutInfo.visibleItemsInfo
        val totalItemsCount =
            resolveEffectiveTotalItemsCount(
                snapshotTotalItemsCount = layoutInfo.totalItemsCount,
                totalItemsCountOverride = totalItemsCountOverride,
            )
        val rawViewportSize = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).coerceAtLeast(0)
        if (visibleItems.isEmpty() || rawViewportSize <= 0 || totalItemsCount <= 0) {
            return null
        }
        val effectiveForward = canScrollForward || totalItemsCount > layoutInfo.totalItemsCount
        if (!canScrollBackward && !effectiveForward) {
            return null
        }
        val beforePadding = layoutInfo.beforeContentPadding.coerceAtLeast(0)
        val afterPadding = layoutInfo.afterContentPadding.coerceAtLeast(0)
        val candidateStart = layoutInfo.viewportStartOffset + beforePadding
        val candidateEnd = layoutInfo.viewportEndOffset - afterPadding
        val startOffset = if (candidateEnd > candidateStart) candidateStart else layoutInfo.viewportStartOffset
        val endOffset = if (candidateEnd > candidateStart) candidateEnd else layoutInfo.viewportEndOffset
        val itemSpacing = layoutInfo.mainAxisItemSpacing.coerceAtLeast(0)

        val firstVisible = findFirstContentLayoutItem(visibleItems, startOffset, totalItemsCount, itemSpacing)
        val firstStridePx =
            resolveLayoutItemStridePx(
                firstVisible.index,
                firstVisible.size,
                totalItemsCount,
                itemSpacing,
            )
        val firstScrolledPx = (startOffset - firstVisible.offset).coerceIn(0, firstStridePx)
        val firstProgress =
            firstVisible.index.coerceAtLeast(0).toFloat() + firstScrolledPx.toFloat() / firstStridePx.toFloat()

        val lastVisible = findLastContentLayoutItem(visibleItems, endOffset)
        val lastStridePx = resolveLayoutItemStridePx(lastVisible.index, lastVisible.size, totalItemsCount, itemSpacing)
        val lastVisiblePx = (endOffset - lastVisible.offset).coerceIn(0, lastStridePx)
        val lastProgress =
            lastVisible.index.coerceAtLeast(0).toFloat() + lastVisiblePx.toFloat() / lastStridePx.toFloat()

        val itemsAbove = firstProgress.coerceAtLeast(0f)
        val itemsBelow = (totalItemsCount.toFloat() - lastProgress).coerceAtLeast(0f)
        val scrollableSpan = itemsAbove + itemsBelow
        val rawFraction =
            if (scrollableSpan <= SCROLLABLE_SPAN_EPSILON) {
                if (!canScrollBackward) 0f else 1f
            } else {
                (itemsAbove / scrollableSpan).coerceIn(0f, 1f)
            }
        return resolveLazyListThumbFractionAtBoundaries(
            rawFraction = rawFraction,
            canScrollBackward = canScrollBackward,
            canScrollForward = effectiveForward,
        )
    }
}

private fun resolveLayoutItemStridePx(index: Int, size: Int, totalItemsCount: Int, itemSpacing: Int): Int {
    val trailingSpacing = if (index < totalItemsCount - 1) itemSpacing else 0
    return (size + trailingSpacing).coerceAtLeast(1)
}

private fun findFirstContentLayoutItem(
    visibleItems: List<androidx.compose.foundation.lazy.LazyListItemInfo>,
    contentStartOffset: Int,
    totalItemsCount: Int,
    itemSpacing: Int,
): androidx.compose.foundation.lazy.LazyListItemInfo {
    for (i in visibleItems.indices) {
        val item = visibleItems[i]
        val stride =
            resolveLayoutItemStridePx(
                item.index,
                item.size,
                totalItemsCount,
                itemSpacing,
            )
        if (item.size > 0 && item.offset + stride > contentStartOffset) {
            return item
        }
    }
    for (i in visibleItems.indices) {
        val item = visibleItems[i]
        val stride =
            resolveLayoutItemStridePx(
                item.index,
                item.size,
                totalItemsCount,
                itemSpacing,
            )
        if (item.offset + stride > contentStartOffset) {
            return item
        }
    }
    return visibleItems.last()
}

private fun findLastContentLayoutItem(
    visibleItems: List<androidx.compose.foundation.lazy.LazyListItemInfo>,
    contentEndOffset: Int,
): androidx.compose.foundation.lazy.LazyListItemInfo {
    for (i in visibleItems.lastIndex downTo 0) {
        val item = visibleItems[i]
        if (item.size > 0 && item.offset < contentEndOffset) {
            return item
        }
    }
    for (i in visibleItems.lastIndex downTo 0) {
        val item = visibleItems[i]
        if (item.offset < contentEndOffset) {
            return item
        }
    }
    return visibleItems.first()
}

private data class ContentViewportBounds(val startOffset: Int, val endOffset: Int)

private fun resolveContentBounds(snapshot: LazyListScrollbarSnapshot): ContentViewportBounds {
    val beforePadding = snapshot.beforeContentPadding.coerceAtLeast(0)
    val afterPadding = snapshot.afterContentPadding.coerceAtLeast(0)
    val candidateStart = snapshot.viewportStartOffset + beforePadding
    val candidateEnd = snapshot.viewportEndOffset - afterPadding
    return if (candidateEnd > candidateStart) {
        ContentViewportBounds(startOffset = candidateStart, endOffset = candidateEnd)
    } else {
        ContentViewportBounds(startOffset = snapshot.viewportStartOffset, endOffset = snapshot.viewportEndOffset)
    }
}

private fun resolveItemStridePx(item: LazyListScrollbarVisibleItem, totalItemsCount: Int, itemSpacing: Int): Int {
    val trailingSpacing = if (item.index < totalItemsCount - 1) itemSpacing else 0
    return (item.size + trailingSpacing).coerceAtLeast(1)
}

private fun findFirstContentItem(
    visibleItems: List<LazyListScrollbarVisibleItem>,
    contentStartOffset: Int,
    totalItemsCount: Int,
    itemSpacing: Int,
): LazyListScrollbarVisibleItem = visibleItems.firstOrNull { item ->
    item.size > 0 && item.offset + resolveItemStridePx(item, totalItemsCount, itemSpacing) > contentStartOffset
} ?: visibleItems.firstOrNull { item ->
    item.offset + resolveItemStridePx(item, totalItemsCount, itemSpacing) > contentStartOffset
} ?: visibleItems.last()

private fun findLastContentItem(
    visibleItems: List<LazyListScrollbarVisibleItem>,
    contentEndOffset: Int,
): LazyListScrollbarVisibleItem = visibleItems.lastOrNull { item ->
    item.size > 0 && item.offset < contentEndOffset
} ?: visibleItems.lastOrNull { item ->
    item.offset < contentEndOffset
} ?: visibleItems.first()

private fun resolveEffectiveTotalItemsCount(snapshotTotalItemsCount: Int, totalItemsCountOverride: Int?): Int = maxOf(
    snapshotTotalItemsCount.coerceAtLeast(0),
    totalItemsCountOverride?.coerceAtLeast(0) ?: 0,
)

private fun resolveScrollTargetItemsCount(totalItemsCount: Int, scrollTargetItemsCountOverride: Int?): Int =
    (scrollTargetItemsCountOverride ?: totalItemsCount)
        .coerceAtLeast(0)
        .coerceAtMost(totalItemsCount)

internal fun LazyListLayoutInfo.toLazyListScrollbarSnapshot(
    canScrollBackward: Boolean,
    canScrollForward: Boolean,
): LazyListScrollbarSnapshot = LazyListScrollbarSnapshot(
    totalItemsCount = totalItemsCount,
    viewportStartOffset = viewportStartOffset,
    viewportEndOffset = viewportEndOffset,
    beforeContentPadding = beforeContentPadding,
    afterContentPadding = afterContentPadding,
    mainAxisItemSpacing = mainAxisItemSpacing,
    canScrollBackward = canScrollBackward,
    canScrollForward = canScrollForward,
    visibleItems =
    visibleItemsInfo.map { item ->
        LazyListScrollbarVisibleItem(
            index = item.index,
            offset = item.offset,
            size = item.size,
        )
    },
)
