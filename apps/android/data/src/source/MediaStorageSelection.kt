package com.lomo.data.source

/** Immutable input to one scan; settings are never re-read halfway through provider I/O. */
data class MediaStorageSelection(
    val workspaceLocation: String?,
    val imageLocation: String?,
    val yearly: Boolean = false,
)

private const val YEAR_DIGITS = 4

internal enum class MediaInventoryRoot {
    SelectedDirectory,
    WorkspaceMedia,
    ;

    fun includes(path: String, directory: Boolean): Boolean {
        if (this == SelectedDirectory) return true
        val year = path.substringBefore('/')
        if (year.length != YEAR_DIGITS || year == "0000" || !year.all { it in '0'..'9' }) return false
        return (directory && (path == year || path == "$year/media")) || path.startsWith("$year/media/")
    }
}
