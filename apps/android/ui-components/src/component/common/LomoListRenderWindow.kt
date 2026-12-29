package com.lomo.ui.component.common

import androidx.compose.runtime.Immutable

/** Only retained exits change the mapping between lazy list ranks and the paging source. */
@Immutable
class LomoListRenderWindow(
    sourceItemCount: Int,
    private val startIndex: Int,
    sourceKeys: List<String>,
    renderKeys: List<String>,
) {
    private val retainedCount = renderKeys.size - sourceKeys.size
    val itemCount: Int = sourceItemCount + retainedCount
    private val renderedSourceRanks: List<Int?>

    init {
        require(startIndex >= 0 && sourceItemCount >= startIndex + sourceKeys.size) {
            "Source window must fit inside the source item count"
        }
        val ranks = HashMap<String, Int>(sourceKeys.size)
        sourceKeys.forEachIndexed { index, key -> ranks[key] = startIndex + index }
        require(retainedCount >= 0 && renderKeys.toSet().containsAll(ranks.keys)) {
            "Exit presentation must retain every source row"
        }
        renderedSourceRanks = renderKeys.map { ranks[it] }
    }

    fun sourceIndexAt(renderIndex: Int): Int? = when {
        renderIndex !in 0 until itemCount -> null
        renderIndex < startIndex -> renderIndex
        renderIndex < startIndex + renderedSourceRanks.size -> renderedSourceRanks[renderIndex - startIndex]
        else -> renderIndex - retainedCount
    }
}
