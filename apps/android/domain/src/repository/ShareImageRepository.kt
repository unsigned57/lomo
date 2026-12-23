package com.lomo.domain.repository

import java.io.OutputStream

fun interface ShareImageRepository {
    suspend fun storeShareImage(fileNamePrefix: String, writer: suspend (OutputStream) -> Unit): String
}
