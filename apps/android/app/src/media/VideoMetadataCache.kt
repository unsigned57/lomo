package com.lomo.app.media

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.collection.LruCache
import androidx.core.net.toUri
import com.lomo.domain.model.MediaClass
import com.lomo.domain.repository.MediaSourceResolver
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

internal sealed interface VideoPreview {
    data object Unavailable : VideoPreview
    data class Cover(val resolvedUri: String, val durationMs: Long?) : VideoPreview
}

/** Each workspace owns its own cache. Scrolling must never download a remote video. */
internal class VideoMetadataCache(
    private val resolver: MediaSourceResolver,
    dispatchers: DispatcherProvider,
    private val duration: (String) -> Long?,
) {
    private val cache = LruCache<String, VideoPreview.Cover>(MAX_CACHED_VIDEOS)
    private val probes = dispatchers.io.limitedParallelism(MAX_CONCURRENT_PROBES)

    fun peek(source: String): VideoPreview.Cover? = cache[source]

    suspend fun load(source: String): VideoPreview {
        if (source.isRemoteMedia()) return VideoPreview.Unavailable
        return withContext(probes) {
            cache[source]?.let { return@withContext it }
            try {
                val uri = resolver.resolvePlayback(
                    source,
                    MediaClass.VIDEO,
                ) ?: return@withContext VideoPreview.Unavailable
                val cover = readCover(uri)
                cache.put(source, cover)
                cover
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.w(error, "Video cover unavailable")
                VideoPreview.Unavailable
            }
        }
    }

    private fun readCover(uri: String): VideoPreview.Cover = try {
        VideoPreview.Cover(uri, duration(uri)?.takeIf { it > 0L })
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalArgumentException) {
        coverWithoutDuration(uri, failure)
    } catch (failure: IllegalStateException) {
        coverWithoutDuration(uri, failure)
    }

    private fun coverWithoutDuration(uri: String, failure: Exception): VideoPreview.Cover {
        Timber.d(failure, "Video duration unavailable")
        return VideoPreview.Cover(uri, durationMs = null)
    }

    private companion object {
        const val MAX_CACHED_VIDEOS = 128
        const val MAX_CONCURRENT_PROBES = 2
    }
}

internal fun readVideoDuration(context: Context, uri: String): Long? {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(context, uri.toPlayableMediaUri())
        return retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
    } finally {
        retriever.release()
    }
}

private fun String.isRemoteMedia(): Boolean = startsWith("https://", true) || startsWith("http://", true)

internal suspend fun MediaSourceResolver.resolvePlayback(source: String, kind: MediaClass): String? = when {
    source.isBlank() -> null

    source.startsWith("file://") || source.isRemoteMedia() || source.startsWith("content://") -> source

    source.contains("://") -> null

    else -> {
        val path = source.substringBefore('#').substringBefore('?')
        if (path.startsWith('/')) path else resolve(path, kind)
    }
}

internal fun String.toPlayableMediaUri() = if (startsWith('/')) File(this).toUri() else toUri()
