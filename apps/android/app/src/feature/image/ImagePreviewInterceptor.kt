package com.lomo.app.feature.image

import coil3.intercept.Interceptor
import coil3.request.ImageResult
import coil3.size.Scale
import coil3.size.Size
import com.lomo.domain.model.ImagePreview
import com.lomo.domain.model.ImagePreviewTier
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.ImagePreviewRepository
import com.lomo.ui.component.image.imagePreviewTier
import kotlinx.coroutines.CancellationException
import timber.log.Timber

internal class ImagePreviewInterceptor(private val repository: () -> ImagePreviewRepository) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val tier = request.imagePreviewTier ?: return chain.proceed()
        val location = request.data as? String ?: return chain.proceed()
        val edge = tier.longestEdgePx
        // External providers can replace an original under the same URI. The native
        // preview owner validates the file witness before Coil reuses decoded pixels.
        val preview = repository().loadDisplayPreview(location, tier) ?: return chain.proceed()
        val derived = request.newBuilder()
            .data(preview.webp)
            .memoryCacheKey("${preview.contentId}|webp-$edge")
            .scale(Scale.FIT)
            .build()
        return chain.withRequest(derived).withSize(Size(edge, edge)).proceed()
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
