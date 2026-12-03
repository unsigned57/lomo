package com.lomo.data.repository

import com.lomo.data.engine.ContentResolverPlatformDocumentsGateway
import com.lomo.data.engine.DataMemoPreviewCache
import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.data.engine.SafDirectoryPages
import com.lomo.domain.repository.MemoryCacheTrimRepository

internal class DataMemoryCacheTrimRepository(
    private val documents: PlatformDocumentsGateway,
    private val previewCache: DataMemoPreviewCache,
    private val mountedPages: SafDirectoryPages,
) : MemoryCacheTrimRepository {
    override fun trimCaches(aggressive: Boolean) {
        (documents as? ContentResolverPlatformDocumentsGateway)?.clearCaches()
        mountedPages.clear()
        if (aggressive) {
            previewCache.clear()
        }
    }
}
