package com.lomo.domain.model

enum class StoredCredentialStatus {
    Missing,
    Present,
    Unreadable,
    Invalid,
}

val StoredCredentialStatus.isConfigured: Boolean
    get() = this == StoredCredentialStatus.Present

enum class CredentialProvider(val backend: SyncBackendType, val displayName: String) {
    GIT(SyncBackendType.GIT, "Git"),
    WEBDAV(SyncBackendType.WEBDAV, "WebDAV"),
    S3(SyncBackendType.S3, "S3"),
}

enum class CredentialField(val provider: CredentialProvider) {
    GIT_TOKEN(CredentialProvider.GIT),
    GIT_USERNAME(CredentialProvider.GIT),
    WEBDAV_USERNAME(CredentialProvider.WEBDAV),
    WEBDAV_PASSWORD(CredentialProvider.WEBDAV),
    S3_ACCESS_KEY_ID(CredentialProvider.S3),
    S3_SECRET_ACCESS_KEY(CredentialProvider.S3),
    S3_SESSION_TOKEN(CredentialProvider.S3),
    S3_ENCRYPTION_PASSWORD(CredentialProvider.S3),
    S3_ENCRYPTION_PASSWORD2(CredentialProvider.S3),
}

fun CredentialProvider.identityField(): CredentialField = when (this) {
    CredentialProvider.GIT -> CredentialField.GIT_USERNAME
    CredentialProvider.WEBDAV -> CredentialField.WEBDAV_USERNAME
    CredentialProvider.S3 -> CredentialField.S3_ACCESS_KEY_ID
}

fun CredentialProvider.secretField(): CredentialField = when (this) {
    CredentialProvider.GIT -> CredentialField.GIT_TOKEN
    CredentialProvider.WEBDAV -> CredentialField.WEBDAV_PASSWORD
    CredentialProvider.S3 -> CredentialField.S3_SECRET_ACCESS_KEY
}

private val CredentialProvider.requiredFields: Set<CredentialField>
    get() =
        when (this) {
            CredentialProvider.GIT -> setOf(CredentialField.GIT_TOKEN)

            CredentialProvider.WEBDAV ->
                setOf(
                    CredentialField.WEBDAV_USERNAME,
                    CredentialField.WEBDAV_PASSWORD,
                )

            CredentialProvider.S3 ->
                setOf(
                    CredentialField.S3_ACCESS_KEY_ID,
                    CredentialField.S3_SECRET_ACCESS_KEY,
                )
        }

data class CredentialFieldState(val field: CredentialField, val status: StoredCredentialStatus)

data class CredentialState(val provider: CredentialProvider, val fields: List<CredentialFieldState>) {
    val readinessStatus: StoredCredentialStatus = aggregateReadinessStatus()

    val healthStatus: StoredCredentialStatus = aggregateHealthStatus()

    val status: StoredCredentialStatus = healthStatus

    val isConfigured: Boolean = readinessStatus.isConfigured

    fun statusFor(field: CredentialField): StoredCredentialStatus =
        fields.firstOrNull { state -> state.field == field }?.status ?: StoredCredentialStatus.Missing

    private fun aggregateReadinessStatus(): StoredCredentialStatus {
        if (fields.isEmpty()) {
            return StoredCredentialStatus.Missing
        }
        val fieldsByName = fields.associateBy(CredentialFieldState::field)
        val requiredStatuses =
            provider.requiredFields.map { field ->
                fieldsByName[field]?.status ?: StoredCredentialStatus.Missing
            }
        return aggregateStatuses(requiredStatuses)
    }

    private fun aggregateHealthStatus(): StoredCredentialStatus = when {
        fields.any { it.status == StoredCredentialStatus.Unreadable } -> StoredCredentialStatus.Unreadable
        fields.any { it.status == StoredCredentialStatus.Invalid } -> StoredCredentialStatus.Invalid
        else -> readinessStatus
    }

    private fun aggregateStatuses(statuses: List<StoredCredentialStatus>): StoredCredentialStatus = when {
        statuses.isEmpty() -> StoredCredentialStatus.Missing
        statuses.any { it == StoredCredentialStatus.Unreadable } -> StoredCredentialStatus.Unreadable
        statuses.any { it == StoredCredentialStatus.Invalid } -> StoredCredentialStatus.Invalid
        statuses.any { it == StoredCredentialStatus.Missing } -> StoredCredentialStatus.Missing
        else -> StoredCredentialStatus.Present
    }
}
