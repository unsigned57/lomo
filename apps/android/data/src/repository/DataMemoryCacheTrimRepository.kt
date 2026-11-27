package com.lomo.data.repository

import com.lomo.data.engine.ContentResolverPlatformDocumentsGateway
import com.lomo.data.engine.DataMemoPreviewCache
import com.lomo.data.engine.DirectRootDocumentsGateway
import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.domain.repository.MemoryCacheTrimRepository

internal class DataMemoryCacheTrimRepository(
    private val documents: PlatformDocumentsGateway,
    private val directDocuments: DirectRootDocumentsGateway,
    private val previewCache: DataMemoPreviewCache,
) : MemoryCacheTrimRepository {
    override fun trimCaches(aggressive: Boolean) {
        (documents as? ContentResolverPlatformDocumentsGateway)?.clearCaches()
        directDocuments.listingCache.clear()
        if (aggressive) {
            previewCache.clear()
        }
    }
}
