package com.lomo.domain.repository

import com.lomo.domain.model.MediaClass

/** Resolves a relative reference under the selected media root for the owner's class. */
fun interface MediaSourceResolver {
    suspend fun resolve(source: String, kind: MediaClass): String?
}
