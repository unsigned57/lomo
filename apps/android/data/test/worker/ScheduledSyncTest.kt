package com.lomo.data.worker

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import com.lomo.data.engine.media.WorkspaceFilesystemRoot
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.local.datastore.LomoDataStoreKeys
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.MemorySecretMaterialSource
import com.lomo.data.testing.switchingPreferences
import com.lomo.data.testing.testLomoDataStore
import com.lomo.data.testing.testPreferences
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.time.Duration

class ScheduledSyncTest : DataFunSpec() {
    init {
        test("a change of account cannot combine the old selection with the next account's remote") {
            runTest {
                val work = preferencesOf(
                    LomoDataStoreKeys.SYNC_BACKEND_TYPE to "git",
                    LomoDataStoreKeys.GIT_REMOTE_URL to "https://example.invalid/work.git",
                    LomoDataStoreKeys.GIT_BRANCH to "office",
                )
                val home = preferencesOf(
                    LomoDataStoreKeys.SYNC_BACKEND_TYPE to "webdav",
                    LomoDataStoreKeys.GIT_REMOTE_URL to "https://example.invalid/home.git",
                    LomoDataStoreKeys.GIT_BRANCH to "personal",
                )
                val queue = SyncQueue(LomoDataStore(switchingPreferences(work, home)))
                queue.scheduler.enqueueOneShot(CredentialProvider.GIT) shouldBe SyncAdmission.ACCEPTED
                val request = queue.submitted.single()
                request.endpointUrl shouldBe "https://example.invalid/work.git"
                request.gitBranch shouldBe "office"
                queue.scheduler.enqueueOneShot(CredentialProvider.GIT) shouldBe SyncAdmission.NOT_CONFIGURED
                queue.submitted shouldBe listOf(request)
            }
        }

        test("unavailable preferences preserve existing work and cannot queue a new sync") {
            runTest {
                val storage = object : DataStore<Preferences> by testPreferences(backgroundScope) {
                    override val data = flow<Preferences> { throw IOException("disk offline") }
                }
                val queue = SyncQueue(LomoDataStore(storage))
                queue.scheduler.reschedule()
                queue.periodic shouldBe setOf(RustSyncWorker.WORK_NAME)
                queue.scheduler.enqueueOneShot(CredentialProvider.GIT) shouldBe SyncAdmission.NOT_CONFIGURED
                queue.submitted shouldBe emptyList()
            }
        }

        test("automatic sync uses the interval and destination of the same saved account") {
            runTest {
                val work = preferencesOf(
                    LomoDataStoreKeys.SYNC_BACKEND_TYPE to "git",
                    LomoDataStoreKeys.GIT_REMOTE_URL to "https://example.invalid/office.git",
                    LomoDataStoreKeys.GIT_AUTO_SYNC_ENABLED to true,
                    LomoDataStoreKeys.GIT_AUTO_SYNC_INTERVAL to "6h",
                )
                val disabled = preferencesOf(LomoDataStoreKeys.SYNC_BACKEND_TYPE to "none")
                val queue = SyncQueue(LomoDataStore(switchingPreferences(work, disabled)))
                queue.scheduler.reschedule()
                queue.submitted.single().endpointUrl shouldBe "https://example.invalid/office.git"
                queue.interval shouldBe Duration.ofHours(6)
                queue.scheduler.reschedule()
                queue.periodic shouldBe emptySet()
            }
        }

        test("the work request carries branch and author, leaving credentials in secure storage") {
            runTest {
                val settings = testLomoDataStore(backgroundScope)
                settings.setRemoteSyncBackendType("git")
                settings.updateGitRemoteUrl("https://example.com/repo.git")
                settings.updateGitBranch("master")
                settings.updateGitAuthor("Alice", "alice@example.com")
                val queue = SyncQueue(settings)
                queue.credentials.put(CredentialField.GIT_USERNAME.name, "alice".toByteArray())

                queue.scheduler.enqueueOneShot(CredentialProvider.GIT) shouldBe SyncAdmission.ACCEPTED
                val request = queue.submitted.single()
                request.backendKind shouldBe "git"
                request.endpointUrl shouldBe "https://example.com/repo.git"
                request.gitBranch shouldBe "master"
                request.gitAuthorName shouldBe "Alice"
                request.gitAuthorEmail shouldBe "alice@example.com"
                request.identityFieldKey shouldBe CredentialField.GIT_USERNAME.name
                request.secretFieldKey shouldBe CredentialField.GIT_TOKEN.name
            }
        }

        test("credential-bearing URLs, absent remotes and empty branches cannot reach the work queue") {
            runTest {
                val settings = testLomoDataStore(backgroundScope)
                val queue = SyncQueue(settings)
                settings.setRemoteSyncBackendType("git")
                queue.scheduler.enqueueOneShot(CredentialProvider.GIT) shouldBe SyncAdmission.NOT_CONFIGURED
                settings.updateGitRemoteUrl("https://alice:s3cret@example.com/repo.git")
                queue.scheduler.enqueueOneShot(CredentialProvider.GIT) shouldBe SyncAdmission.NOT_CONFIGURED
                settings.updateGitRemoteUrl("https://example.com/repo.git")
                settings.updateGitBranch("   ")
                queue.scheduler.enqueueOneShot(CredentialProvider.GIT) shouldBe SyncAdmission.NOT_CONFIGURED
                queue.submitted shouldBe emptyList()
            }
        }
    }
}

private class SyncQueue(settings: LomoDataStore) {
    val credentials = MemorySecretMaterialSource()
    val submitted = mutableListOf<RustSyncWorkRequest>()
    val periodic = mutableSetOf(RustSyncWorker.WORK_NAME)
    var interval: Duration? = null
    private val manager = mockk<WorkManager>()
    val scheduler = RustSyncScheduler(
        lazy { manager },
        settings,
        WorkspaceFilesystemRoot { "/notes" },
        identityMaterial = credentials,
    )

    init {
        every { manager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) } answers {
            submitted += RustSyncWorker.resolveWorkRequest(thirdArg<OneTimeWorkRequest>().workSpec.input)
            mockk()
        }
        every { manager.enqueueUniquePeriodicWork(any(), any(), any()) } answers {
            val work = thirdArg<PeriodicWorkRequest>().workSpec
            periodic += firstArg<String>()
            interval = Duration.ofMillis(work.intervalDuration)
            submitted += RustSyncWorker.resolveWorkRequest(work.input)
            mockk()
        }
        every { manager.cancelUniqueWork(any()) } answers {
            periodic.remove(firstArg<String>())
            mockk()
        }
    }
}
