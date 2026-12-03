package com.lomo.app.feature.main

import android.net.Uri
import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.ImageLocationQuery
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Managed attachment root a bare destination may claim — Kotlin mirror of the
 * `lomo-workspace` `ATTACHMENT_LOOKUP_DIRS` vocabulary (`media` only; `images/`
 * and `voice/` are never auto-scanned without an explicit directory selection).
 * Bare basenames pool candidates at the workspace root plus `media`; qualified
 * destinations never consult the vocabulary.
 */
internal val MANAGED_ATTACHMENT_ROOTS = listOf("media")

/**
 * Canonical fold mirroring `lomo-workspace` `canonicalize_attachment_path`:
 * `.`/empty segments collapse, `..` pops one segment, and a `..` escaping the
 * workspace root rejects — the destination is not a workspace file.
 */
internal fun canonicalizeAttachmentPath(path: String): String? {
    val segments = mutableListOf<String>()
    for (segment in path.split(PATH_SEPARATOR)) {
        when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isEmpty()) return null else segments.removeAt(segments.lastIndex)
            else -> segments += segment
        }
    }
    return if (segments.isEmpty()) null else segments.joinToString("$PATH_SEPARATOR")
}

/** Uses the same bounded candidate set for resolution and cache invalidation. */
internal fun imageLocationCandidates(
    destination: String,
    locations: MediaLocations,
    dedicatedRoot: Boolean,
): Map<String, Uri> = buildMap {
    for (query in imageLocationQueries(destination)) {
        putAll(locations.find(query.path, query.basename, dedicatedRoot))
    }
}

internal fun imageLocationQueries(destination: String): List<ImageLocationQuery> {
    val normalized = normalizeImageUrl(destination)
    if (normalized.startsWith('/') || ':' in normalized.substringBefore('/')) return emptyList()
    return destinationSpellingVariants(normalized).mapNotNull { spelling ->
        val canonical = canonicalizeAttachmentPath(spelling) ?: return@mapNotNull null
        ImageLocationQuery(canonical, basename = PATH_SEPARATOR !in canonical)
    }
}

internal fun imageMapLookupSignature(destination: String, imageMap: MediaLocations, dedicatedRoot: Boolean): String =
    imageLocationCandidates(destination, imageMap, dedicatedRoot)
        .map { (key, uri) -> "$key=$uri" }
        .sorted()
        .joinToString("\n")

/**
 * Spelling variants of one authored destination: the raw spelling, its URL
 * decoding, and both with query/fragment stripped. Directory structure is never
 * altered here — basename/parent-stripping lanes are the resolved breach.
 */
private fun destinationSpellingVariants(raw: String): List<String> {
    val normalized = normalizeImageUrl(raw)
    if (normalized.isBlank()) {
        return emptyList()
    }
    val noQuery =
        normalized
            .substringBefore(QUERY_SEPARATOR)
            .substringBefore(FRAGMENT_SEPARATOR)
    return listOf(
        normalized,
        decodeUrlComponent(normalized),
        noQuery,
        decodeUrlComponent(noQuery),
    ).distinct()
}

internal fun decodeUrlComponent(value: String): String =
    // behavior-contract: silent-result-ok: malformed percent-encoding is still a lookup token
    runCatching {
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    }.getOrDefault(value)

internal fun normalizeImageUrl(raw: String): String = raw
    .trim()
    .removeSurrounding("<", ">")
    .replace('\\', PATH_SEPARATOR)
