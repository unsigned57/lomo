package com.lomo.app.util

import android.graphics.Bitmap
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.SharePngSource
import kotlinx.coroutines.withContext
import java.io.OutputStream

private const val PNG_QUALITY = 100

internal class BitmapPngSource(
    private val bitmap: Bitmap,
    private val dispatchers: DispatcherProvider = DispatcherProvider.Default,
) : SharePngSource {
    override suspend fun writeTo(output: OutputStream) {
        withContext(dispatchers.default) {
            check(
                bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, output),
            ) { "Failed to encode share image as PNG" }
        }
    }

    override fun close() = bitmap.recycle()
}
