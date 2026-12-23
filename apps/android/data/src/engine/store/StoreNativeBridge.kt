package com.lomo.data.engine.store

import com.lomo.nativebridge.StoreGalleryPage as BridgeGalleryPage
import com.lomo.nativebridge.StoreMemoPage as BridgeMemoPage
import com.lomo.nativebridge.StoreMemoQuery as BridgeMemoQuery
import com.lomo.nativebridge.StoreMemoSnapshot as BridgeMemoSnapshot
import com.lomo.nativebridge.StorePageCursor as BridgePageCursor
import com.lomo.nativebridge.StoreRebuildResult as BridgeRebuildResult
import com.lomo.nativebridge.StoreSidebarProjection as BridgeSidebarProjection

internal interface StoreNativeBridge {
    fun queryMemos(
        query: BridgeMemoQuery,
        cursor: BridgePageCursor?,
        pageSize: UInt,
        startMemoId: String?,
        backward: Boolean,
    ): BridgeMemoPage

    fun queryGalleryPage(
        cursor: BridgePageCursor?,
        pageSize: UInt,
        startMemoId: String?,
        backward: Boolean,
    ): BridgeGalleryPage

    fun getMemo(memoId: String): BridgeMemoSnapshot?

    /** Counts the exact query predicate without transferring page rows. */
    fun queryCount(query: BridgeMemoQuery): ULong

    fun sidebarProjection(): BridgeSidebarProjection

    fun startRebuild(batchSize: UInt): BridgeRebuildResult
}
