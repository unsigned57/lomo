package com.lomo.data.repository

import com.lomo.data.sync.asGitAuthorEmail
import com.lomo.data.sync.asGitAuthorName
import com.lomo.data.sync.webDavEndpoint
import com.lomo.domain.model.CredentialField
import java.util.Locale

/** Compare the complete, authorized rollback snapshot to the values a restore will actually publish. */
internal fun MigrationSettingsSnapshot.changesSyncIdentity(
    restored: Map<String, String>,
    credentials: Map<String, String>,
): Boolean {
    val selected = preferences.getValue(SettingsKey.SYNC_BACKEND_TYPE).trim().lowercase(Locale.ROOT)
    if (!selected.equals(restored.getValue(SettingsKey.SYNC_BACKEND_TYPE).trim(), ignoreCase = true)) return true

    fun accountChanged(field: CredentialField): Boolean {
        val key = field.migrationSensitiveKey()
        return sensitive[key].orEmpty() != credentials[key].orEmpty()
    }

    return when (selected) {
        "git" -> preferences.gitIdentity() != restored.gitIdentity() || accountChanged(CredentialField.GIT_USERNAME)

        "webdav" -> preferences.webDavIdentity() != restored.webDavIdentity() ||
            accountChanged(CredentialField.WEBDAV_USERNAME)

        "s3" -> preferences.s3Identity() != restored.s3Identity() || accountChanged(CredentialField.S3_ACCESS_KEY_ID)

        else -> false
    }
}

private fun Map<String, String>.gitIdentity() = listOf(
    this[SettingsKey.GIT_REMOTE_URL].orEmpty().trim(),
    getValue(SettingsKey.GIT_AUTHOR_NAME).asGitAuthorName(),
    getValue(SettingsKey.GIT_AUTHOR_EMAIL).asGitAuthorEmail(),
)

private fun Map<String, String>.webDavIdentity() =
    webDavEndpoint(this[SettingsKey.WEBDAV_ENDPOINT_URL], this[SettingsKey.WEBDAV_BASE_URL])

private fun Map<String, String>.s3Identity() = listOf(
    this[SettingsKey.S3_ENDPOINT_URL].orEmpty().trim(),
    this[SettingsKey.S3_REGION].orEmpty().trim(),
    this[SettingsKey.S3_BUCKET].orEmpty().trim(),
    this[SettingsKey.S3_PREFIX].orEmpty().trim().trim('/'),
)
