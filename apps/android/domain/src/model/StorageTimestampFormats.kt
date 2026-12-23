package com.lomo.domain.model

/** Storage options exposed in settings. The workspace owns parsing and writing. */
object StorageTimestampFormats {
    const val DEFAULT_PATTERN = "HH:mm:ss"

    val supportedPatterns: List<String> =
        listOf(
            DEFAULT_PATTERN,
            "HH:mm",
        )

    fun normalize(pattern: String?): String = pattern?.takeIf { supportedPatterns.contains(it) } ?: DEFAULT_PATTERN
}
