package com.lomo.domain.testing.fakes

import com.lomo.domain.model.S3EncryptionMode
import com.lomo.domain.model.S3PathStyle
import com.lomo.domain.model.S3RcloneFilenameEncoding
import com.lomo.domain.model.S3RcloneFilenameEncryption
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.model.WebDavProvider
import com.lomo.domain.repository.GitSyncRepository
import com.lomo.domain.repository.RemoteSyncProvider
import com.lomo.domain.repository.S3SyncRepository
import com.lomo.domain.repository.WebDavSyncRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

abstract class FakeRemoteSettings : RemoteSyncProvider {
    private val automatic = MutableStateFlow(false)
    private val interval = MutableStateFlow("30m")
    private val onRefresh = MutableStateFlow(false)
    private val lastSync = MutableStateFlow<Long?>(null)
    private val status = MutableStateFlow<UnifiedSyncState>(UnifiedSyncState.Idle)

    fun setLastSyncTimeMillis(value: Long?) {
        lastSync.value = value
    }

    fun setSyncState(value: UnifiedSyncState) {
        status.value = value
    }

    override fun getAutoSyncEnabled(): Flow<Boolean> = automatic
    override fun getAutoSyncInterval(): Flow<String> = interval
    override fun getSyncOnRefreshEnabled(): Flow<Boolean> = onRefresh
    override fun observeLastSyncTimeMillis(): Flow<Long?> = lastSync
    override fun syncState(): Flow<UnifiedSyncState> = status

    override suspend fun setAutoSyncEnabled(enabled: Boolean) {
        automatic.value = enabled
    }

    override suspend fun setAutoSyncInterval(interval: String) {
        this.interval.value = interval
    }

    override suspend fun setSyncOnRefreshEnabled(enabled: Boolean) {
        onRefresh.value = enabled
    }

    override suspend fun sync(operation: UnifiedSyncOperation) = UnifiedSyncResult.Accepted(backendType, "enqueued")
    override suspend fun testConnection() = UnifiedSyncResult.Success(backendType, "connected")
}

class FakeGitSyncRepository :
    FakeRemoteSettings(),
    GitSyncRepository {
    private val enabled = MutableStateFlow(false)
    private val remoteUrl = MutableStateFlow<String?>(null)
    private val branch = MutableStateFlow("main")
    private val authorName = MutableStateFlow("")
    private val authorEmail = MutableStateFlow("")

    override fun isGitSyncEnabled(): Flow<Boolean> = enabled.asStateFlow()

    override fun getRemoteUrl(): Flow<String?> = remoteUrl.asStateFlow()

    override fun getBranch(): Flow<String> = branch.asStateFlow()

    override suspend fun setRemoteUrl(url: String) {
        remoteUrl.value = url
    }

    override suspend fun setBranch(branch: String) {
        this.branch.value = branch
    }

    override suspend fun setAuthorInfo(name: String, email: String) {
        authorName.value = name
        authorEmail.value = email
    }

    override fun getAuthorName(): Flow<String> = authorName.asStateFlow()

    override fun getAuthorEmail(): Flow<String> = authorEmail.asStateFlow()

    override suspend fun resetRepository() = UnifiedSyncResult.Success(backendType, "reset")
}

class FakeWebDavSyncRepository :
    FakeRemoteSettings(),
    WebDavSyncRepository {
    private val enabled = MutableStateFlow(false)
    private val provider = MutableStateFlow(WebDavProvider.CUSTOM)
    private val baseUrl = MutableStateFlow<String?>(null)
    private val endpointUrl = MutableStateFlow<String?>(null)
    private val username = MutableStateFlow<String?>(null)

    override fun isWebDavSyncEnabled(): Flow<Boolean> = enabled.asStateFlow()

    override fun getProvider(): Flow<WebDavProvider> = provider.asStateFlow()

    override fun getBaseUrl(): Flow<String?> = baseUrl.asStateFlow()

    override fun getEndpointUrl(): Flow<String?> = endpointUrl.asStateFlow()

    override fun getUsername(): Flow<String?> = username.asStateFlow()

    override suspend fun setProvider(provider: WebDavProvider) {
        this.provider.value = provider
    }

    override suspend fun setBaseUrl(url: String) {
        baseUrl.value = url
    }

    override suspend fun setEndpointUrl(url: String) {
        endpointUrl.value = url
    }

    override suspend fun setUsername(username: String) {
        this.username.value = username
    }
}

