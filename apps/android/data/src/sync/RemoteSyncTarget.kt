package com.lomo.data.sync

import androidx.datastore.preferences.core.Preferences
import com.lomo.data.engine.sync.RemoteSyncCycleRequest
import com.lomo.data.local.datastore.LomoDataStoreKeys
import com.lomo.data.local.datastore.StoredSettings
import com.lomo.domain.model.CredentialProvider

/** Connection checks and scheduled work must address the same dataset. This contains no credentials. */
internal fun Preferences.remoteSyncTarget(
    provider: CredentialProvider,
    workspaceRoot: String,
): RemoteSyncCycleRequest? {
    val kind = provider.backend.storageValue()
    return when (provider) {
        CredentialProvider.WEBDAV -> {
            val endpoint = webDavEndpoint(
                this[LomoDataStoreKeys.WEBDAV_ENDPOINT_URL],
                this[LomoDataStoreKeys.WEBDAV_BASE_URL],
            )
            if (endpoint.isBlank()) return null
            RemoteSyncCycleRequest(
                workspaceRoot = workspaceRoot,
                backendKind = kind,
                endpointUrl = endpoint,
                remoteDatasetId = datasetId(kind, endpoint),
            )
        }

        CredentialProvider.S3 -> {
            val endpoint = this[LomoDataStoreKeys.S3_ENDPOINT_URL]?.trim().orEmpty()
            val region = this[LomoDataStoreKeys.S3_REGION]?.trim().orEmpty()
            val bucket = this[LomoDataStoreKeys.S3_BUCKET]?.trim().orEmpty()
            if (endpoint.isBlank() || region.isBlank() || bucket.isBlank()) return null
            RemoteSyncCycleRequest(
                workspaceRoot = workspaceRoot,
                backendKind = kind,
                endpointUrl = endpoint,
                s3Bucket = bucket,
                s3Prefix = this[LomoDataStoreKeys.S3_PREFIX]?.trim().orEmpty(),
                s3Region = region,
                remoteDatasetId = datasetId(kind, endpoint, bucket),
            )
        }

        CredentialProvider.GIT -> {
            val remote = this[LomoDataStoreKeys.GIT_REMOTE_URL]?.trim().orEmpty()
            val branch = StoredSettings.gitBranch.read(this).trim()
            if (remote.isBlank() || branch.isBlank() || LegacyGitUserinfoEndpoint.parse(remote) != null) return null
            RemoteSyncCycleRequest(
                workspaceRoot = workspaceRoot,
                backendKind = kind,
                endpointUrl = remote,
                gitBranch = branch,
                gitAuthorName = StoredSettings.gitAuthorName.read(this).asGitAuthorName(),
                gitAuthorEmail = StoredSettings.gitAuthorEmail.read(this).asGitAuthorEmail(),
                remoteDatasetId = datasetId(kind, remote),
            )
        }
    }
}

internal fun String.asGitAuthorName(): String = trim().ifBlank { "Lomo" }

internal fun String.asGitAuthorEmail(): String = trim().ifBlank { "git@lomo.local" }

internal fun webDavEndpoint(endpoint: String?, base: String?): String =
    endpoint?.trim().orEmpty().ifBlank { base?.trim().orEmpty() }

private const val DATASET_ID_MAX_LEN: Int = 128

private fun datasetId(backend: String, endpoint: String, bucket: String = ""): String {
    val raw = "$backend|$endpoint|$bucket"
    return raw.take(DATASET_ID_MAX_LEN)
}
