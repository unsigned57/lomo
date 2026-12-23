package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.fakes.FakeSyncInboxRepository
import com.lomo.app.testing.fakes.FakeWorkspaceMutationLease
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.model.WorkspaceFailureStage
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.repository.WorkspaceCandidateValidator
import com.lomo.domain.usecase.SwitchRootStorageUseCase
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsDirectoryTest : AppFunSpec() {
    private val settings = FakeAppConfigRepository()
    private val engine = FakeEngineReadinessRepository()
    private val failures = mutableListOf<Throwable>()
    private val preparedInboxes = mutableListOf<StorageLocation?>()

    init {
        for (area in listOf(StorageArea.ROOT, StorageArea.IMAGE, StorageArea.VOICE)) {
            test("closing settings during validation still commits the selected $area directory") {
                runTest {
                    val release = CompletableDeferred<Unit>()
                    val selected = StorageLocation("content://provider/tree/$area")
                    val screen = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
                    val model = storage(scope = screen) { release.await() }
                    model.updateDirectory(StorageAreaUpdate(area, selected))
                    screen.cancel()
                    release.complete(Unit)
                    runCurrent()

                    settings.currentLocation(area) shouldBe selected
                    settings.pendingRootTransition() shouldBe null
                    failures shouldBe emptyList()
                }
            }
        }

        test("pending indicators follow each selected area until the last choice for it is saved") {
            runTest {
                val root = StorageLocation("/notes")
                val first = StorageLocation("/pictures")
                val second = StorageLocation("content://provider/tree/photos")
                val audio = StorageLocation("/audio")
                val gates = listOf(root, first, second, audio).associateWith { CompletableDeferred<Unit>() }
                val model = storage { gates.getValue(it).await() }
                backgroundScope.launch { model.pendingMediaAreas.collect {} }
                model.updateDirectory(StorageAreaUpdate(StorageArea.ROOT, root))
                model.updateDirectory(StorageAreaUpdate(StorageArea.IMAGE, first))
                model.updateDirectory(StorageAreaUpdate(StorageArea.IMAGE, second))
                model.updateDirectory(StorageAreaUpdate(StorageArea.VOICE, audio))
                runCurrent()
                model.pendingMediaAreas.value shouldBe setOf(StorageArea.IMAGE, StorageArea.VOICE)

                gates.getValue(root).complete(Unit)
                gates.getValue(first).complete(Unit)
                runCurrent()
                model.pendingMediaAreas.value shouldBe setOf(StorageArea.IMAGE, StorageArea.VOICE)
                settings.currentLocation(StorageArea.IMAGE) shouldBe first

                gates.getValue(second).complete(Unit)
                runCurrent()
                model.pendingMediaAreas.value shouldBe setOf(StorageArea.VOICE)
                gates.getValue(audio).complete(Unit)
                runCurrent()

                model.pendingMediaAreas.value shouldBe emptySet()
                settings.currentRootLocation() shouldBe root
                settings.currentLocation(StorageArea.IMAGE) shouldBe second
                settings.currentLocation(StorageArea.VOICE) shouldBe audio
                model.updateDirectory(StorageAreaUpdate(StorageArea.IMAGE, null))
                runCurrent()
                settings.currentLocation(StorageArea.IMAGE) shouldBe null
                settings.currentLocation(StorageArea.VOICE) shouldBe audio
                failures shouldBe emptyList()
            }
        }

        test("a refused directory leaves the previous workspace active and surfaces the error") {
            runTest {
                val previous = StorageLocation("/previous")
                settings.setLocation(StorageArea.ROOT, previous)
                engine.activateWorkspace(previous, mediaChange = null)
                val failure = IllegalStateException("workspace lock unavailable")
                val model = storage { throw failure }
                model.updateDirectory(StorageAreaUpdate(StorageArea.ROOT, StorageLocation("/denied")))
                runCurrent()
                settings.currentRootLocation() shouldBe previous
                engine.activeWorkspaceLocation.value shouldBe previous
                failures shouldBe listOf(failure)
            }
        }

        test("the inbox is prepared under the newly saved location without switching the workspace") {
            runTest {
                val model = storage()
                val path = StorageLocation("/inbox")
                val uri = StorageLocation("content://provider/tree/inbox")
                for (location in listOf(path, uri)) {
                    model.updateDirectory(StorageAreaUpdate(StorageArea.SYNC_INBOX, location))
                    runCurrent()
                    settings.currentLocation(StorageArea.SYNC_INBOX) shouldBe location
                }
                preparedInboxes shouldBe listOf(path, uri)
                settings.currentRootLocation() shouldBe null
            }
        }

        test("storage feature derives indexing and failure from managed mount state") {
            runTest {
                val mount = MutableStateFlow(verifiedStorageMount())
                val viewModel = storage(mount = mount)
                backgroundScope.launch { viewModel.rootOperationState.collect {} }
                runCurrent()

                mount.value = WorkspaceMount.Opening
                runCurrent()
                viewModel.rootOperationState.value shouldBe WorkspaceRootOperationState.Indexing

                mount.value =
                    verifiedStorageMount(freshness = ProjectionFreshness.Revalidating(1uL))
                runCurrent()
                viewModel.rootOperationState.value shouldBe WorkspaceRootOperationState.Indexing

                mount.value =
                    WorkspaceMount(
                        readiness =
                        EngineReadiness.ReadOnlyRecovery(
                            category = EngineFailureCategory.STORAGE,
                            code = "projection_scan_deadline_exceeded",
                            retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                            diagnostic = "scan deadline exceeded",
                            workspaceStage = WorkspaceFailureStage.INDEX,
                        ),
                        location = StorageLocation("/vault"),
                        authority = null,
                        freshness = ProjectionFreshness.Unavailable,
                    )
                runCurrent()
                viewModel.rootOperationState.value shouldBe
                    WorkspaceRootOperationState.Failed(
                        "projection_scan_deadline_exceeded",
                        WorkspaceFailureStage.INDEX,
                        StorageLocation("/vault"),
                    )
            }
        }
    }

    private fun TestScope.storage(
        scope: CoroutineScope = backgroundScope,
        mount: StateFlow<WorkspaceMount> = engine.mount,
        validate: WorkspaceCandidateValidator = WorkspaceCandidateValidator { require(it.raw.isNotBlank()) },
    ): SettingsStorageActions {
        val inbox = object : SyncInboxRepository by FakeSyncInboxRepository() {
            override suspend fun ensureDirectoryStructure() {
                preparedInboxes += settings.currentLocation(StorageArea.SYNC_INBOX)
            }
        }
        return SettingsStorageActions(
            scope,
            settings,
            SwitchRootStorageUseCase(settings, FakeWorkspaceMutationLease(engine), engine, validate),
            inbox,
            mount,
            failures::add,
        )
    }
}

private fun verifiedStorageMount(freshness: ProjectionFreshness = ProjectionFreshness.Verified(1uL)): WorkspaceMount =
    WorkspaceMount(
        readiness = EngineReadiness.Ready,
        location = StorageLocation("/vault"),
        authority = WorkspaceAuthority(workspaceId = "ws", generation = 1, projectionRevision = 1uL),
        freshness = freshness,
    )
