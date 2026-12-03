package com.lomo.domain.model

/** A provider inventory is usable only after a complete observation of the selected directories. */
sealed interface ImageLocationSnapshot {
    data object Loading : ImageLocationSnapshot

    data class Ready(val entries: Map<MediaEntryId, MediaImageDescriptor>, val index: ImageLocationIndex? = null) :
        ImageLocationSnapshot

    /** The selection remains valid, but its display inventory could not be observed. */
    data class Unavailable(val code: String, val diagnostic: String) : ImageLocationSnapshot
}

fun interface ImageLocationIndex {
    /** An exact logical path or up to two claims for a basename. */
    fun find(path: String, basename: Boolean): Map<MediaEntryId, MediaImageDescriptor>

    /** Claims for each lookup in a bounded presentation page. Missing keys have no candidates. */
    fun findBatch(queries: List<ImageLocationQuery>): Map<ImageLocationQuery, Map<MediaEntryId, MediaImageDescriptor>> =
        queries.associateWith { query -> find(query.path, query.basename) }
}

data class ImageLocationQuery(val path: String, val basename: Boolean)
