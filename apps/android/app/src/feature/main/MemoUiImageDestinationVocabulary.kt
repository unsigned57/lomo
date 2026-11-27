package com.lomo.app.feature.main

import android.net.Uri
import kotlinx.collections.immutable.ImmutableMap
import java.lang.ref.WeakReference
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

/**
 * The image-map keys a destination may legitimately claim: exact keys for each
 * canonical spelling variant, plus same-basename keys under managed roots when
 * the destination is a bare name. This is the single source both the resolver's
 * candidate pool and the dependency signature use, so the map surface a memo
 * depends on is exactly the map surface it can resolve through.
 */
private const val MAX_BASENAME_INDEX_ENTRIES = 4

private data class CachedBasenameIndex(val mapRef: WeakReference<Map<*, *>>, val index: Map<String, List<String>>)

private val basenameIndexLock = Any()
private val basenameIndexCache = ArrayDeque<CachedBasenameIndex>(MAX_BASENAME_INDEX_ENTRIES)

private fun managedBasenameIndex(imageMap: Map<String, Uri>): Map<String, List<String>> {
    if (imageMap.isEmpty()) return emptyMap()
    if (imageMap is ImmutableMap<*, *>) {
        synchronized(basenameIndexLock) {
            for (entry in basenameIndexCache) {
                if (entry.mapRef.get() === imageMap) {
                    return entry.index
                }
            }
        }
    }
    val built = HashMap<String, MutableList<String>>()
    for (key in imageMap.keys) {
        val slash = key.indexOf(PATH_SEPARATOR)
        if (slash > 0 && key.substring(0, slash) in MANAGED_ATTACHMENT_ROOTS) {
            val basename = key.substringAfterLast(PATH_SEPARATOR)
            if (basename.isNotEmpty()) {
                built.getOrPut(basename) { ArrayList(2) }.add(key)
            }
        }
    }
    if (imageMap is ImmutableMap<*, *>) {
        synchronized(basenameIndexLock) {
            basenameIndexCache.removeAll { entry -> entry.mapRef.get() == null }
            if (basenameIndexCache.size >= MAX_BASENAME_INDEX_ENTRIES) {
                basenameIndexCache.removeFirst()
            }
            basenameIndexCache.addLast(CachedBasenameIndex(WeakReference(imageMap), built))
        }
    }
    return built
}

internal fun imageMapLookupKeys(destination: String, imageMap: Map<String, Uri>): List<String> {
    val hits = LinkedHashSet<String>()
    var basenameIndex: Map<String, List<String>>? = null
    for (spelling in destinationSpellingVariants(destination)) {
        val canonical = canonicalizeAttachmentPath(spelling) ?: continue
        if (canonical in imageMap) {
            hits += canonical
        }
        if (PATH_SEPARATOR !in canonical) {
            val index = basenameIndex ?: managedBasenameIndex(imageMap).also { basenameIndex = it }
            index[canonical]?.let(hits::addAll)
        }
    }
    return hits.toList()
}

/** `key=uri` lines a destination depends on — the resolvable map surface. */
internal fun imageMapLookupLines(destination: String, imageMap: Map<String, Uri>): List<String> =
    imageMapLookupKeys(destination, imageMap)
        .map { key -> "$key=${imageMap[key]}" }

/** `key=uri` signature a destination depends on — sorted for stable caching. */
internal fun imageMapLookupSignature(destination: String, imageMap: Map<String, Uri>): String =
    imageMapLookupLines(destination, imageMap)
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
