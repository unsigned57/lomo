package com.lomo.domain.usecase

import com.lomo.domain.model.S3EncryptionMode
import com.lomo.domain.model.S3PathStyle
import com.lomo.domain.model.S3RcloneFilenameEncoding
import com.lomo.domain.model.S3RcloneFilenameEncryption
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncPhase
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.model.WebDavProvider
import com.lomo.domain.repository.SyncPolicyRepository
import com.lomo.domain.testing.DomainFunSpec
import com.lomo.domain.testing.fakes.FakeGitSyncRepository
import com.lomo.domain.testing.fakes.FakeMemoMutationRepository
import com.lomo.domain.testing.fakes.FakeS3SyncRepository
import com.lomo.domain.testing.fakes.FakeSyncPolicyRepository
import com.lomo.domain.testing.fakes.FakeUnifiedSyncProvider
import com.lomo.domain.testing.fakes.FakeWebDavSyncRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class RemoteSyncSettingsTest : DomainFunSpec() {
    private val policy = FakeSyncPolicyRepository()
    private val git = FakeGitSyncRepository()
    private val dav = FakeWebDavSyncRepository()
    private val s3 = FakeS3SyncRepository()
    private val storage = FakeMemoMutationRepository()
    private val gitRemote = FakeUnifiedSyncProvider(SyncBackendType.GIT)
    private val sync = SyncAndRebuildUseCase(storage, SyncProviderRegistry(setOf(gitRemote)), policy)

    init {
        val providers = listOf(SyncBackendType.GIT, SyncBackendType.WEBDAV, SyncBackendType.S3)
        for (backend in providers) {
            test("$backend publishes the selected backend and new schedule, then disables it") {
                runTest {
                    lateinit var settings: RemoteSyncSettings
                    var scheduledInterval: String? = null
                    val scheduler = object : SyncPolicyRepository by policy {
                        override suspend fun applyRemoteSyncPolicy() {
                            policy.applyRemoteSyncPolicy()
                            scheduledInterval = if (settings.getAutoSyncEnabled().first()) {
                                settings.getAutoSyncInterval().first()
                            } else {
                                null
                            }
                        }
                    }
                    settings = when (backend) {
                        SyncBackendType.GIT -> GitSyncSettingsUseCase(git, scheduler, sync, GitRemoteUrlUseCase())
                        SyncBackendType.WEBDAV -> WebDavSyncSettingsUseCase(dav, scheduler, sync)
                        SyncBackendType.S3 -> S3SyncSettingsUseCase(s3, scheduler, sync)
                        else -> error("not a remote settings provider")
                    }
                    settings.updateSyncEnabled(true)
                    policy.appliedBackend shouldBe backend
                    settings.updateAutoSyncEnabled(true)
                    scheduledInterval shouldBe settings.getAutoSyncInterval().first()
                    settings.updateAutoSyncInterval("1h")
                    scheduledInterval shouldBe "1h"
                    settings.updateSyncOnRefreshEnabled(true)
                    settings.getSyncOnRefreshEnabled().first() shouldBe true
                    settings.updateAutoSyncEnabled(false)
                    scheduledInterval shouldBe null
                    settings.updateSyncEnabled(false)
                    policy.appliedBackend shouldBe SyncBackendType.NONE
                }
            }
        }

        test("Git preserves a valid branch after invalid edits and normalizes the remote URL") {
            runTest {
                val settings = GitSyncSettingsUseCase(git, policy, sync, GitRemoteUrlUseCase())
                settings.updateRemoteUrl(" https://example.com/org/repo.git/ ")
                settings.updateBranch(" release-2 ")
                settings.setAuthorInfo("Lomo", "lomo@example.com")
                for (invalid in listOf("", "feature/x", "wip.lock", "a..b", "-wip")) {
                    shouldThrow<IllegalArgumentException> { settings.updateBranch(invalid) }
                }
                settings.getRemoteUrl().first() shouldBe "https://example.com/org/repo.git"
                settings.getBranch().first() shouldBe "release-2"
                settings.getAuthorName().first() shouldBe "Lomo"
                settings.getAuthorEmail().first() shouldBe "lomo@example.com"
            }
        }

        test("testing a connection leaves notes alone and a manual sync refreshes the workspace") {
            runTest {
                val settings = GitSyncSettingsUseCase(git, policy, sync, GitRemoteUrlUseCase())
                settings.updateSyncEnabled(true)
                settings.testConnection() shouldBe UnifiedSyncResult.Success(SyncBackendType.GIT, "connected")
                storage.refreshMemosCallCount shouldBe 0
                settings.triggerSyncNow()
                gitRemote.syncRequests shouldBe listOf(UnifiedSyncOperation.MANUAL_SYNC)
                storage.refreshMemosCallCount shouldBe 1
                val running = UnifiedSyncState.Running(SyncBackendType.GIT, UnifiedSyncPhase.PULLING)
                git.setSyncState(running)
                settings.syncState().first() shouldBe running
                settings.observeLastSyncTimeMillis().first() shouldBe null
                git.setLastSyncTimeMillis(1234L)
                settings.observeLastSyncTimeMillis().first() shouldBe 1234L
            }
        }

        test("WebDAV keeps the server base and endpoint distinct when reopened") {
            runTest {
                val settings = WebDavSyncSettingsUseCase(dav, policy, sync)
                settings.setProvider(WebDavProvider.NEXTCLOUD)
                settings.setBaseUrl("https://dav.example.com")
                settings.setEndpointUrl("https://dav.example.com/files")
                settings.setUsername("alice")
                dav.setSyncState(UnifiedSyncState.Running(SyncBackendType.WEBDAV, UnifiedSyncPhase.DOWNLOADING))
                val restored = WebDavSyncSettingsUseCase(dav, policy, sync)
                restored.getProvider().first() shouldBe WebDavProvider.NEXTCLOUD
                restored.getBaseUrl().first() shouldBe "https://dav.example.com"
                restored.getEndpointUrl().first() shouldBe "https://dav.example.com/files"
                restored.getUsername().first() shouldBe "alice"
                restored.syncState().first() shouldBe UnifiedSyncState.Running(
                    SyncBackendType.WEBDAV,
                    UnifiedSyncPhase.DOWNLOADING,
                )
            }
        }

        test("S3 connection, local directory and rclone settings survive reopening independently") {
            runTest {
                val settings = S3SyncSettingsUseCase(s3, policy, sync)
                settings.setEndpointUrl("https://s3.example.com")
                settings.setRegion("ap-southeast-1")
                settings.setBucket("vault")
                settings.setPrefix("obsidian")
                settings.setLocalSyncDirectory("content://tree/primary%3AObsidian")
                settings.setPathStyle(S3PathStyle.PATH_STYLE)
                settings.setAccessKeyId("ak")
                s3.configuredIdentity shouldBe "ak"
                settings.setEncryptionMode(S3EncryptionMode.RCLONE_CRYPT)
                settings.setRcloneFilenameEncryption(S3RcloneFilenameEncryption.OBFUSCATE)
                settings.setRcloneFilenameEncoding(S3RcloneFilenameEncoding.BASE32768)
                settings.setRcloneDirectoryNameEncryption(false)
                settings.setRcloneDataEncryptionEnabled(false)
                settings.setRcloneEncryptedSuffix("none")
                s3.setSyncState(UnifiedSyncState.Running(SyncBackendType.S3, UnifiedSyncPhase.UPLOADING))
                val reopened = S3SyncSettingsUseCase(s3, policy, sync)
                reopened.getLocalSyncDirectory().first() shouldBe "content://tree/primary%3AObsidian"
                reopened.clearLocalSyncDirectory()
                reopened.getLocalSyncDirectory().first() shouldBe null
                reopened.getEndpointUrl().first() shouldBe "https://s3.example.com"
                reopened.getRegion().first() shouldBe "ap-southeast-1"
                reopened.getBucket().first() shouldBe "vault"
                reopened.getPrefix().first() shouldBe "obsidian"
                reopened.getPathStyle().first() shouldBe S3PathStyle.PATH_STYLE
                reopened.getEncryptionMode().first() shouldBe S3EncryptionMode.RCLONE_CRYPT
                reopened.getRcloneFilenameEncryption().first() shouldBe S3RcloneFilenameEncryption.OBFUSCATE
                reopened.getRcloneFilenameEncoding().first() shouldBe S3RcloneFilenameEncoding.BASE32768
                reopened.getRcloneDirectoryNameEncryption().first() shouldBe false
                reopened.getRcloneDataEncryptionEnabled().first() shouldBe false
                reopened.getRcloneEncryptedSuffix().first() shouldBe "none"
                reopened.syncState().first() shouldBe UnifiedSyncState.Running(
                    SyncBackendType.S3,
                    UnifiedSyncPhase.UPLOADING,
                )
            }
        }
    }
}
