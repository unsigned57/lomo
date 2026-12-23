package com.lomo.data.source

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.lomo.data.engine.buildTreeDocumentUri
import com.lomo.data.engine.uriTreesMatch
import com.lomo.domain.model.canonicalCrossUserAuthorityOrNull
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.withContext
import timber.log.Timber

internal suspend fun Context.directoryDisplayName(raw: String?, dispatchers: DispatcherProvider): String? =
    if (raw != null && isContentStorageUri(raw)) {
        withContext(dispatchers.io) { displayNameForUri(raw, raw.toUri()) }
    } else {
        raw
    }

private fun Context.displayNameForUri(rawUri: String, uri: Uri): String = try {
    val selected = when {
        "/document/" in rawUri || DocumentsContract.isDocumentUri(this, uri) ->
            DocumentFile.fromSingleUri(this, uri)

        canonicalCrossUserAuthorityOrNull(rawUri) != null ->
            DocumentFile.fromSingleUri(
                this,
                buildTreeDocumentUri(rawUri, uri, DocumentsContract.getTreeDocumentId(uri)),
            )

        else ->
            DocumentFile.fromTreeUri(this, uri)
    }
    selected?.name ?: uri.lastPathSegment ?: uri.toString()
} catch (_: Exception) {
    uri.lastPathSegment ?: uri.toString()
}

/**
 * Releases persisted SAF tree permissions that no longer back any configured storage slot.
 *
 * Re-picking a folder leaves the previous folder's grant persisted. Without pruning, repeated
 * re-picks accumulate grants and can push the app past the system's persisted-permission cap,
 * after which Android silently evicts the oldest grant — potentially the active workspace root,
 * so writes start failing. Only grants absent from every configured slot are released, so an
 * in-use folder (including ones shared across slots) is never affected.
 */
internal fun Context.releaseOrphanedTreePermissions(locations: Set<String>) {
    val activeUris = locations.map(String::trim).filter(::isContentStorageUri)
    val releaseFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    contentResolver.persistedUriPermissions.forEach { permission ->
        // behavior-contract: nested-scan-ok: SAF grants and workspace URIs are a bounded catalog set
        if (activeUris.any { active ->
                active == permission.uri.toString() ||
                    try {
                        uriTreesMatch(permission.uri, active)
                    } catch (_: IllegalArgumentException) {
                        // behavior-contract: silent-result-ok: malformed stored URI is not an active grant
                        false
                    }
            }
        ) {
            return@forEach
        }
        try {
            contentResolver.releasePersistableUriPermission(permission.uri, releaseFlags)
        } catch (failure: SecurityException) {
            Timber.i(failure, "Directory grant is no longer held")
        }
    }
}
