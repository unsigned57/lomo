package com.lomo.app.provider

import androidx.collection.LruCache
import androidx.core.net.toUri
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.domain.model.ImageLocationIndex
import com.lomo.domain.model.ImageLocationQuery
import com.lomo.domain.model.ImageLocationSnapshot
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.MediaImageDescriptor
import com.lomo.domain.repository.MediaRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn

private data class MediaResolverState(
    val rawIndex: ImageLocationIndex? = null,
    val cachedIndex: CachingImageLocationIndex? = null,
    val locations: MediaLocations = MediaLocations(),
)

/** Shares the selected inventory view and immediate draft/commit location changes. */
class MediaResolver(repository: MediaRepository, scope: CoroutineScope) {
    val state: StateFlow<ImageLocationSnapshot> = repository.observeImageLocations()
        .stateIn(scope, appWhileSubscribed(), ImageLocationSnapshot.Loading)

    val imageMap: StateFlow<MediaLocations> = state
        .runningFold(MediaResolverState()) { previous, snapshot ->
            when (snapshot) {
                ImageLocationSnapshot.Loading, is ImageLocationSnapshot.Unavailable -> MediaResolverState()

                is ImageLocationSnapshot.Ready -> {
                    val raw = snapshot.index
                    val cached = when {
                        raw == null -> null
                        raw === previous.rawIndex -> previous.cachedIndex
                        else -> CachingImageLocationIndex(raw)
                    }
                    MediaResolverState(
                        rawIndex = raw,
                        cachedIndex = cached,
                        locations = MediaLocations(
                            overrides = snapshot.entries.mapKeys { (entryId, _) -> entryId.raw }
                                .mapValues { (_, descriptor) -> descriptor.displayLocation() },
                            index = cached,
                        ),
                    )
                }
            }
        }
        .map { it.locations }
        .stateIn(scope, appWhileSubscribed(), MediaLocations())
}

/** Retains the durable index lookup cache across override-only updates on the same inventory. */
private class CachingImageLocationIndex(private val delegate: ImageLocationIndex) : ImageLocationIndex {
    private val cache = LruCache<ImageLocationQuery, Map<MediaEntryId, MediaImageDescriptor>>(LOCATION_CACHE_SIZE)

    fun hasCached(query: ImageLocationQuery): Boolean = cache[query] != null

    override fun find(path: String, basename: Boolean): Map<MediaEntryId, MediaImageDescriptor> {
        val query = ImageLocationQuery(path, basename)
        return cache[query] ?: delegate.find(path, basename).also { cache.put(query, it) }
    }

    override fun findBatch(
        queries: List<ImageLocationQuery>,
    ): Map<ImageLocationQuery, Map<MediaEntryId, MediaImageDescriptor>> {
        val result = LinkedHashMap<ImageLocationQuery, Map<MediaEntryId, MediaImageDescriptor>>(queries.size)
        val missing = ArrayList<ImageLocationQuery>()
        for (query in queries) {
            val hit = cache[query]
            if (hit != null) {
                result[query] = hit
            } else {
                missing += query
            }
        }
        if (missing.isNotEmpty()) {
            val loaded = delegate.findBatch(missing)
            for (query in missing) {
                val entry = loaded[query].orEmpty()
                cache.put(query, entry)
                result[query] = entry
            }
        }
        return result
    }
}

/** The durable inventory stays behind page lookups. Only recent claims and draft receipts live here. */
data class MediaLocations(
    private val overrides: Map<String, String> = emptyMap(),
    private val index: ImageLocationIndex? = null,
) {
    private val lookup: CachingImageLocationIndex? =
        when (index) {
            null -> null
            is CachingImageLocationIndex -> index
            else -> CachingImageLocationIndex(index)
        }

    private val overridesByBasename = overrides.keys
        .filter { it.startsWith("media/") }
        .groupBy { it.substringAfterLast('/') }

    internal fun find(path: String, basename: Boolean, dedicatedRoot: Boolean): Map<String, String> =
        mergeClaims(path, basename, dedicatedRoot, lookup?.find(path, basename).orEmpty())

    internal fun hasMissing(queries: Collection<ImageLocationQuery>): Boolean {
        val inventory = lookup ?: return false
        return queries.any { !inventory.hasCached(it) }
    }

    internal fun prefetch(queries: Sequence<ImageLocationQuery>) {
        val inventory = lookup ?: return
        val distinct = queries.distinct().toList()
        if (distinct.isEmpty()) return
        for (batch in distinct.chunked(MEDIA_LOOKUP_BATCH_SIZE)) {
            inventory.findBatch(batch)
        }
    }

    private fun mergeClaims(
        path: String,
        basename: Boolean,
        dedicatedRoot: Boolean,
        claims: Map<MediaEntryId, MediaImageDescriptor>,
    ): Map<String, String> = buildMap {
        for ((id, descriptor) in claims) {
            put(id.raw, descriptor.displayLocation())
        }
        overrides[path]?.let { put(path, it) }
        if (basename && !dedicatedRoot) {
            overridesByBasename[path]?.forEach { key -> put(key, overrides.getValue(key)) }
        }
    }
}

private const val LOCATION_CACHE_SIZE = 2_048
private const val MEDIA_LOOKUP_BATCH_SIZE = 512
private const val CONTENT_ID_FRAGMENT_PREFIX = "lomo-cid="

private fun MediaImageDescriptor.displayLocation(): String {
    val identity = contentId?.takeIf { it.isNotBlank() } ?: return location.raw
    return location.raw.toUri().buildUpon().fragment("$CONTENT_ID_FRAGMENT_PREFIX$identity").build().toString()
}
