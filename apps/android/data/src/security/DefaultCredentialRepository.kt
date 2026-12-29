package com.lomo.data.security

import android.content.Context
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialFieldState
import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.CredentialReadAuthorization
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.model.CredentialState
import com.lomo.domain.model.StoredCredentialStatus
import com.lomo.domain.model.identityField
import com.lomo.domain.repository.CredentialRepository
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

internal class DefaultCredentialRepository(
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    openStore: (String) -> SecureStringStore,
) : CredentialRepository {
    constructor(
        context: Context,
        dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    ) : this(
        dispatcherProvider = dispatcherProvider,
        openStore = { name ->
            KeystoreBackedPreferences(context, preferenceFileName = name, keyAlias = name)
        },
    )

    private val stores = CredentialProvider.entries.associateWith { provider ->
        lazy { openStore(provider.storeName()) }
    }
    private val revisions = CredentialProvider.entries.associateWith { MutableStateFlow(0L) }

    override fun observeCredentialState(provider: CredentialProvider): Flow<CredentialState> =
        revisions.getValue(provider).map { readCredentialState(provider) }.flowOn(dispatcherProvider.io)

    override suspend fun credentialState(provider: CredentialProvider): CredentialState =
        withContext(dispatcherProvider.io) { readCredentialState(provider) }

    override suspend fun fieldStatus(field: CredentialField): StoredCredentialStatus =
        withContext(dispatcherProvider.io) {
            stores.getValue(field.provider).value.credentialStatus(field.storageKey())
        }

    private fun readCredentialState(provider: CredentialProvider): CredentialState {
        val store = stores.getValue(provider).value
        return CredentialState(
            provider,
            CredentialField.entries.filter { it.provider == provider }.map { field ->
                CredentialFieldState(field, store.credentialStatus(field.storageKey()))
            },
        )
    }

    override suspend fun readSecret(
        field: CredentialField,
        authorization: CredentialReadAuthorization,
    ): CredentialSecretReadResult {
        if (authorization is CredentialReadAuthorization.Denied) {
            return CredentialSecretReadResult.Unauthorized(authorization.reason)
        }
        return withContext(dispatcherProvider.io) {
            when (val read = stores.getValue(field.provider).value.readString(field.storageKey())) {
                SecureStringReadResult.Missing -> CredentialSecretReadResult.Missing
                is SecureStringReadResult.Present -> CredentialSecretReadResult.Present(read.value)
                is SecureStringReadResult.Unreadable -> CredentialSecretReadResult.Unreadable
            }
        }
    }

    override suspend fun writeSecrets(values: Map<CredentialField, String?>) = withContext(dispatcherProvider.io) {
        // No suspension between fields. A storage failure can still leave a committed prefix.
        val touched = mutableSetOf<CredentialProvider>()
        try {
            for ((field, value) in values) {
                touched += field.provider
                stores.getValue(field.provider).value.putString(field.storageKey(), value)
            }
        } finally {
            touched.forEach { provider -> revisions.getValue(provider).update { it + 1 } }
        }
    }

    /** Compare account identifiers without exposing their contents to settings writers. */
    suspend fun updateIdentity(provider: CredentialProvider, value: String, beforeChange: suspend () -> Unit) {
        val field = provider.identityField()
        val current = withContext(dispatcherProvider.io) {
            stores.getValue(provider).value.getString(field.storageKey()).orEmpty()
        }
        if (current != value) beforeChange()
        writeSecret(field, value)
    }

    suspend fun importLegacyWebDavUsername(username: String) {
        val field = CredentialField.WEBDAV_USERNAME
        val missing = withContext(dispatcherProvider.io) {
            stores.getValue(field.provider).value.getString(field.storageKey()).isNullOrBlank()
        }
        if (missing) {
            writeSecret(field, username)
        }
    }
}

// Existing installations use these names for both the preferences file and its Keystore alias.
private fun CredentialProvider.storeName(): String = when (this) {
    CredentialProvider.GIT -> "git_credentials"
    CredentialProvider.WEBDAV -> "webdav_credentials"
    CredentialProvider.S3 -> "s3_credentials"
}

private fun CredentialField.storageKey(): String = when (this) {
    CredentialField.GIT_TOKEN -> "github_pat"
    CredentialField.GIT_USERNAME -> "git_username"
    CredentialField.WEBDAV_USERNAME -> "webdav_username"
    CredentialField.WEBDAV_PASSWORD -> "webdav_password"
    CredentialField.S3_ACCESS_KEY_ID -> "s3_access_key_id"
    CredentialField.S3_SECRET_ACCESS_KEY -> "s3_secret_access_key"
    CredentialField.S3_SESSION_TOKEN -> "s3_session_token"
    CredentialField.S3_ENCRYPTION_PASSWORD -> "s3_encryption_password"
    CredentialField.S3_ENCRYPTION_PASSWORD2 -> "s3_encryption_password2"
}
