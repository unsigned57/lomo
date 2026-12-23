package com.lomo.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.testing.fakes.memoryCredentials
import com.lomo.data.testing.testPreferences
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialReadAuthorization
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.repository.CredentialRepository
import com.lomo.domain.repository.SecuritySessionPolicy
import io.mockk.mockk
import kotlinx.coroutines.test.TestScope

internal fun TestScope.migrationStore(
    policy: SecuritySessionPolicy = AuthorizedCredentialReadSessionPolicy,
    storage: DataStore<Preferences> = testPreferences(backgroundScope),
    credentials: RestoreCredentials = RestoreCredentials(),
): SettingsStoreFixture {
    val preferenceUpdates = PreferenceUpdateControl()
    val dataStore = LomoDataStore(FailingPreferencesDataStore(storage, preferenceUpdates))
    val store = DataStoreMigrationSettingsStore(
        dataStore = dataStore,
        credentialRepository = credentials,
        securitySessionPolicy = policy,
        identityReset = mockk(relaxUnitFun = true),
    )
    return SettingsStoreFixture(dataStore, credentials, preferenceUpdates, store)
}

internal class SettingsStoreFixture(
    val dataStore: LomoDataStore,
    val credentials: RestoreCredentials,
    val preferenceUpdates: PreferenceUpdateControl,
    val store: DataStoreMigrationSettingsStore,
)

internal class PreferenceUpdateControl {
    var onPublished: (suspend () -> Unit)? = null
    val failures: MutableList<Throwable> = mutableListOf()
}

private class FailingPreferencesDataStore(
    private val delegate: DataStore<Preferences>,
    private val preferenceUpdates: PreferenceUpdateControl,
) : DataStore<Preferences> by delegate {
    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
        preferenceUpdates.failures.removeFirstOrNull()?.let { throw it }
        val committed = delegate.updateData(transform)
        preferenceUpdates.onPublished?.invoke()
        return committed
    }
}

/** Only the backing secure storage is in-memory. A failed acknowledgement can follow a durable batch. */
internal class RestoreCredentials(private val repository: CredentialRepository = memoryCredentials()) :
    CredentialRepository by repository {
    val commitFailures = mutableListOf<Throwable?>()

    suspend fun value(field: CredentialField): String? = when (
        val read = repository.readSecret(field, CredentialReadAuthorization.Authorized)
    ) {
        is CredentialSecretReadResult.Present -> read.value

        CredentialSecretReadResult.Missing -> null

        is CredentialSecretReadResult.Unauthorized, CredentialSecretReadResult.Unreadable ->
            error("stored field unavailable")
    }

    override suspend fun writeSecrets(values: Map<CredentialField, String?>) {
        repository.writeSecrets(values)
        commitFailures.removeFirstOrNull()?.let { throw it }
    }
}
