package com.lomo.app.feature.main

import com.lomo.app.provider.MediaLocations

/**
 * The `key=uri` lines every image destination in [imagePaths] can legitimately
 * resolve through — the exact surface [MemoUiImageContentResolver] consults,
 * so the signature moves precisely when a resolvable location changes and
 * stays stable under unrelated map churn.
 */
internal fun buildImageMapDependencySignatureForPaths(
    imagePaths: Set<String>,
    imageMap: MediaLocations,
    dedicatedRoot: Boolean,
): String = imagePaths
    .asSequence()
    .flatMap { path ->
        imageLocationCandidates(path, imageMap, dedicatedRoot).asSequence()
            .map { (key, uri) -> "$key=$uri" }
    }
    .distinct()
    .sorted()
    .joinToString(separator = "\n")
