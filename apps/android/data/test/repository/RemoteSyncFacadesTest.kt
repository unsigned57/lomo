package com.lomo.data.repository

import androidx.work.Data
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.lomo.data.engine.sync.RemoteSyncBackendProbe
import com.lomo.data.engine.sync.RemoteSyncBoundaryFailure
import com.lomo.data.engine.sync.RemoteSyncCycleRequest
import com.lomo.data.engine.sync.RemoteSyncRepository
import com.lomo.data.engine.sync.RemoteSyncRetryDisposition
import com.lomo.data.engine.sync.RemoteSyncSecretLease
import com.lomo.data.engine.sync.SecretMaterialSource
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.MemorySecretMaterialSource
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.workspaceTest
import com.lomo.data.worker.GitMediaSyncCompanion
import com.lomo.data.worker.RustSyncWorkRequest
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.GitMediaSyncProvider
import com.lomo.domain.model.GitMediaSyncStatus
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.repository.CredentialRepository
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.GitSyncRepository
import com.lomo.domain.repository.S3SyncRepository
import com.lomo.domain.repository.WebDavSyncRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.koin.core.Koin

class RemoteSyncFacadesTest : DataFunSpec() {
    init {
        test("no active backend or missing direct workspace cannot be reported as a successful sync") {
            probeTest { remote ->
                get<LomoDataStore>().setRemoteSyncBackendType("none")
                val git = get<GitSyncRepository>()
                val s3 = get<S3SyncRepository>()
                val dav = get<WebDavSyncRepository>()
                git.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                s3.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                dav.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                git.testConnection().shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                dav.testConnection().shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                s3.testConnection().shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                for (backend in listOf("git", "inbox", "unavailable")) {
                    get<LomoDataStore>().setRemoteSyncBackendType(backend)
                    git.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                }
                remote.queued shouldBe emptyList()
                get<EngineReadinessRepository>().clearWorkspace()
                git.sync(
                    UnifiedSyncOperation.MANUAL_SYNC,
                ).shouldBeInstanceOf<UnifiedSyncResult.Error>().error.providerCode shouldBe
                    "DIRECT_PATH_REQUIRED"
                s3.sync(
                    UnifiedSyncOperation.MANUAL_SYNC,
                ).shouldBeInstanceOf<UnifiedSyncResult.Error>().error.providerCode shouldBe
                    "UNKNOWN"
                dav.sync(
                    UnifiedSyncOperation.MANUAL_SYNC,
                ).shouldBeInstanceOf<UnifiedSyncResult.Error>().error.providerCode shouldBe
                    "UNKNOWN"
                s3.testConnection().shouldBeInstanceOf<UnifiedSyncResult.Error>().error.message shouldBe
                    "S3 sync requires a direct local directory path"
                remote.requests shouldBe emptyList()
            }
        }

        test("an unusable attachment account leaves no live secret lease or work request") {
            probeTest { remote ->
                val settings = get<LomoDataStore>()
                settings.setGitMediaSyncProvider("S3")
                settings.updateS3EndpointUrl("https://object.example.invalid")
                settings.updateS3Region("us-east-1")
                settings.updateS3Bucket("photos")
                val material = MemorySecretMaterialSource().apply {
                    put(CredentialField.S3_ACCESS_KEY_ID.name, "  ".toByteArray())
                    put(CredentialField.S3_SECRET_ACCESS_KEY.name, "synthetic-secret".toByteArray())
                }
                declare<SecretMaterialSource>(material)
                val media = get<GitMediaSyncCompanion>()
                media.runCycle("/notes", GitMediaSyncProvider.S3, false) shouldBe
                    RemoteSyncRetryDisposition.AfterUserAction
                media.status.value shouldBe GitMediaSyncStatus.NeedsConfiguration
                remote.queued shouldBe emptyList()
                remote.assertReleased()
            }
        }

        test("manual sync cannot schedule a different selected backend with the caller's credentials") {
            probeTest { host ->
                val settings = get<LomoDataStore>()
                settings.updateGitRemoteUrl("https://example.invalid/notes.git")
                settings.updateGitBranch("main")
                settings.updateWebDavEndpointUrl("https://dav.example.invalid/notes")
                settings.updateS3EndpointUrl("https://object.example.invalid")
                settings.updateS3Region("us-east-1")
                settings.updateS3Bucket("notes")
                get<CredentialRepository>().writeSecrets(
                    CredentialField.entries.associateWith { "private-" + it.name },
                )
                val git = get<GitSyncRepository>()
                val dav = get<WebDavSyncRepository>()
                val s3 = get<S3SyncRepository>()

                settings.setRemoteSyncBackendType("git")
                dav.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                s3.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                git.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.Accepted>()
                settings.setRemoteSyncBackendType("webdav")
                git.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                dav.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.Accepted>()
                settings.setRemoteSyncBackendType("s3")
                dav.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                s3.sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.Accepted>()

                host.queued.map { work ->
                    work.keyValueMap.values.none { it.toString().contains("private-") } shouldBe true
                    work.getString(RustSyncWorkRequest.INPUT_BACKEND_KIND) to
                        work.getString(RustSyncWorkRequest.INPUT_SECRET_FIELD_KEY)
                } shouldBe listOf(
                    "git" to "GIT_TOKEN",
                    "webdav" to "WEBDAV_PASSWORD",
                    "s3" to "S3_SECRET_ACCESS_KEY",
                )
            }
        }

        test("Git uses the stored branch and remote, reports a snapshot and resets only the selected workspace") {
            probeTest { remote ->
                val preferences = get<LomoDataStore>()
                preferences.updateGitRemoteUrl("https://example.com/repo.git")
                preferences.updateGitBranch("changes")
                val git = get<GitSyncRepository>()
                val result = git.testConnection()
                result shouldBe UnifiedSyncResult.Success(
                    SyncBackendType.GIT,
                    "connected: 7 remote entries (snapshot revision present)",
                )
                val config = remote.requests.single()
                preferences.setRemoteSyncBackendType("git")
                git.sync(UnifiedSyncOperation.REFRESH_SYNC).shouldBeInstanceOf<UnifiedSyncResult.Accepted>()
                val work = remote.queued.single()
                work.getString(RustSyncWorkRequest.INPUT_ENDPOINT_URL) shouldBe config.endpointUrl
                work.getString(RustSyncWorkRequest.INPUT_GIT_BRANCH) shouldBe config.gitBranch
                config.backendKind shouldBe "git"
                config.gitBranch shouldBe "changes"
                config.endpointUrl shouldBe "https://example.com/repo.git"
                git.resetRepository().shouldBeInstanceOf<UnifiedSyncResult.Success>()
                remote.cycleStatus(config.workspaceRoot).hasRecord shouldBe false
            }
        }

        test("S3 tests the configured bucket and prefix and releases its secret after success and failure") {
            probeTest { remote ->
                val preferences = get<LomoDataStore>()
                preferences.updateS3EndpointUrl("https://s3.example.com")
                preferences.updateS3Region("us-east-1")
                preferences.updateS3Bucket("notes-bucket")
                preferences.updateS3Prefix("vault/")
                val s3 = get<S3SyncRepository>()
                val credentials = get<CredentialRepository>()
                credentials.writeSecret(CredentialField.S3_ACCESS_KEY_ID, "user")
                s3.testConnection().shouldBeInstanceOf<UnifiedSyncResult.NotConfigured>()
                credentials.writeSecret(CredentialField.S3_SECRET_ACCESS_KEY, "s3-secret")
                s3.testConnection() shouldBe
                    UnifiedSyncResult.Success(SyncBackendType.S3, "connected: 12 remote entries")
                val config = remote.requests.single()
                preferences.setRemoteSyncBackendType("s3")
                s3.sync(
                    UnifiedSyncOperation.PROCESS_PENDING_CHANGES,
                ).shouldBeInstanceOf<UnifiedSyncResult.Accepted>()
                val work = remote.queued.single()
                work.getString(RustSyncWorkRequest.INPUT_ENDPOINT_URL) shouldBe config.endpointUrl
                work.getString(RustSyncWorkRequest.INPUT_S3_REGION) shouldBe config.s3Region
                work.getString(RustSyncWorkRequest.INPUT_S3_BUCKET) shouldBe config.s3Bucket
                work.getString(RustSyncWorkRequest.INPUT_S3_PREFIX) shouldBe config.s3Prefix
                config.backendKind shouldBe "s3"
                config.identity shouldBe "user"
                config.s3Bucket shouldBe "notes-bucket"
                config.s3Region shouldBe "us-east-1"
                config.s3Prefix shouldBe "vault/"
                remote.assertReleased()
                remote.refuseProbe = true
                val failure = s3.testConnection()
                failure.shouldBeInstanceOf<UnifiedSyncResult.Error>().error.message shouldBe "connect timed out"
                remote.assertReleased()
            }
        }

        test("WebDAV uses the base URL when no endpoint is set and reports an unavailable secret") {
            probeTest { remote ->
                val preferences = get<LomoDataStore>()
                preferences.updateWebDavEndpointUrl("   ")
                preferences.updateWebDavBaseUrl("https://dav.example.com/remote.php/dav")
                get<CredentialRepository>().writeSecrets(
                    mapOf(
                        CredentialField.WEBDAV_USERNAME to "alice",
                        CredentialField.WEBDAV_PASSWORD to "dav-secret",
                    ),
                )
                val dav = get<WebDavSyncRepository>()
                dav.testConnection() shouldBe
                    UnifiedSyncResult.Success(SyncBackendType.WEBDAV, "connected: 5 remote entries")
                val config = remote.requests.single()
                preferences.setRemoteSyncBackendType("webdav")
                dav.sync(
                    UnifiedSyncOperation.PROCESS_PENDING_CHANGES,
                ).shouldBeInstanceOf<UnifiedSyncResult.Accepted>()
                remote.queued.single().getString(RustSyncWorkRequest.INPUT_ENDPOINT_URL) shouldBe config.endpointUrl
                config.backendKind shouldBe "webdav"
                config.identity shouldBe "alice"
                config.endpointUrl shouldBe "https://dav.example.com/remote.php/dav"
                remote.assertReleased()
                remote.locked = true
                val failure = dav.testConnection()
                failure.shouldBeInstanceOf<UnifiedSyncResult.Error>().error.message shouldBe "locked"
                remote.assertReleased()
            }
        }
    }
}