class FakeS3SyncRepository :
    FakeRemoteSettings(),
    S3SyncRepository {
    private val enabled = MutableStateFlow(false)
    private val endpointUrl = MutableStateFlow<String?>(null)
    private val region = MutableStateFlow<String?>(null)
    private val bucket = MutableStateFlow<String?>(null)
    private val prefix = MutableStateFlow<String?>(null)
    private val localSyncDirectory = MutableStateFlow<String?>(null)
    private val pathStyle = MutableStateFlow(S3PathStyle.AUTO)
    private val encryptionMode = MutableStateFlow(S3EncryptionMode.NONE)
    private val filenameEncryption = MutableStateFlow(S3RcloneFilenameEncryption.STANDARD)
    private val filenameEncoding = MutableStateFlow(S3RcloneFilenameEncoding.BASE64)
    private val directoryNameEncryption = MutableStateFlow(true)
    private val dataEncryptionEnabled = MutableStateFlow(true)
    private val encryptedSuffix = MutableStateFlow(".bin")
    var configuredIdentity: String? = null
        private set

    override fun isS3SyncEnabled(): Flow<Boolean> = enabled.asStateFlow()

    override fun getEndpointUrl(): Flow<String?> = endpointUrl.asStateFlow()

    override fun getRegion(): Flow<String?> = region.asStateFlow()

    override fun getBucket(): Flow<String?> = bucket.asStateFlow()

    override fun getPrefix(): Flow<String?> = prefix.asStateFlow()

    override fun getLocalSyncDirectory(): Flow<String?> = localSyncDirectory.asStateFlow()

    override fun getPathStyle(): Flow<S3PathStyle> = pathStyle.asStateFlow()

    override fun getEncryptionMode(): Flow<S3EncryptionMode> = encryptionMode.asStateFlow()

    override fun getRcloneFilenameEncryption(): Flow<S3RcloneFilenameEncryption> = filenameEncryption.asStateFlow()

    override fun getRcloneFilenameEncoding(): Flow<S3RcloneFilenameEncoding> = filenameEncoding.asStateFlow()

    override fun getRcloneDirectoryNameEncryption(): Flow<Boolean> = directoryNameEncryption.asStateFlow()

    override fun getRcloneDataEncryptionEnabled(): Flow<Boolean> = dataEncryptionEnabled.asStateFlow()

    override fun getRcloneEncryptedSuffix(): Flow<String> = encryptedSuffix.asStateFlow()

    override suspend fun setEndpointUrl(url: String) {
        endpointUrl.value = url
    }

    override suspend fun setRegion(region: String) {
        this.region.value = region
    }

    override suspend fun setBucket(bucket: String) {
        this.bucket.value = bucket
    }

    override suspend fun setPrefix(prefix: String) {
        this.prefix.value = prefix
    }

    override suspend fun setLocalSyncDirectory(pathOrUri: String) {
        localSyncDirectory.value = pathOrUri
    }

    override suspend fun clearLocalSyncDirectory() {
        localSyncDirectory.value = null
    }

    override suspend fun setPathStyle(pathStyle: S3PathStyle) {
        this.pathStyle.value = pathStyle
    }

    override suspend fun setAccessKeyId(accessKeyId: String) {
        configuredIdentity = accessKeyId
    }

    override suspend fun setEncryptionMode(mode: S3EncryptionMode) {
        encryptionMode.value = mode
    }

    override suspend fun setRcloneFilenameEncryption(mode: S3RcloneFilenameEncryption) {
        filenameEncryption.value = mode
    }

    override suspend fun setRcloneFilenameEncoding(encoding: S3RcloneFilenameEncoding) {
        filenameEncoding.value = encoding
    }

    override suspend fun setRcloneDirectoryNameEncryption(enabled: Boolean) {
        directoryNameEncryption.value = enabled
    }

    override suspend fun setRcloneDataEncryptionEnabled(enabled: Boolean) {
        dataEncryptionEnabled.value = enabled
    }

    override suspend fun setRcloneEncryptedSuffix(suffix: String) {
        encryptedSuffix.value = suffix
    }
}
