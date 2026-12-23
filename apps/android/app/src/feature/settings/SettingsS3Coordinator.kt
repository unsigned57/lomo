package com.lomo.app.feature.settings

import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.PreferenceDefaults
import com.lomo.domain.model.S3EncryptionMode
import com.lomo.domain.model.S3PathStyle
import com.lomo.domain.model.S3RcloneFilenameEncoding
import com.lomo.domain.model.S3RcloneFilenameEncryption
import com.lomo.domain.usecase.S3SyncSettingsUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map

class SettingsS3Coordinator(
    s3SyncSettingsUseCase: S3SyncSettingsUseCase,
    credentialCoordinator: SettingsCredentialCoordinator,
    scope: CoroutineScope,
) {

    val s3EndpointUrl: StateFlow<String> =
        s3SyncSettingsUseCase
            .getEndpointUrl()
            .map { it.orEmpty() }
            .settingsStateIn(scope, "")

    val s3Region: StateFlow<String> =
        s3SyncSettingsUseCase
            .getRegion()
            .map { it.orEmpty() }
            .settingsStateIn(scope, "")

    val s3Bucket: StateFlow<String> =
        s3SyncSettingsUseCase
            .getBucket()
            .map { it.orEmpty() }
            .settingsStateIn(scope, "")

    val s3Prefix: StateFlow<String> =
        s3SyncSettingsUseCase
            .getPrefix()
            .map { it.orEmpty() }
            .settingsStateIn(scope, "")

    val s3LocalSyncDirectory: StateFlow<String> =
        s3SyncSettingsUseCase
            .getLocalSyncDirectory()
            .map { it.orEmpty() }
            .settingsStateIn(scope, "")

    val s3PathStyle: StateFlow<S3PathStyle> =
        s3SyncSettingsUseCase
            .getPathStyle()
            .settingsStateIn(scope, S3PathStyle.AUTO)

    val s3EncryptionMode: StateFlow<S3EncryptionMode> =
        s3SyncSettingsUseCase
            .getEncryptionMode()
            .settingsStateIn(scope, S3EncryptionMode.NONE)

    val s3RcloneFilenameEncryption: StateFlow<S3RcloneFilenameEncryption> =
        s3SyncSettingsUseCase
            .getRcloneFilenameEncryption()
            .settingsStateIn(scope, S3RcloneFilenameEncryption.STANDARD)

    val s3RcloneFilenameEncoding: StateFlow<S3RcloneFilenameEncoding> =
        s3SyncSettingsUseCase
            .getRcloneFilenameEncoding()
            .settingsStateIn(scope, S3RcloneFilenameEncoding.BASE64)

    val s3RcloneDirectoryNameEncryption: StateFlow<Boolean> =
        s3SyncSettingsUseCase
            .getRcloneDirectoryNameEncryption()
            .settingsStateIn(scope, PreferenceDefaults.S3_RCLONE_DIRECTORY_NAME_ENCRYPTION)

    val s3RcloneDataEncryptionEnabled: StateFlow<Boolean> =
        s3SyncSettingsUseCase
            .getRcloneDataEncryptionEnabled()
            .settingsStateIn(scope, PreferenceDefaults.S3_RCLONE_DATA_ENCRYPTION_ENABLED)

    val s3RcloneEncryptedSuffix: StateFlow<String> =
        s3SyncSettingsUseCase
            .getRcloneEncryptedSuffix()
            .settingsStateIn(scope, PreferenceDefaults.S3_RCLONE_ENCRYPTED_SUFFIX)

    val updateS3EndpointUrl: suspend (String) -> SettingsOperationError? =
        { url ->
            runWithError("Failed to update S3 endpoint URL") {
                s3SyncSettingsUseCase.setEndpointUrl(url)
            }
        }

    val updateS3Region: suspend (String) -> SettingsOperationError? =
        { region ->
            runWithError("Failed to update S3 region") {
                s3SyncSettingsUseCase.setRegion(region)
            }
        }

    val updateS3Bucket: suspend (String) -> SettingsOperationError? =
        { bucket ->
            runWithError("Failed to update S3 bucket") {
                s3SyncSettingsUseCase.setBucket(bucket)
            }
        }

    val updateS3Prefix: suspend (String) -> SettingsOperationError? =
        { prefix ->
            runWithError("Failed to update S3 prefix") {
                s3SyncSettingsUseCase.setPrefix(prefix)
            }
        }

    val updateS3LocalSyncDirectory: suspend (String) -> SettingsOperationError? =
        { pathOrUri ->
            runWithError("Failed to update S3 local sync directory") {
                s3SyncSettingsUseCase.setLocalSyncDirectory(pathOrUri)
            }
        }

    val clearS3LocalSyncDirectory: suspend () -> SettingsOperationError? =
        {
            runWithError("Failed to clear S3 local sync directory") {
                s3SyncSettingsUseCase.clearLocalSyncDirectory()
            }
        }

    val updateS3AccessKeyId: suspend (String) -> SettingsOperationError? =
        { accessKeyId ->
            runWithError("Failed to update S3 access key") {
                // Access-key id is canonical remote identity — route through the mutation
                // repository so durable sync state is reset on change. Secret-only fields
                // (secret key, session token, encryption passwords) keep the direct write.
                s3SyncSettingsUseCase.setAccessKeyId(accessKeyId)
            }
        }

    val updateS3SecretAccessKey: suspend (String) -> SettingsOperationError? =
        { secret ->
            runWithError("Failed to update S3 secret access key") {
                credentialCoordinator.repository.writeSecret(CredentialField.S3_SECRET_ACCESS_KEY, secret)
            }
        }

    val updateS3SessionToken: suspend (String) -> SettingsOperationError? =
        { token ->
            runWithError("Failed to update S3 session token") {
                credentialCoordinator.repository.writeSecret(CredentialField.S3_SESSION_TOKEN, token)
            }
        }

    val updateS3PathStyle: suspend (S3PathStyle) -> SettingsOperationError? =
        { pathStyle ->
            runWithError("Failed to update S3 path style") {
                s3SyncSettingsUseCase.setPathStyle(pathStyle)
            }
        }

    val updateS3EncryptionMode: suspend (S3EncryptionMode) -> SettingsOperationError? =
        { mode ->
            runWithError("Failed to update S3 encryption mode") {
                s3SyncSettingsUseCase.setEncryptionMode(mode)
            }
        }

    val updateS3EncryptionPassword: suspend (String) -> SettingsOperationError? =
        { password ->
            runWithError("Failed to update S3 encryption password") {
                credentialCoordinator.repository.writeSecret(CredentialField.S3_ENCRYPTION_PASSWORD, password)
            }
        }

    val updateS3EncryptionPassword2: suspend (String) -> SettingsOperationError? =
        { password ->
            runWithError("Failed to update S3 secondary encryption password") {
                credentialCoordinator.repository.writeSecret(CredentialField.S3_ENCRYPTION_PASSWORD2, password)
            }
        }

    val updateS3RcloneFilenameEncryption: suspend (S3RcloneFilenameEncryption) -> SettingsOperationError? =
        { mode ->
            runWithError("Failed to update S3 rclone filename encryption") {
                s3SyncSettingsUseCase.setRcloneFilenameEncryption(mode)
            }
        }

    val updateS3RcloneFilenameEncoding: suspend (S3RcloneFilenameEncoding) -> SettingsOperationError? =
        { encoding ->
            runWithError("Failed to update S3 rclone filename encoding") {
                s3SyncSettingsUseCase.setRcloneFilenameEncoding(encoding)
            }
        }

    val updateS3RcloneDirectoryNameEncryption: suspend (Boolean) -> SettingsOperationError? =
        { enabled ->
            runWithError("Failed to update S3 directory name encryption") {
                s3SyncSettingsUseCase.setRcloneDirectoryNameEncryption(enabled)
            }
        }

    val updateS3RcloneDataEncryptionEnabled: suspend (Boolean) -> SettingsOperationError? =
        { enabled ->
            runWithError("Failed to update S3 data encryption") {
                s3SyncSettingsUseCase.setRcloneDataEncryptionEnabled(enabled)
            }
        }

    val updateS3RcloneEncryptedSuffix: suspend (String) -> SettingsOperationError? =
        { suffix ->
            runWithError("Failed to update S3 encrypted suffix") {
                s3SyncSettingsUseCase.setRcloneEncryptedSuffix(suffix)
            }
        }

    internal val provider = ProviderSettingsController(
        scope = scope,
        settings = s3SyncSettingsUseCase,
        credentialCoordinator = credentialCoordinator,
    )

    fun isValidEndpointUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        return trimmed.startsWith("https://") || trimmed.startsWith("http://")
    }

    internal suspend fun runWithError(fallbackMessage: String, action: suspend () -> Unit): SettingsOperationError? =
        runSettingsOperation(fallbackMessage, { null }, action)
}
