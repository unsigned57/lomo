package com.lomo.data.engine.media

import android.content.ContentResolver
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import androidx.core.net.toUri
import com.lomo.domain.model.ImagePreview
import com.lomo.domain.model.ImagePreviewTier
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.ImagePreviewRepository
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.nativebridge.ImagePreviewDescriptor
import com.lomo.nativebridge.ImagePreviewDto
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException

private const val IMAGE_PREVIEW_IO_PARALLELISM = 4

internal class AndroidImagePreviewRepository(
    private val resolver: ContentResolver,
    private val bridge: MediaNativeBridge,
    dispatcherProvider: DispatcherProvider,
) : ImagePreviewRepository {
    private val io = dispatcherProvider.io.limitedParallelism(IMAGE_PREVIEW_IO_PARALLELISM)

    override suspend fun load(location: StorageLocation, tier: ImagePreviewTier): ImagePreview? = withContext(io) {
        val uri = location.raw.toUri()
        val grid = tier == ImagePreviewTier.Grid
        val result = when (uri.scheme) {
            ContentResolver.SCHEME_CONTENT -> loadContentPreview(location.raw, uri, grid)

            ContentResolver.SCHEME_FILE -> {
                val path = uri.path ?: throw IOException("Image file URL has no path")
                bridge.imagePreview(location.raw, path, grid)
            }

            null -> {
                if (!location.raw.startsWith('/')) return@withContext null
                bridge.imagePreview(location.raw, location.raw, grid)
            }

            else -> return@withContext null
        }
        ImagePreview(
            contentId = result.contentBlake3,
            width = result.width.toInt(),
            height = result.height.toInt(),
            thumbHash = result.thumbhash,
            bytes = result.bytes,
        )
    }

    private fun loadContentPreview(sourceKey: String, uri: Uri, grid: Boolean): ImagePreviewDto {
        val source = uri.buildUpon().fragment(null).build()
        val handle = resolver.openFileDescriptor(source, "r")
            ?: throw FileNotFoundException("Provider did not open $source")
        return handle.use { descriptor ->
            ImagePreviewDescriptor.open().use { input ->
                LocalSocket().use { sender ->
                    sender.connect(LocalSocketAddress(input.socketName(), LocalSocketAddress.Namespace.ABSTRACT))
                    sender.setFileDescriptorsForSend(arrayOf(descriptor.fileDescriptor))
                    sender.outputStream.write(1)
                }
                bridge.imagePreviewFromDescriptor(sourceKey, input, grid)
            }
        }
    }
}
