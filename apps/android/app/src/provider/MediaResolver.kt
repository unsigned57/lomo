package com.lomo.app.provider

import android.net.Uri
import androidx.collection.LruCache
import androidx.core.net.toUri
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.domain.model.ImageLocationIndex
import com.lomo.domain.model.ImageLocationQuery
import com.lomo.domain.model.ImageLocationSnapshot
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.MediaImageDescriptor
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.usecase.DefaultDispatcherProvider
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Shares the selected inventory view and immediate draft/commit location changes. */
open class MediaResolver(
    repository: MediaRepository,
    dispatcherProvider: DispatcherProvider = DefaultDispatcherProvider(),
) {
    // behavior-contract: unmanaged-scope-ok: process-lifetime app-scoped image resolution
    private val scope = CoroutineScope(SupervisorJob() + dispatcherProvider.default)

    val state: StateFlow<ImageLocationSnapshot> = repository.observeImageLocations()
        .stateIn(scope, appWhileSubscribed(), ImageLocationSnapshot.Loading)

    open val imageMap: StateFlow<MediaLocations> = state.map { snapshot ->
        when (snapshot) {
            ImageLocationSnapshot.Loading, is ImageLocationSnapshot.Unavailable -> MediaLocations()

            is ImageLocationSnapshot.Ready -> MediaLocations(
                snapshot.entries.mapKeys { (entryId, _) -> entryId.raw }
                    .mapValues { (_, descriptor) -> descriptor.toContentKeyedUri() },
                snapshot.index,
            )
        }
    }.stateIn(scope, appWhileSubscribed(), MediaLocations())
}

/** The durable inventory stays behind page lookups. Only recent claims and draft receipts live here. */
data class MediaLocations(
    private val overrides: Map<String, Uri> = emptyMap(),
    private val index: ImageLocationIndex? = null,
) {
    private data class Query(val path: String, val basename: Boolean, val dedicatedRoot: Boolean)

    private val resolved = LruCache<Query, Map<String, Uri>>(2_048)
    private val overridesByBasename = overrides.keys
        .filter { it.startsWith("media/") }
        .groupBy { it.substringAfterLast('/') }

    internal fun find(path: String, basename: Boolean, dedicatedRoot: Boolean): Map<String, Uri> {
        val query = Query(path, basename, dedicatedRoot)
        return resolved[query] ?: rememberClaims(query, index?.find(path, basename).orEmpty())
    }

    internal fun prefetch(queries: Sequence<ImageLocationQuery>, dedicatedRoot: Boolean) {
        val inventory = index ?: return
        val missing = queries.distinct().filter { resolved[Query(it.path, it.basename, dedicatedRoot)] == null }
        for (batch in missing.chunked(MEDIA_LOOKUP_BATCH_SIZE)) {
            val claims = inventory.findBatch(batch)
            for (query in batch) {
                rememberClaims(Query(query.path, query.basename, dedicatedRoot), claims[query].orEmpty())
            }
        }
    }

    private fun rememberClaims(query: Query, claims: Map<MediaEntryId, MediaImageDescriptor>): Map<String, Uri> =
        buildMap {
            for ((id, descriptor) in claims) {
                put(id.raw, descriptor.toContentKeyedUri())
            }
            overrides[query.path]?.let { put(query.path, it) }
            if (query.basename && !query.dedicatedRoot) {
                overridesByBasename[query.path]?.forEach { key -> put(key, overrides.getValue(key)) }
            }
        }.also { resolved.put(query, it) }
}

private const val MEDIA_LOOKUP_BATCH_SIZE = 512
private const val CONTENT_ID_FRAGMENT_PREFIX = "lomo-cid="

private fun MediaImageDescriptor.toContentKeyedUri(): Uri {
    val base = location.raw.toUri()
    val identity = contentId?.takeIf { it.isNotBlank() } ?: return base
    return base.buildUpon().fragment("$CONTENT_ID_FRAGMENT_PREFIX$identity").build()
}
