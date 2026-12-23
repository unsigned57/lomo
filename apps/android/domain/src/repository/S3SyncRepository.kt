package com.lomo.domain.repository

import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.S3EncryptionMode
import com.lomo.domain.model.S3PathStyle
import com.lomo.domain.model.S3RcloneFilenameEncoding
import com.lomo.domain.model.S3RcloneFilenameEncryption
import kotlinx.coroutines.flow.Flow

interface S3SyncConnectionConfigurationRepository {
    fun isS3SyncEnabled(): Flow<Boolean>

    fun getEndpointUrl(): Flow<String?>

    fun getRegion(): Flow<String?>

    fun getBucket(): Flow<String?>

    fun getPrefix(): Flow<String?>

    fun getLocalSyncDirectory(): Flow<String?>

    fun getPathStyle(): Flow<S3PathStyle>
}

interface S3SyncBehaviorConfigurationRepository : RemoteSyncSchedule {
    fun getEncryptionMode(): Flow<S3EncryptionMode>

    fun getRcloneFilenameEncryption(): Flow<S3RcloneFilenameEncryption>

    fun getRcloneFilenameEncoding(): Flow<S3RcloneFilenameEncoding>

    fun getRcloneDirectoryNameEncryption(): Flow<Boolean>

    fun getRcloneDataEncryptionEnabled(): Flow<Boolean>

    fun getRcloneEncryptedSuffix(): Flow<String>
}

interface S3SyncConfigurationRepository :
    S3SyncConnectionConfigurationRepository,
    S3SyncBehaviorConfigurationRepository

interface S3SyncConnectionMutationRepository {
    suspend fun setEndpointUrl(url: String)

    suspend fun setRegion(region: String)

    suspend fun setBucket(bucket: String)

    suspend fun setPrefix(prefix: String)

    suspend fun setLocalSyncDirectory(pathOrUri: String)

    suspend fun clearLocalSyncDirectory()

    suspend fun setPathStyle(pathStyle: S3PathStyle)

    suspend fun setAccessKeyId(accessKeyId: String)
}

interface S3SyncEncryptionMutationRepository {
    suspend fun setEncryptionMode(mode: S3EncryptionMode)

    suspend fun setRcloneFilenameEncryption(mode: S3RcloneFilenameEncryption)

    suspend fun setRcloneFilenameEncoding(encoding: S3RcloneFilenameEncoding)

    suspend fun setRcloneDirectoryNameEncryption(enabled: Boolean)

    suspend fun setRcloneDataEncryptionEnabled(enabled: Boolean)

    suspend fun setRcloneEncryptedSuffix(suffix: String)
}

interface S3SyncConfigurationMutationRepository :
    S3SyncConnectionMutationRepository,
    S3SyncEncryptionMutationRepository,
    RemoteSyncScheduleMutation

interface S3SyncRepository :
    S3SyncConfigurationRepository,
    S3SyncConfigurationMutationRepository,
    RemoteSyncProvider {
    override val credentialProvider: CredentialProvider get() = CredentialProvider.S3
    override fun isEnabled(): Flow<Boolean> = isS3SyncEnabled()
}
