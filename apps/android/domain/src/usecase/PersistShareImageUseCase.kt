package com.lomo.domain.usecase

import com.lomo.domain.repository.ShareImageRepository
import java.io.Closeable
import java.io.OutputStream

interface SharePngSource : Closeable {
    suspend fun writeTo(output: OutputStream)
}

/** Takes ownership on entry, including when the cache rejects the write before encoding begins. */
class PersistShareImageUseCase(private val repository: ShareImageRepository) {
    suspend fun memo(image: SharePngSource): String = persist("memo_share", image)

    suspend fun statistics(image: SharePngSource): String = persist("stats_share", image)

    private suspend fun persist(prefix: String, image: SharePngSource): String = image.use {
        repository.storeShareImage(prefix, it::writeTo)
    }
}
