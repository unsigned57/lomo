package com.lomo.domain.usecase

import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.SyncReviewItem
import com.lomo.domain.model.SyncReviewSession
import com.lomo.domain.model.SyncReviewSessionKind
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.testing.DomainFunSpec
import com.lomo.domain.testing.fakes.FakeAppVersionRepository
import com.lomo.domain.testing.fakes.FakeMediaRepository
import com.lomo.domain.testing.fakes.FakeMemoMutationRepository
import com.lomo.domain.testing.fakes.FakePreferencesRepository
import com.lomo.domain.testing.fakes.FakeSyncInboxRepository
import com.lomo.domain.testing.fakes.FakeSyncPolicyRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest

class StartupMaintenanceUseCaseTest : DomainFunSpec() {
    private val media = FakeMediaRepository()
    private val inbox = FakeSyncInboxRepository()
    private val notes = FakeMemoMutationRepository()
    private val versions = FakeAppVersionRepository("1.0")

    init {
        test("an unchanged install sweeps orphan media and processes the inbox without rebuilding the library") {
            runTest {
                maintenance().runDeferredStartupTasks("/workspace", "1.0")
                inbox.syncRequests shouldBe listOf(UnifiedSyncOperation.PROCESS_PENDING_CHANGES)
                media.orphanSweepCallCount shouldBe 1
                media.refreshImageLocationsCallCount shouldBe 0
                notes.refreshMemosCallCount shouldBe 0
                versions.updatedVersions shouldBe emptyList()
            }
        }

        test("updating without a workspace records the new version without touching a memo projection") {
            runTest {
                maintenance().runDeferredStartupTasks(null, "1.1")
                notes.refreshMemosCallCount shouldBe 0
                versions.lastAppVersion shouldBe "1.1"
                inbox.syncRequests shouldBe listOf(UnifiedSyncOperation.PROCESS_PENDING_CHANGES)
                media.orphanSweepCallCount shouldBe 1
                media.refreshImageLocationsCallCount shouldBe 0
            }
        }

        test("inbox processing can finish while orphan sweep is blocked and its directories must be usable") {
            runTest {
                val waiting = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val images = object : MediaRepository by media {
                    override suspend fun runOrphanSweepAtOperationBoundary() {
                        waiting.complete(Unit)
                        release.await()
                    }
                }
                val incoming = object : SyncInboxRepository by inbox {
                    override suspend fun sync(operation: UnifiedSyncOperation): UnifiedSyncResult {
                        check(inbox.ensureDirectoryStructureCallCount > 0)
                        return inbox.sync(operation)
                    }
                }
                val startup = async { maintenance(images, incoming).runDeferredStartupTasks("/workspace", "1.0") }
                waiting.await()
                inbox.syncRequests shouldBe listOf(UnifiedSyncOperation.PROCESS_PENDING_CHANGES)
                release.complete(Unit)
                startup.await()
            }
        }

        test("a failed upgrade remains retryable until the required projection rebuild has succeeded") {
            runTest {
                val storage = WorkspaceStateResolver { error("store unavailable") }
                shouldThrow<IllegalStateException> {
                    maintenance(storage = storage).runDeferredStartupTasks("/workspace", "1.1")
                }
                versions.lastAppVersion shouldBe "1.0"
                versions.updatedVersions shouldBe emptyList()
                maintenance().runDeferredStartupTasks("/workspace", "1.1")
                versions.lastAppVersion shouldBe "1.1"
                notes.refreshMemosCallCount shouldBe 1
            }
        }

        test("an unavailable inbox does not block opening the current library") {
            runTest {
                val incoming = object : SyncInboxRepository by inbox {
                    override suspend fun sync(operation: UnifiedSyncOperation): UnifiedSyncResult = error("offline")
                }
                maintenance(incoming = incoming).runDeferredStartupTasks("/workspace", "1.0")
                media.orphanSweepCallCount shouldBe 1
                notes.refreshMemosCallCount shouldBe 0
            }
        }

        test("pending inbox review leaves the current library open without a conflict") {
            runTest {
                val review = SyncReviewSession(
                    source = SyncBackendType.INBOX,
                    items = listOf(SyncReviewItem("inbox/2026_04_13.md", "local", "incoming", false)),
                    timestamp = 123L,
                    kind = SyncReviewSessionKind.SYNC_INBOX_IMPORT_REVIEW,
                )
                inbox.nextSyncResult = UnifiedSyncResult.Review(SyncBackendType.INBOX, "Review required", review)
                maintenance().runDeferredStartupTasks("/workspace", "1.0")
                inbox.syncRequests shouldBe listOf(UnifiedSyncOperation.PROCESS_PENDING_CHANGES)
                inbox.resolveRequests shouldBe emptyList()
                versions.updatedVersions shouldBe emptyList()
            }
        }
    }

    private fun maintenance(
        images: MediaRepository = media,
        incoming: SyncInboxRepository = inbox,
        storage: WorkspaceStateResolver = notes,
    ): StartupMaintenanceUseCase {
        val providers = SyncProviderRegistry(setOf(InboxUnifiedSyncProvider(incoming, FakePreferencesRepository())))
        return StartupMaintenanceUseCase(
            mediaRepository = images,
            syncAndRebuildUseCase = SyncAndRebuildUseCase(storage, providers, FakeSyncPolicyRepository()),
            syncProviderRegistry = providers,
            appVersionRepository = versions,
            syncInboxRepository = incoming,
        )
    }
}
