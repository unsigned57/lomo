package com.lomo.app.feature.settings

import com.lomo.app.util.runSuspendCatching
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class SettingsOperations(
    private val scope: CoroutineScope,
    private val onFailure: (SettingsOperationError) -> Unit,
) {
    fun run(action: suspend () -> SettingsOperationError?) {
        scope.launch { action()?.let(onFailure) }
    }

    fun <T> bind(action: suspend (T) -> SettingsOperationError?): (T) -> Unit = { value ->
        run { action(value) }
    }

    fun bind(action: suspend () -> SettingsOperationError?): () -> Unit = { run(action) }
}

class LanShareSettingsActions internal constructor(
    private val operations: SettingsOperations,
    private val settings: SettingsLanShareCoordinator,
    private val errors: SettingsOperationErrorMapper,
) {
    fun updateLanShareEnabled(enabled: Boolean) {
        operations.run {
            runSuspendCatching { settings.updateLanShareEnabled(enabled) }
                .exceptionOrNull()?.let { errors.map(it, "Failed to update LAN share setting") }
        }
    }

    fun updateLanShareDeviceName(deviceName: String) {
        operations.run {
            runSuspendCatching { settings.updateLanShareDeviceName(deviceName) }
                .exceptionOrNull()?.let { errors.map(it, "Failed to update LAN share device name") }
        }
    }
}

class RemoteProviderActions internal constructor(
    private val operations: SettingsOperations,
    private val provider: ProviderSettingsController,
    private val name: String,
    private val perform: suspend (String, suspend () -> Unit) -> SettingsOperationError?,
) {
    private fun update(label: String, action: suspend () -> Unit) {
        operations.run { perform("Failed to update $name $label", action) }
    }

    fun updateEnabled(enabled: Boolean) = update("sync setting") {
        provider.settings.updateSyncEnabled(enabled)
    }

    fun updateAutoSyncEnabled(enabled: Boolean) = update("auto-sync setting") {
        provider.settings.updateAutoSyncEnabled(enabled)
    }

    fun updateAutoSyncInterval(interval: String) = update("auto-sync interval") {
        provider.settings.updateAutoSyncInterval(interval)
    }

    fun updateSyncOnRefresh(enabled: Boolean) = update("sync-on-refresh setting") {
        provider.settings.updateSyncOnRefreshEnabled(enabled)
    }

    fun triggerSyncNow() = operations.run {
        perform("Failed to run $name sync") { provider.settings.triggerSyncNow() }
    }

    fun testConnection() = operations.run {
        provider.testConnection()
        null
    }

    fun resetConnectionTestState() = provider.resetConnectionTestState()
}

class GitSettingsActions internal constructor(operations: SettingsOperations, settings: SettingsGitCoordinator) {
    val provider = RemoteProviderActions(operations, settings.provider, "Git", settings::runWithError)
    val updateGitRemoteUrl = operations.bind(settings.updateGitRemoteUrl)
    val updateGitPat = operations.bind(settings.updateGitPat)
    val updateGitBranch = operations.bind(settings.updateGitBranch)
    val updateGitAuthorName = operations.bind(settings.updateGitAuthorName)
    val updateGitAuthorEmail = operations.bind(settings.updateGitAuthorEmail)
    val isValidGitRemoteUrl = settings.isValidGitRemoteUrl
    val isValidGitBranch = settings.isValidGitBranch
    val resetGitRepository = operations.bind(settings.resetGitRepository)
}

class WebDavSettingsActions internal constructor(operations: SettingsOperations, settings: SettingsWebDavCoordinator) {
    val provider = RemoteProviderActions(operations, settings.provider, "WebDAV", settings::runWithError)
    val updateProvider = operations.bind(settings.updateWebDavProvider)
    val updateBaseUrl = operations.bind(settings.updateWebDavBaseUrl)
    val updateEndpointUrl = operations.bind(settings.updateWebDavEndpointUrl)
    val updateUsername = operations.bind(settings.updateWebDavUsername)
    val updatePassword = operations.bind(settings.updateWebDavPassword)
    val isValidWebDavUrl = settings::isValidWebDavUrl
}

class S3SettingsActions internal constructor(operations: SettingsOperations, settings: SettingsS3Coordinator) {
    val provider = RemoteProviderActions(operations, settings.provider, "S3", settings::runWithError)
    val updateEndpointUrl = operations.bind(settings.updateS3EndpointUrl)
    val updateRegion = operations.bind(settings.updateS3Region)
    val updateBucket = operations.bind(settings.updateS3Bucket)
    val updatePrefix = operations.bind(settings.updateS3Prefix)
    val updateLocalSyncDirectory = operations.bind(settings.updateS3LocalSyncDirectory)
    val updateAccessKeyId = operations.bind(settings.updateS3AccessKeyId)
    val updateSecretAccessKey = operations.bind(settings.updateS3SecretAccessKey)
    val updateSessionToken = operations.bind(settings.updateS3SessionToken)
    val updatePathStyle = operations.bind(settings.updateS3PathStyle)
    val updateEncryptionMode = operations.bind(settings.updateS3EncryptionMode)
    val updateEncryptionPassword = operations.bind(settings.updateS3EncryptionPassword)
    val updateEncryptionPassword2 = operations.bind(settings.updateS3EncryptionPassword2)
    val updateRcloneFilenameEncryption = operations.bind(settings.updateS3RcloneFilenameEncryption)
    val updateRcloneFilenameEncoding = operations.bind(settings.updateS3RcloneFilenameEncoding)
    val updateRcloneDirectoryNameEncryption = operations.bind(settings.updateS3RcloneDirectoryNameEncryption)
    val updateRcloneDataEncryptionEnabled = operations.bind(settings.updateS3RcloneDataEncryptionEnabled)
    val updateRcloneEncryptedSuffix = operations.bind(settings.updateS3RcloneEncryptedSuffix)
    val clearLocalSyncDirectory = operations.bind(settings.clearS3LocalSyncDirectory)
    val isValidEndpointUrl = settings::isValidEndpointUrl
}
