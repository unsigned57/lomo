package com.lomo.app.testing.fakes

import com.lomo.domain.model.S3EncryptionMode
import com.lomo.domain.model.S3PathStyle
import com.lomo.domain.model.S3RcloneFilenameEncoding
import com.lomo.domain.model.S3RcloneFilenameEncryption
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.repository.S3SyncRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class FakeS3SyncRepository : S3SyncRepository {
    private val _isS3SyncEnabled = MutableStateFlow(false)
    private val _syncOnRefreshEnabled = MutableStateFlow(false)

    fun updateS3SyncEnabled(enabled: Boolean) {
        _isS3SyncEnabled.value = enabled
    }

    fun updateSyncOnRefreshEnabled(enabled: Boolean) {
        _syncOnRefreshEnabled.value = enabled
    }

    override fun isS3SyncEnabled(): Flow<Boolean> = _isS3SyncEnabled.asStateFlow()
    override fun getSyncOnRefreshEnabled(): Flow<Boolean> = _syncOnRefreshEnabled.asStateFlow()

    override suspend fun setSyncOnRefreshEnabled(enabled: Boolean) {
        _syncOnRefreshEnabled.value = enabled
    }

    override fun getEndpointUrl(): Flow<String?> = MutableStateFlow(null)
    override suspend fun setEndpointUrl(url: String) {}
    override fun getRegion(): Flow<String?> = MutableStateFlow(null)
    override suspend fun setRegion(region: String) {}
    private val bucket = MutableStateFlow<String?>(null)
    override fun getBucket(): Flow<String?> = bucket
    override suspend fun setBucket(bucket: String) {
        this.bucket.value = bucket
    }

    override fun getPrefix(): Flow<String?> = MutableStateFlow(null)
    override suspend fun setPrefix(prefix: String) {}
    private val localSyncDirectory = MutableStateFlow<String?>(null)
    override fun getLocalSyncDirectory(): Flow<String?> = localSyncDirectory
    override suspend fun setLocalSyncDirectory(pathOrUri: String) {
        this.localSyncDirectory.value = pathOrUri
    }

    override suspend fun clearLocalSyncDirectory() {
        localSyncDirectory.value = null
    }
    private val pathStyle = MutableStateFlow<S3PathStyle>(S3PathStyle.AUTO)
    override fun getPathStyle(): Flow<S3PathStyle> = pathStyle
    override suspend fun setPathStyle(pathStyle: S3PathStyle) {
        this.pathStyle.value = pathStyle
    }

    private val encryptionMode = MutableStateFlow<S3EncryptionMode>(S3EncryptionMode.NONE)
    override fun getEncryptionMode(): Flow<S3EncryptionMode> = encryptionMode
    override suspend fun setEncryptionMode(mode: S3EncryptionMode) {
        this.encryptionMode.value = mode
    }

    private val rcloneFilenameEncryption = MutableStateFlow<S3RcloneFilenameEncryption>(
        S3RcloneFilenameEncryption.STANDARD,
    )
    override fun getRcloneFilenameEncryption(): Flow<S3RcloneFilenameEncryption> = rcloneFilenameEncryption
    override suspend fun setRcloneFilenameEncryption(mode: S3RcloneFilenameEncryption) {
        this.rcloneFilenameEncryption.value = mode
    }

    private val rcloneFilenameEncoding = MutableStateFlow<S3RcloneFilenameEncoding>(S3RcloneFilenameEncoding.BASE64)
    override fun getRcloneFilenameEncoding(): Flow<S3RcloneFilenameEncoding> = rcloneFilenameEncoding
    override suspend fun setRcloneFilenameEncoding(encoding: S3RcloneFilenameEncoding) {
        this.rcloneFilenameEncoding.value = encoding
    }

    private val rcloneDirectoryNameEncryption = MutableStateFlow<Boolean>(true)
    override fun getRcloneDirectoryNameEncryption(): Flow<Boolean> = rcloneDirectoryNameEncryption
    override suspend fun setRcloneDirectoryNameEncryption(enabled: Boolean) {
        this.rcloneDirectoryNameEncryption.value = enabled
    }

    private val rcloneDataEncryptionEnabled = MutableStateFlow<Boolean>(true)
    override fun getRcloneDataEncryptionEnabled(): Flow<Boolean> = rcloneDataEncryptionEnabled
    override suspend fun setRcloneDataEncryptionEnabled(enabled: Boolean) {
        this.rcloneDataEncryptionEnabled.value = enabled
    }

    private val rcloneEncryptedSuffix = MutableStateFlow<String>(".bin")
    override fun getRcloneEncryptedSuffix(): Flow<String> = rcloneEncryptedSuffix
    override suspend fun setRcloneEncryptedSuffix(suffix: String) {
        this.rcloneEncryptedSuffix.value = suffix
    }

    override fun getAutoSyncEnabled(): Flow<Boolean> = MutableStateFlow(false)
    override suspend fun setAutoSyncEnabled(enabled: Boolean) {}
    override fun getAutoSyncInterval(): Flow<String> = MutableStateFlow("15m")
    override suspend fun setAutoSyncInterval(interval: String) {}
    override fun observeLastSyncTimeMillis(): Flow<Long?> = MutableStateFlow(null)

    override suspend fun setAccessKeyId(accessKeyId: String) {}
    override suspend fun sync(operation: UnifiedSyncOperation) = UnifiedSyncResult.Success(backendType, "")

    override suspend fun testConnection() = UnifiedSyncResult.Success(backendType, "")

    override fun syncState(): Flow<UnifiedSyncState> = MutableStateFlow(UnifiedSyncState.Idle)
}
