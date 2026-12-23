package com.lomo.data.di

import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.lomo.data.engine.sync.SecretMaterialSource
import com.lomo.data.repository.MigrationSettingsStore
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.withDataModules
import com.lomo.data.worker.RustSyncWorkRequest
import com.lomo.data.worker.RustSyncWorker
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.ImageLocationSnapshot
import com.lomo.domain.model.SecuritySessionState
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.AppPreferencesSnapshotRepository
import com.lomo.domain.repository.AppUpdateRepository
import com.lomo.domain.repository.CredentialRepository
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.MemoLookup
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoStatisticsRepository
import com.lomo.domain.repository.SecuritySessionController
import com.lomo.domain.repository.SecuritySessionPolicy
import com.lomo.domain.repository.StoragePreferencesRepository
import com.lomo.domain.repository.SyncInboxPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.repository.WorkspaceMutationLease
import com.lomo.domain.repository.WorkspaceStateResolver
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.koin.core.parameter.parametersOf
import org.koin.core.qualifier.named
import org.koin.dsl.module

class DataCapabilitiesTest : DataFunSpec() {
    init {
        test("settings, sharing and app lock see the same persisted choices") {
            runTest {
                withDataModules {
                    val settings = get<AppConfigRepository>()
                    val inbox = get<SyncInboxPreferencesRepository>()
                    settings.setSyncInboxEnabled(true)
                    inbox.isSyncInboxEnabled().first() shouldBe true
                    settings.setShareCardSignatureText("handwritten")
                    get<AppPreferencesSnapshotRepository>().observeAppPreferenceSnapshot()
                        .first().shareCardSignatureText shouldBe "handwritten"
                    get<StoragePreferencesRepository>().setStorageFilenameFormat("yyyy-MM-dd")
                    settings.getStorageFilenameFormat().first() shouldBe "yyyy-MM-dd"

                    settings.setAppLockEnabled(true)
                    settings.isAppLockEnabled().first() shouldBe true
                    val session = get<SecuritySessionPolicy>()
                    session.current() shouldBe SecuritySessionState.Locked
                    val controller = get<SecuritySessionController>()
                    controller.recordAuthenticated()
                    session.current() shouldBe SecuritySessionState.Unlocked
                    controller.recordBackgrounded()
                    session.current() shouldBe SecuritySessionState.Locked
                }
            }
        }

        test("credentials leave the device only in the sensitive section and restore to the original providers") {
            runTest {
                withDataModules {
                    val credentials = get<CredentialRepository>()
                    val store = get<MigrationSettingsStore>()
                    val session = get<SecuritySessionPolicy>()
                    val secrets = CredentialField.entries.associateWith { "synthetic-share-secret-$it" }
                    credentials.writeSecrets(secrets)
                    val archive = store.snapshot()

                    archive.preferences.values.none { "synthetic-share-secret-" in it } shouldBe true
                    archive.sensitive shouldBe mapOf(
                        "gitToken" to secrets.getValue(CredentialField.GIT_TOKEN),
                        "gitUsername" to secrets.getValue(CredentialField.GIT_USERNAME),
                        "webDavStoredUsername" to secrets.getValue(CredentialField.WEBDAV_USERNAME),
                        "webDavPassword" to secrets.getValue(CredentialField.WEBDAV_PASSWORD),
                        "s3AccessKeyId" to secrets.getValue(CredentialField.S3_ACCESS_KEY_ID),
                        "s3SecretAccessKey" to secrets.getValue(CredentialField.S3_SECRET_ACCESS_KEY),
                        "s3SessionToken" to secrets.getValue(CredentialField.S3_SESSION_TOKEN),
                        "s3EncryptionPassword" to secrets.getValue(CredentialField.S3_ENCRYPTION_PASSWORD),
                        "s3EncryptionPassword2" to secrets.getValue(CredentialField.S3_ENCRYPTION_PASSWORD2),
                    )
                    archive.sensitive.keys.intersect(archive.preferences.keys) shouldBe emptySet()
                    credentials.writeSecrets(secrets.mapValues { null })
                    store.restore(archive)
                    for ((field, value) in secrets) {
                        credentials.readSecret(field, session.authorizeCredentialRead()) shouldBe
                            CredentialSecretReadResult.Present(value)
                    }
                }
            }
        }

        test("locked sync waits for authentication and only the pending work resumes once") {
            runTest {
                val queued = mutableListOf<Data>()
                val manager = mockk<WorkManager>()
                every {
                    manager.enqueueUniqueWork(
                        RustSyncWorker.DEFERRED_WORK_NAME,
                        ExistingWorkPolicy.REPLACE,
                        any<OneTimeWorkRequest>(),
                    )
                } answers {
                    queued += thirdArg<OneTimeWorkRequest>().workSpec.input
                    mockk()
                }
                withDataModules(
                    module {
                        single<WorkManager> { manager }
                    },
                ) {
                    get<CredentialRepository>().writeSecret(CredentialField.GIT_TOKEN, "session-token")
                    get<AppConfigRepository>().setAppLockEnabled(true)
                    val session = get<SecuritySessionPolicy>()
                    val controller = get<SecuritySessionController>()
                    val material = get<SecretMaterialSource>()
                    val pending = workDataOf(
                        RustSyncWorkRequest.INPUT_WORKSPACE_ROOT to "/ws",
                        RustSyncWorkRequest.INPUT_BACKEND_KIND to "git",
                    )
                    session.current() shouldBe SecuritySessionState.Locked
                    val parameters = mockk<WorkerParameters>(relaxed = true)
                    every { parameters.inputData } returns pending
                    val worker = get<ListenableWorker>(named(RustSyncWorker::class.java.name)) {
                        parametersOf(parameters)
                    }
                    worker.shouldBeInstanceOf<CoroutineWorker>().doWork()
                        .shouldBeInstanceOf<ListenableWorker.Result.Success>()
                    suspend fun readToken() = withContext(Dispatchers.IO) {
                        material.readSecretBytes(CredentialField.GIT_TOKEN.name)?.decodeToString()
                    }
                    readToken() shouldBe null
                    testScheduler.runCurrent()
                    queued shouldBe emptyList()

                    controller.recordAuthenticated()
                    readToken() shouldBe "session-token"
                    testScheduler.runCurrent()
                    queued shouldBe listOf(pending)
                    controller.recordBackgrounded()
                    readToken() shouldBe null
                    controller.recordAuthenticated()
                    testScheduler.runCurrent()
                    queued shouldBe listOf(pending)
                }
            }
        }

        test("resolving workspace services cannot authorize writes or open a vault") {
            runTest {
                withDataModules {
                    get<AppUpdateRepository>()
                    get<SyncInboxRepository>().syncState().first() shouldBe UnifiedSyncState.Idle
                    get<MediaRepository>().observeImageLocations().first() shouldBe ImageLocationSnapshot.Ready(
                        emptyMap(),
                    )
                    get<MemoLookup>()
                    get<MemoMutationRepository>()
                    get<WorkspaceStateResolver>()
                    get<MemoQueryRepository>().getMemoCount() shouldBe 0
                    get<MemoStatisticsRepository>().getSidebarStatisticsFlow().first().memoCount shouldBe 0
                    val lease = get<WorkspaceMutationLease>()
                    val engine = get<EngineReadinessRepository>()
                    engine.readiness.value shouldBe EngineReadiness.Opening
                    engine.mount.value.admitsProjectionReads shouldBe false
                    lease.isWritable() shouldBe false
                    lease.withWriteOrNull { error("no workspace selected") } shouldBe null
                }
            }
        }

        test("direct paths and document trees replace each other independently in each storage area") {
            runTest {
                withDataModules {
                    val settings = get<AppConfigRepository>()
                    val directories = get<DirectorySettingsRepository>()
                    for (area in StorageArea.entries) {
                        directories.currentLocation(area) shouldBe null
                        for (raw in listOf("CONTENT://provider/tree/${area.name}", "/local/${area.name}")) {
                            val selected = StorageLocation(raw)
                            settings.applyLocation(StorageAreaUpdate(area, selected))
                            directories.currentLocation(area) shouldBe selected
                            directories.observeLocation(area).first() shouldBe selected
                        }
                        directories.observeDisplayName(area).first() shouldBe "/local/${area.name}"
                    }
                    directories.currentRootLocation() shouldBe StorageLocation("/local/ROOT")
                }
            }
        }

        test("removing an image or voice selection releases the direct path as well as a document tree") {
            runTest {
                withDataModules {
                    val settings = get<DirectorySettingsRepository>()
                    for (area in listOf(StorageArea.IMAGE, StorageArea.VOICE)) {
                        for (raw in listOf("content://provider/tree/media", "/local/media")) {
                            settings.applyLocation(StorageAreaUpdate(area, StorageLocation(raw)))
                            settings.applyLocation(StorageAreaUpdate(area, null))
                            settings.currentLocation(area) shouldBe null
                            settings.observeDisplayName(area).first() shouldBe null
                        }
                    }
                }
            }
        }
    }
}
