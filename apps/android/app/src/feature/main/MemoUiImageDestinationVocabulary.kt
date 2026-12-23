package com.lomo.app.feature.main

import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.ImageLocationQuery
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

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
): Map<String, String> = buildMap {
    for (query in imageLocationQueries(destination)) {
        putAll(locations.find(query.path, query.basename, dedicatedRoot))
    }
}

/** Only claims reachable from this memo can change its image presentation. */
internal fun imageDependencies(
    imagePaths: Set<String>,
    imageMap: MediaLocations,
    rootPath: String?,
    imagePath: String?,
): Map<String, String> {
    if (imagePath.isNullOrBlank() || imagePaths.isEmpty()) return emptyMap()
    return buildMap {
        for (path in imagePaths) putAll(imageLocationCandidates(path, imageMap, rootPath != imagePath))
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

/**
 * Spelling variants of one authored destination: the raw spelling, its URL
 * decoding, and both with query/fragment stripped. Directory structure is never
 * altered here — basename/parent-stripping lanes are the resolved breach.
 */
private fun destinationSpellingVariants(normalized: String): List<String> {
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
