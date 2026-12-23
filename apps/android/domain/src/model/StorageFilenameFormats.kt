package com.lomo.domain.model

/** Storage options exposed in settings. The workspace owns parsing and writing. */
object StorageFilenameFormats {
    const val DEFAULT_PATTERN = "yyyy_MM_dd"

    val supportedPatterns: List<String> =
        listOf(
            DEFAULT_PATTERN,
            "yyyy-MM-dd",
            "yyyy.MM.dd",
            "yyyyMMdd",
            "MM-dd-yyyy",
        )
}
