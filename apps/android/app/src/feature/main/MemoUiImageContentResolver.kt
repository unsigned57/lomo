package com.lomo.app.feature.main

import com.lomo.app.provider.MediaLocations
import com.lomo.app.util.isVideoAttachment
import com.lomo.app.util.parseUriPath
import com.lomo.domain.model.MediaClass
import com.lomo.domain.model.markdown.MarkdownRenderDocument
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import java.io.File

internal const val CONTENT_URI_PREFIX = "content://"
internal const val FILE_URI_PREFIX = "file://"
private const val HTTP_URI_PREFIX = "http://"
private const val HTTPS_URI_PREFIX = "https://"
private const val DATA_IMAGE_PREFIX = "data:image/"
private const val PATH_ROOT_PREFIX = "/"
internal const val QUERY_SEPARATOR = '?'
internal const val FRAGMENT_SEPARATOR = '#'
internal const val PATH_SEPARATOR = '/'

internal data class ResolvedMemoImages(val document: MarkdownRenderDocument, val imageUrls: ImmutableList<String>)

internal class MemoUiImageContentResolver {
    fun resolveMemoImages(
        document: MarkdownRenderDocument,
        imageUrls: List<String>,
        rootPath: String?,
        imagePath: String?,
        imageMap: MediaLocations,
    ): ResolvedMemoImages {
        val lookup = imageLookup(rootPath, imagePath, imageMap)
        return ResolvedMemoImages(document.resolve(lookup), imageUrls.resolve(lookup))
    }

    fun resolveRenderDocumentImages(
        document: MarkdownRenderDocument,
        rootPath: String?,
        imagePath: String?,
        imageMap: MediaLocations,
    ): MarkdownRenderDocument = document.resolve(imageLookup(rootPath, imagePath, imageMap))

    fun resolveProjectedImageUrls(
        imageUrls: List<String>,
        rootPath: String?,
        imagePath: String?,
        imageMap: MediaLocations,
    ): ImmutableList<String> = imageUrls.resolve(imageLookup(rootPath, imagePath, imageMap))
}

private fun List<String>.resolve(lookup: (String) -> String): ImmutableList<String> =
    map { if (it.isVideoAttachment()) it else lookup(it) }.toImmutableList()

private fun MarkdownRenderDocument.resolve(lookup: (String) -> String): MarkdownRenderDocument {
    // Audio and video players resolve their paths when playback starts.
    fun resolve(destination: String, kind: MediaClass): String =
        if (kind == MediaClass.AUDIO || kind == MediaClass.VIDEO) destination else lookup(destination)

    return copy(
        attachments = attachments.map { it.copy(destination = resolve(it.destination, it.mediaClass)) },
        blocks = blocks.map { block ->
            block.resolveImages { image -> resolve(image.destination, image.mediaClass) }
        },
    )
}

private fun imageLookup(rootPath: String?, imagePath: String?, imageMap: MediaLocations): (String) -> String {
    if (imagePath.isNullOrBlank()) return ::normalizeImageUrl
    val selected = imagePath.takeUnless { it == rootPath }
    val resolved = mutableMapOf<String, String>()
    return { url ->
        resolved.getOrPut(url) { resolveDestination(normalizeImageUrl(url), selected, imageMap) }
    }
}

private fun resolveDestination(url: String, selected: String?, imageMap: MediaLocations): String {
    if (isAbsoluteOrRemoteImageUrl(url)) return url
    val canonical = canonicalizeAttachmentPath(url) ?: return url
    val probe = selected?.let { selectedImageFile(it, canonical.removePrefix("images/")) }
    val candidates = imageLocationCandidates(url, imageMap, selected != null).values
        .distinctBy(::locationIdentity)
    // SAF document IDs are opaque. Only an observed provider location can resolve them.
    val mapped = candidates.singleOrNull()
    return when {
        candidates.isEmpty() -> probe?.absolutePath ?: url
        mapped == null -> url
        probe != null && locationIdentity(mapped) != probe.absolutePath && probe.isFile -> url
        else -> mapped
    }
}

private fun selectedImageFile(base: String, relative: String): File? {
    if (base.startsWith(CONTENT_URI_PREFIX, ignoreCase = true)) return null
    val root = if (base.startsWith(FILE_URI_PREFIX)) requireNotNull(parseUriPath(base)) else base
    return File(root, relative)
}

/**
 * Dedupe key across `file://` URIs, plain paths and content URIs. The
 * `file://` scheme and any query/fragment (the `lomo-cid` content-id cache
 * salt) are transport decoration, not location — two spellings of one file
 * must collapse to a single claim instead of counting as an ambiguity.
 */
private fun locationIdentity(raw: String): String {
    val location = raw.substringBefore(FRAGMENT_SEPARATOR).substringBefore(QUERY_SEPARATOR)
    return if (location.startsWith(FILE_URI_PREFIX)) {
        requireNotNull(parseUriPath(location)) { "Invalid file URI in image locations: $location" }
    } else {
        location
    }
}

private fun isAbsoluteOrRemoteImageUrl(value: String): Boolean {
    val lower = value.lowercase(java.util.Locale.ROOT)
    return lower.startsWith(PATH_ROOT_PREFIX) ||
        lower.startsWith(CONTENT_URI_PREFIX) ||
        lower.startsWith(FILE_URI_PREFIX) ||
        lower.startsWith(HTTP_URI_PREFIX) ||
        lower.startsWith(HTTPS_URI_PREFIX) ||
        lower.startsWith(DATA_IMAGE_PREFIX)
}
