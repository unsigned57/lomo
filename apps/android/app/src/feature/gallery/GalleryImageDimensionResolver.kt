package com.lomo.app.feature.gallery

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import androidx.collection.LruCache
import androidx.core.net.toUri
import com.lomo.domain.usecase.DefaultDispatcherProvider
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.ui.util.SynchronizedLruStore
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException

class GalleryImageDimensionResolver(
    private val contentResolver: ContentResolver,
    maxEntries: Int = MAX_CACHE_ENTRIES,
    private val dispatcherProvider: DispatcherProvider = DefaultDispatcherProvider(),
) {

    private val stateLock = Any()
    private val evictedKeys = ArrayList<String>(2)
    private val cache =
        object : LruCache<String, Float>(maxEntries) {
            override fun entryRemoved(evicted: Boolean, key: String, oldValue: Float, newValue: Float?) {
                if (evicted) {
                    evictedKeys += key
                }
            }
        }
    private val _aspectFlow = MutableStateFlow(seedCacheFromShared())

    val aspectFlow: StateFlow<ImmutableMap<String, Float>> = _aspectFlow.asStateFlow()

    private fun seedCacheFromShared(): PersistentMap<String, Float> {
        synchronized(stateLock) {
            sharedCache.snapshot().forEach { (path, aspectRatio) ->
                cache.put(path, aspectRatio)
            }
            evictedKeys.clear()
            return cache.snapshot().toPersistentMap()
        }
    }

    suspend fun resolve(path: String): Float {
        val normalizedPath = path.trim()
        if (normalizedPath.isEmpty()) return GALLERY_DEFAULT_ASPECT_RATIO

        synchronized(stateLock) { cache[normalizedPath] }?.let { return it }
        val sharedAspect = sharedCache.get(normalizedPath)
        if (sharedAspect != null) {
            recordAspect(normalizedPath, sharedAspect)
            return sharedAspect
        }

        val aspectRatio = decodeAspectRatio(normalizedPath)

        sharedCache.put(normalizedPath, aspectRatio)
        recordAspect(normalizedPath, aspectRatio)
        return aspectRatio
    }

    private fun recordAspect(path: String, aspectRatio: Float) {
        synchronized(stateLock) {
            evictedKeys.clear()
            cache.put(path, aspectRatio)
            val updated =
                _aspectFlow.value.mutate { map ->
                    for (evictedKey in evictedKeys) {
                        map.remove(evictedKey)
                    }
                    map[path] = aspectRatio
                }
            evictedKeys.clear()
            _aspectFlow.value = updated
        }
    }

    private suspend fun decodeAspectRatio(path: String): Float = withContext(dispatcherProvider.io) {
        try {
            if (path.startsWith(CONTENT_URI_PREFIX, ignoreCase = true)) {
                val uri = path.toUri()
                val options =
                    contentResolver.openInputStream(uri)?.use { stream ->
                        decodeImageBounds { opts -> BitmapFactory.decodeStream(stream, null, opts) }
                    } ?: return@withContext GALLERY_DEFAULT_ASPECT_RATIO
                val orientation =
                    if (options.outWidth > 0 && options.outHeight > 0) {
                        readContentExifOrientation(uri)
                    } else {
                        ExifInterface.ORIENTATION_NORMAL
                    }
                return@withContext aspectRatioWithExifOrientation(options.outWidth, options.outHeight, orientation)
            }

            val filePath = path.toBitmapDecodePath()
            if (filePath == null) {
                Timber.tag(LOG_TAG).w("Unsupported gallery image path: $path")
                return@withContext GALLERY_DEFAULT_ASPECT_RATIO
            }
            if (!File(filePath).isFile) {
                Timber.tag(LOG_TAG).w("Gallery image file does not exist: $filePath")
                return@withContext GALLERY_DEFAULT_ASPECT_RATIO
            }
            val options = decodeImageBounds { opts -> BitmapFactory.decodeFile(filePath, opts) }
            val orientation =
                if (options.outWidth > 0 && options.outHeight > 0) {
                    readFileExifOrientation(filePath)
                } else {
                    ExifInterface.ORIENTATION_NORMAL
                }
            aspectRatioWithExifOrientation(options.outWidth, options.outHeight, orientation)
        } catch (throwable: Exception) {
            if (throwable is CancellationException) throw throwable
            Timber.tag(LOG_TAG).w(throwable, "Failed to decode gallery image bounds: $path")
            GALLERY_DEFAULT_ASPECT_RATIO
        }
    }

    private fun decodeImageBounds(decode: (BitmapFactory.Options) -> Unit): BitmapFactory.Options =
        BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            decode(this)
        }

    private fun readContentExifOrientation(uri: Uri): Int = try {
        contentResolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    } catch (error: IOException) {
        Timber.tag(LOG_TAG).d(error, "No EXIF orientation metadata for content URI: %s", uri)
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun readFileExifOrientation(filePath: String): Int = try {
        ExifInterface(filePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
    } catch (error: IOException) {
        Timber.tag(LOG_TAG).d(error, "No EXIF orientation metadata for file: %s", filePath)
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun String.toBitmapDecodePath(): String? = when {
        startsWith(FILE_URI_PREFIX, ignoreCase = true) ->
            toUri().path

        startsWith(HTTP_URI_PREFIX, ignoreCase = true) ||
            startsWith(HTTPS_URI_PREFIX, ignoreCase = true) ->
            null

        else -> this
    }

    fun clear() {
        synchronized(stateLock) {
            cache.evictAll()
            evictedKeys.clear()
            _aspectFlow.value = persistentMapOf()
        }
    }

    internal companion object {
        const val MAX_CACHE_ENTRIES = 4_096
        const val LOG_TAG = "GalleryImageResolver"
        const val FILE_URI_PREFIX = "file://"
        const val CONTENT_URI_PREFIX = "content://"
        const val HTTP_URI_PREFIX = "http://"
        const val HTTPS_URI_PREFIX = "https://"

        val sharedCache = SynchronizedLruStore<String, Float>(MAX_CACHE_ENTRIES)

        fun clearSharedCache() {
            sharedCache.clear()
        }
    }
}

internal fun aspectRatioWithExifOrientation(width: Int, height: Int, orientation: Int): Float {
    if (width <= 0 || height <= 0) {
        return GALLERY_DEFAULT_ASPECT_RATIO
    }
    return when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90,
        ExifInterface.ORIENTATION_ROTATE_270,
        ExifInterface.ORIENTATION_TRANSPOSE,
        ExifInterface.ORIENTATION_TRANSVERSE,
        -> height.toFloat() / width.toFloat()

        else -> width.toFloat() / height.toFloat()
    }
}
