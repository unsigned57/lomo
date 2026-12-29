package com.lomo.data.repository

import com.lomo.data.engine.ContentResolverPlatformDocumentsGateway
import com.lomo.data.engine.DataMemoPreviewCache
import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.data.engine.SafDirectoryPages
import com.lomo.domain.repository.MemoryCacheTrimRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber

internal class DataMemoryCacheTrimRepository(
    private val documents: PlatformDocumentsGateway,
    private val previewCache: DataMemoPreviewCache,
    private val mountedPages: SafDirectoryPages,
    private val applicationScope: CoroutineScope,
) : MemoryCacheTrimRepository {
    override fun trimCaches(aggressive: Boolean) {
        if (aggressive) {
            previewCache.clear()
        }
        applicationScope.launch {
            try {
                // Keep persistent L2 SAF handle rows in store.db across trims; they hold no JVM heap.
                (documents as? ContentResolverPlatformDocumentsGateway)?.clearCaches(
                    includePersistentHandles = false,
                )
                if (aggressive) {
                    mountedPages.clear()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
                // behavior-contract: silent-result-ok: trim cleanup is best-effort
            } catch (failure: Exception) {
                Timber.w(failure, "Failed to trim document caches asynchronously")
            }
        }
    }
}
