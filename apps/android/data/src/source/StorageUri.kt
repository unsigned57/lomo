package com.lomo.data.source

internal fun isContentStorageUri(value: String): Boolean =
    value.trim().startsWith(CONTENT_URI_SCHEME, ignoreCase = true)

private const val CONTENT_URI_SCHEME = "content://"