private fun probeTest(block: suspend Koin.(ProbeHost) -> Unit) = workspaceTest { root ->
    val host = ProbeHost(get())
    val work = mockk<WorkManager>()
    every { work.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) } answers {
        host.queued += thirdArg<OneTimeWorkRequest>().workSpec.input
        mockk()
    }
    declare<WorkManager>(work)
    declare<RemoteSyncRepository>(host)
    openLibrary(root)
    block(host)
}

private class ProbeHost(private val native: RemoteSyncRepository) : RemoteSyncRepository by native {
    private val leases = mutableSetOf<String>()
    val queued = mutableListOf<Data>()
    val requests = mutableListOf<RemoteSyncCycleRequest>()
    var refuseProbe = false
    var locked = false

    override fun issueSecretLease(secretBytes: ByteArray, ttlMillis: Long): RemoteSyncSecretLease {
        if (locked) throw RemoteSyncBoundaryFailure("secret", "locked", "after_user_action", "")
        return native.issueSecretLease(secretBytes, ttlMillis).also { leases += it.leaseId }
    }

    override fun probeBackend(request: RemoteSyncCycleRequest): RemoteSyncBackendProbe {
        if (request.backendKind != "git") check(native.probeSecretLease(requireNotNull(request.secretLeaseId)) > 0)
        requests += request
        if (refuseProbe) throw RemoteSyncBoundaryFailure("network", "timeout", "transient", "connect timed out")
        val count = when (request.backendKind) {
            "s3" -> 12
            "webdav" -> 5
            "git" -> 7
            else -> error("unsupported backend")
        }
        return RemoteSyncBackendProbe(request.backendKind, count, request.backendKind == "git", true, false, 20L)
    }

    fun assertReleased() {
        for (id in leases) {
            shouldThrow<RemoteSyncBoundaryFailure> { native.probeSecretLease(id) }.code shouldBe "secret_lease_missing"
        }
    }
}
