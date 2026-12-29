package com.lomo.app.feature.image

import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import com.lomo.domain.model.ImagePreview
import com.lomo.domain.model.ImagePreviewTier
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.ImagePreviewRepository
import com.lomo.ui.component.image.ImageLayoutRatios
import com.lomo.ui.component.image.imagePreviewTier
import kotlinx.coroutines.CancellationException
import okio.Buffer
import okio.FileSystem
import timber.log.Timber

private fun isLocalPreviewScheme(uri: Uri): Boolean =
    uri.scheme == null || uri.scheme == "content" || uri.scheme == "file"

internal class ImagePreviewKeyer : Keyer<Uri> {
    override fun key(data: Uri, options: Options): String? {
        val tier = options.imagePreviewTier ?: return null
        if (!isLocalPreviewScheme(data)) return null
        return "lomo-preview|${tier.longestEdgePx}|$data"
    }
}

internal class ImagePreviewFetcher(
    private val location: String,
    private val tier: ImagePreviewTier,
    private val fileSystem: FileSystem,
    private val repository: Lazy<ImagePreviewRepository>,
) : Fetcher {
    override suspend fun fetch(): FetchResult? {
        val preview = repository.value.loadDisplayPreview(location, tier) ?: return null
        ImageLayoutRatios.record(location, preview.width.toFloat() / preview.height)
        val source = ImageSource(source = Buffer().write(preview.bytes), fileSystem = fileSystem)
        return SourceFetchResult(
            source = source,
            mimeType = null,
            dataSource = DataSource.DISK,
        )
    }

    internal class Factory(private val repository: Lazy<ImagePreviewRepository>) : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            val tier = options.imagePreviewTier ?: return null
            if (!isLocalPreviewScheme(data)) return null
            return ImagePreviewFetcher(
                location = data.toString(),
                tier = tier,
                fileSystem = options.fileSystem,
                repository = repository,
            )
        }
    }
}

/** Providers without a seekable source and unsupported formats can still load the authored image. */
internal suspend fun ImagePreviewRepository.loadDisplayPreview(url: String, tier: ImagePreviewTier): ImagePreview? =
    try {
        load(StorageLocation(url), tier)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // behavior-contract: silent-result-ok: a failed derivative keeps the authored image as the Coil source
        Timber.d(failure, "Private image preview unavailable")
        null
    }
