package com.lomo.data.repository

import androidx.datastore.preferences.core.Preferences
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.local.datastore.LomoDataStoreKeys
import com.lomo.data.local.datastore.StoredSetting
import com.lomo.data.local.datastore.readSetting
import com.lomo.data.sync.SyncIdentityResetPolicy
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.model.SettingValue
import com.lomo.domain.model.SettingsCatalog
import com.lomo.domain.model.SettingsExportPolicy
import com.lomo.domain.model.SettingsReadModel
import com.lomo.domain.model.SettingsSensitivity
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.repository.CredentialRepository
import com.lomo.domain.repository.SecuritySessionPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

class DataStoreMigrationSettingsStore(
    private val dataStore: LomoDataStore,
    private val credentialRepository: CredentialRepository,
    private val securitySessionPolicy: SecuritySessionPolicy,
    private val identityReset: SyncIdentityResetPolicy,
) : MigrationSettingsStore,
    MigrationSettingsRestoreValidator {
    override suspend fun snapshot(): MigrationSettingsSnapshot {
        val committed = dataStore.readPreferences()
        return MigrationSettingsSnapshot(
            preferences = buildPreferenceSnapshot(committed),
            sensitive = buildSensitiveSnapshot(committed[LomoDataStoreKeys.WEBDAV_USERNAME]),
        )
    }

    override suspend fun validateRestore(snapshot: MigrationSettingsSnapshot): MigrationSettingsValidationReport =
        snapshot.validatedRestore().report

    private data class ValidatedRestore(
        val report: MigrationSettingsValidationReport,
        val plan: OrdinarySettingsRestorePlan,
    )

    private fun MigrationSettingsSnapshot.validatedRestore(): ValidatedRestore {
        val report = toValidationReport()
        val ordinaryPlan = preferences.toOrdinaryRestorePlan(report.ordinary)
        if (report.hasUnsupportedKeys() ||
            (ordinaryPlan is OrdinarySettingsRestorePlan.Restore && report.hasMissingRequiredCoverage())
        ) {
            throw MigrationSettingsCoverageException(report)
        }
        return ValidatedRestore(report, ordinaryPlan)
    }

    override suspend fun restore(snapshot: MigrationSettingsSnapshot) {
        val ordinaryPlan = snapshot.validatedRestore().plan
        val rollbackSnapshot = snapshot()
        val sensitiveSettings = snapshot.sensitive.withLegacyWebDavUsername(snapshot.preferences)
        val restored = when (ordinaryPlan) {
            is OrdinarySettingsRestorePlan.Restore -> snapshot.preferences
            is OrdinarySettingsRestorePlan.Skip -> rollbackSnapshot.preferences
        }
        var ordinaryRestoreAttempted = false
        try {
            // Bulk restore bypasses the per-field mutation repositories: dispose the
            // stale-identity surfaces before the first write lands, same as a settings edit.
            if (rollbackSnapshot.changesSyncIdentity(restored, sensitiveSettings)) {
                identityReset.resetIdentityScopedSyncState()
            }
            // Imports and omission clears are one atomic credential commit: a cancellation
            // observed inside the batch can only land before or after the whole unit, never
            // between two fields — the store therefore never leaves a mixed credential set.
            restoreSensitive(sensitiveSettings)
            ordinaryRestoreAttempted = true
            restorePreferences(ordinaryPlan)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            rollbackRestore(
                rollbackSnapshot = rollbackSnapshot,
                restoreOrdinary = ordinaryRestoreAttempted,
                originalFailure = exception,
            )
            throw exception
        }
    }

    private suspend fun rollbackRestore(
        rollbackSnapshot: MigrationSettingsSnapshot,
        restoreOrdinary: Boolean,
        originalFailure: Throwable,
    ) {
        if (restoreOrdinary) {
            try {
                restorePreferences(rollbackSnapshot.toOrdinaryRestorePlan())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                originalFailure.addSuppressed(error)
            }
        }
        try {
            restoreSensitive(rollbackSnapshot.sensitive)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            originalFailure.addSuppressed(error)
        }
    }

    private fun buildPreferenceSnapshot(stored: Preferences): Map<String, String> = buildMap {
        for (field in catalogAppPreferenceDescriptors) {
            put(field.storageKey, stored.readSetting(field).serializeMigrationValue())
        }
        putSettings(MigrationOrdinarySettings.strings, stored)
        putSettings(MigrationOrdinarySettings.booleans, stored)
        putSettings(MigrationOrdinarySettings.ints, stored)
        for ((name, key) in MigrationOrdinarySettings.optionalStrings) {
            putStringIfPresent(name, stored[key])
        }
        // Older builds read three flags. They are views of the same committed provider selection.
        val selected = SyncBackendType.fromStorageValue(getValue(SettingsKey.SYNC_BACKEND_TYPE))
        put(SettingsKey.GIT_SYNC_ENABLED, (selected == SyncBackendType.GIT).toString())
        put(SettingsKey.WEBDAV_SYNC_ENABLED, (selected == SyncBackendType.WEBDAV).toString())
        put(SettingsKey.S3_SYNC_ENABLED, (selected == SyncBackendType.S3).toString())
    }

    private suspend fun buildSensitiveSnapshot(legacyUsername: String?): Map<String, String> {
        val sensitive = mutableMapOf<String, String>()
        for (field in CredentialField.entries) {
            sensitive.putCredentialIfPresent(field.migrationSensitiveKey(), field)
        }
        // A failed first-open migration can leave a stale plaintext copy. Never promote it
        // before all reads have succeeded or over a newer secure value.
        val legacy = legacyUsername?.trim()
        if (!legacy.isNullOrEmpty()) {
            if (SettingsKey.WEBDAV_STORED_USERNAME !in sensitive) {
                credentialRepository.writeSecret(CredentialField.WEBDAV_USERNAME, legacy)
                sensitive[SettingsKey.WEBDAV_STORED_USERNAME] = legacy
            }
            dataStore.updateWebDavUsername(null)
        }
        return sensitive
    }

    private fun Map<String, String>.withLegacyWebDavUsername(preferences: Map<String, String>): Map<String, String> {
        val legacyUsername = preferences.legacyWebDavUsernameCredentialValue()
        if (legacyUsername == null || SettingsKey.WEBDAV_STORED_USERNAME in this) {
            return this
        }
        return this + (SettingsKey.WEBDAV_STORED_USERNAME to legacyUsername)
    }

    private suspend fun restorePreferences(plan: OrdinarySettingsRestorePlan) {
        when (plan) {
            is OrdinarySettingsRestorePlan.Restore -> dataStore.restoreOrdinarySettings(plan.transaction)

            is OrdinarySettingsRestorePlan.Skip ->
                if (plan.clearsLegacyWebDavUsername && dataStore.webDavUsername.first() != null) {
                    dataStore.updateWebDavUsername(null)
                }
        }
    }

    /** Omitted credentials must also be cleared when restoring a backup or rolling back a failed import. */
    private suspend fun restoreSensitive(sensitive: Map<String, String>) {
        credentialRepository.writeSecrets(
            CredentialField.entries.associateWith { sensitive[it.migrationSensitiveKey()] },
        )
    }

    private suspend fun MutableMap<String, String>.putCredentialIfPresent(key: String, field: CredentialField) {
        when (
            val result =
                credentialRepository.readSecret(
                    field = field,
                    authorization = securitySessionPolicy.authorizeCredentialRead(),
                )
        ) {
            CredentialSecretReadResult.Missing -> Unit

            is CredentialSecretReadResult.Present -> putStringIfPresent(key, result.value)

            CredentialSecretReadResult.Unreadable ->
                error("Migration credential $key is unreadable")

            is CredentialSecretReadResult.Unauthorized ->
                error("Migration credential $key read denied: ${result.reason}")
        }
    }

    internal companion object {
        const val migrationSettingsSchemaVersion = 1
        val catalogAppPreferenceDescriptors =
            SettingsCatalog
                .descriptorsFor(SettingsReadModel.APP_PREFERENCES)
                .filter { descriptor ->
                    descriptor.sensitivity == SettingsSensitivity.NON_SENSITIVE &&
                        descriptor.exportPolicy == SettingsExportPolicy.PLAIN_TEXT
                }
        val appPreferenceDescriptorsByStorageKey =
            catalogAppPreferenceDescriptors.associateBy { descriptor -> descriptor.storageKey }
        val catalogAppPreferenceKeys =
            appPreferenceDescriptorsByStorageKey.keys

        // Retired keys are drained without being restored: GIT/WEBDAV/S3_SYNC_ENABLED were
        // replaced by SYNC_BACKEND_TYPE, so an older backup may carry them but they must
        // not resurrect independent flag facts on this version.
        val legacyDrainPreferenceKeys =
            setOf(
                SettingsKey.WEBDAV_USERNAME,
                SettingsKey.GIT_SYNC_ENABLED,
                SettingsKey.WEBDAV_SYNC_ENABLED,
                SettingsKey.S3_SYNC_ENABLED,
                SettingsKey.DATE_FORMAT_ONLY,
                SettingsKey.TIME_FORMAT_ONLY,
            )
        val requiredOrdinaryPreferenceKeys =
            catalogAppPreferenceKeys + MigrationOrdinarySettings.requiredKeys
        val supportedPreferenceKeys =
            requiredOrdinaryPreferenceKeys + MigrationOrdinarySettings.optionalStrings.keys + legacyDrainPreferenceKeys
        val supportedSensitiveKeys = CredentialField.entries.mapTo(mutableSetOf()) { it.migrationSensitiveKey() }
    }
}

private fun MigrationSettingsValidationReport.hasUnsupportedKeys(): Boolean =
    manifest.unsupportedPreferenceKeys.isNotEmpty() ||
        manifest.unsupportedSensitiveKeys.isNotEmpty()

private fun MigrationSettingsValidationReport.hasMissingRequiredCoverage(): Boolean =
    ordinary.missingRequiredKeys.isNotEmpty() ||
        sensitive.missingRequiredKeys.isNotEmpty() ||
        sensitive.invalidRequiredKeys.isNotEmpty()

private fun <T : Any> MutableMap<String, String>.putSettings(
    settings: Map<String, StoredSetting<T>>,
    stored: Preferences,
) {
    for ((name, setting) in settings) {
        put(name, setting.read(stored).toString())
    }
}

private fun SettingValue.serializeMigrationValue(): String = when (this) {
    is SettingValue.Bool -> value.toString()
    is SettingValue.Decimal -> value.toString()
    is SettingValue.Text -> value
}
