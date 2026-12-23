package com.lomo.app.feature.main

import androidx.paging.PagingSource
import androidx.paging.PagingState
import app.cash.turbine.test
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.MemoCollectionFixture
import com.lomo.app.testing.collectWhileSubscribed
import com.lomo.app.testing.homeScreen
import com.lomo.app.testing.present
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoSortOption
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.usecase.SwitchRootStorageUseCase
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.koin.core.Koin
import java.time.LocalDate
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest : AppFunSpec() {
    private val testDispatcher = StandardTestDispatcher()

    private val fixture = MemoCollectionFixture()
    private val repository = fixture.store
    private val appConfigRepository = fixture.settings
    private val mediaRepository = fixture.media
    private val engineReadinessRepository = fixture.engine

    init {
        extension(MainDispatcherExtension(testDispatcher))

        test(
            "given a memo outside gallery paging when its task commits then the viewer snapshot follows the updated body",
        ) {
            runTest(testDispatcher) {
                val original = memo(id = "viewer-task", date = LocalDate.of(2026, 10, 27), hour = 10)
                    .copy(content = "- [ ] viewer task", rawContent = "- [ ] viewer task")
                repository.setActiveMemos(listOf(original))
                val viewModel = createViewModel()
                advanceUntilIdle()
                viewModel.observeMemoUiModel(original.id)
                    .filterNotNull()
                    .distinctUntilChangedBy { it.memo.content }
                    .test {
                        awaitItem().memo.content shouldBe "- [ ] viewer task"
                        repository.replaceMemoContent(original, "- [x] viewer task")
                        awaitItem().memo.content shouldBe "- [x] viewer task"
                        cancelAndIgnoreRemainingEvents()
                    }
            }
        }

        test("the home search field opens empty and shows the entered query") {
            runTest(testDispatcher) {
                val home = createViewModel()
                home.searchQuery.value shouldBe ""
                home.onSearch("test query")
                advanceUntilIdle()
                home.searchQuery.value shouldBe "test query"
            }
        }

        test("changing the date range replaces the displayed rows and clearing it restores the list") {
            runTest(testDispatcher) {
                val start = LocalDate.of(2026, 3, 1)
                val end = start.plusDays(1)
                val before = memo("before", start.minusDays(1), 9)
                val first = memo("first", start, 9)
                val last = memo("last", end, 9)
                val after = memo("after", end.plusDays(1), 9)
                val all = listOf(after, last, first, before)
                repository.mainPages[MemoListFilter()] = all
                repository.mainPages[MemoListFilter(startDate = start)] = listOf(after, last, first)
                repository.mainPages[MemoListFilter(startDate = start, endDate = end)] = listOf(last, first)
                repository.mainPages[MemoListFilter(endDate = end)] = listOf(last, first, before)
                repository.mainPages[MemoListFilter(startDate = start, endDate = start)] = listOf(first)

                val model = createViewModel()
                val list = present(model.pagedUiMemos, testDispatcher)
                fun rows(): List<String> {
                    advanceUntilIdle()
                    runCurrent()
                    return list.snapshot().items.map { it.memo.id }
                }
                rows() shouldBe all.map { it.id }
                model.memoListFilterController.onStartDateSelected(start)
                rows() shouldBe listOf("after", "last", "first")
                model.memoListFilterController.onEndDateSelected(end)
                rows() shouldBe listOf("last", "first")
                model.memoListFilterController.onStartDateSelected(null)
                rows() shouldBe listOf("last", "first", "before")
                model.memoListFilterController.filterByDate(start)
                rows() shouldBe listOf("first")
                model.memoListFilterController.clearFilter()
                rows() shouldBe all.map { it.id }
            }
        }

        test("the deleted row stays available for its exit animation until it settles") {
            runTest(testDispatcher) {
                val memo = memo("visible", LocalDate.of(2026, 3, 8), 10)
                repository.setActiveMemos(listOf(memo))
                val home = createViewModel()

                home.deleteMemo(memo, null)
                advanceUntilIdle()
                repository.currentActiveMemos() shouldBe emptyList()
                repository.currentDeletedMemos().map { it.id } shouldBe listOf(memo.id)
                home.deletingMemoIds.value shouldBe setOf(memo.id)

                home.onPagedDeleteAnimationSettled(memo.id)
                runCurrent()
                home.deletingMemoIds.value shouldBe emptySet()
            }
        }

        test("a rejected pin leaves the note unpinned and its message can be dismissed") {
            runTest(testDispatcher) {
                val memo = memo("memo-pin-main-owned", LocalDate.of(2026, 3, 9), 8)
                repository.setActiveMemos(listOf(memo))
                repository.setMemoPinnedFailure = IllegalStateException("pin failed")
                val viewModel = createViewModel()

                viewModel.setMemoPinned(memo, true)
                advanceUntilIdle()

                repository.currentActiveMemos().single() shouldBe memo
                viewModel.errorMessage.value shouldBe "Failed to update pin status: pin failed"

                viewModel.clearError()
                runCurrent()

                viewModel.errorMessage.value shouldBe null
            }
        }

        test("resolveMemoById falls back to repository single lookup without full refresh") {
            runTest(testDispatcher) {
                val memoId = "memo-single"
                val memo =
                    Memo(
                        id = memoId,
                        timestamp = 321L,
                        content = "memo-content",
                        rawContent = "- 10:00 memo-content",
                        dateKey = "2026_03_08",
                    )
                repository.setActiveMemos(listOf(memo))

                val viewModel = createViewModel()
                val resolved = viewModel.resolveMemoById(memoId)

                resolved shouldBe memo
                repository.workspaceRefreshes shouldBe 0
            }
        }

        test("app lock stays unknown until preferences arrive, then follows changes") {
            runTest(testDispatcher) {
                appConfigRepository.setAppLockEnabledNow(true)
                val lock = createViewModel().appLockEnabled
                lock.value shouldBe null
                collectWhileSubscribed(lock)
                runCurrent()
                lock.value shouldBe true

                appConfigRepository.setAppLockEnabledNow(false)
                runCurrent()
                lock.value shouldBe false
            }
        }

        test("moving the start after the end clears the old upper bound") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()

                viewModel.memoListFilterController.onEndDateSelected(LocalDate.of(2026, 3, 1))
                viewModel.memoListFilterController.onStartDateSelected(LocalDate.of(2026, 3, 5))
                advanceUntilIdle()

                viewModel.memoListFilter.value.startDate shouldBe LocalDate.of(2026, 3, 5)
                viewModel.memoListFilter.value.endDate shouldBe null
            }
        }

        test("sort option is a required single choice and direction is a separate axis") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()

                viewModel.memoListFilterController.onSortOptionSelected(MemoSortOption.UPDATED_TIME)
                viewModel.memoListFilter.value.sortOption shouldBe MemoSortOption.UPDATED_TIME
                viewModel.memoListFilter.value.sortAscending shouldBe false

                // Re-selecting the active option is a no-op; it must not toggle direction.
                viewModel.memoListFilterController.onSortOptionSelected(MemoSortOption.UPDATED_TIME)
                viewModel.memoListFilter.value.sortOption shouldBe MemoSortOption.UPDATED_TIME
                viewModel.memoListFilter.value.sortAscending shouldBe false

                viewModel.memoListFilterController.onSortDirectionSelected(true)
                viewModel.memoListFilter.value.sortAscending shouldBe true

                // Switching options preserves the independently owned direction.
                viewModel.memoListFilterController.onSortOptionSelected(MemoSortOption.CREATED_TIME)
                viewModel.memoListFilter.value.sortOption shouldBe MemoSortOption.CREATED_TIME
                viewModel.memoListFilter.value.sortAscending shouldBe true

                viewModel.memoListFilterController.onSortDirectionSelected(false)
                viewModel.memoListFilter.value.sortAscending shouldBe false
            }
        }

        test("clearAll resets sort and date range") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()

                viewModel.memoListFilterController.onSortOptionSelected(MemoSortOption.UPDATED_TIME)
                viewModel.memoListFilterController.onSortOptionSelected(MemoSortOption.UPDATED_TIME)
                viewModel.memoListFilterController.onStartDateSelected(LocalDate.of(2026, 3, 1))
                viewModel.memoListFilterController.onEndDateSelected(LocalDate.of(2026, 3, 10))
                viewModel.memoListFilterController.clear()
                advanceUntilIdle()

                viewModel.memoListFilter.value.sortOption shouldBe MemoSortOption.CREATED_TIME
                viewModel.memoListFilter.value.sortAscending shouldBe false
                viewModel.memoListFilter.value.startDate shouldBe null
                viewModel.memoListFilter.value.endDate shouldBe null
            }
        }

        test("handleSharedText enqueues text event and consume removes it") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()

                viewModel.handleSharedText("shared text")
                val queued = viewModel.sharedContentEvents.value
                queued.size shouldBe 1
                (queued.first().payload as MainViewModel.SharedContent.Text).content shouldBe "shared text"

                viewModel.consumeSharedContentEvent(queued.first().id)
                viewModel.sharedContentEvents.value.isEmpty() shouldBe true
            }
        }

        test("handleSharedImage keeps pending queue until explicitly consumed") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()
                val firstUri = mockk<android.net.Uri>(relaxed = true)
                val secondUri = mockk<android.net.Uri>(relaxed = true)

                viewModel.handleSharedImage(firstUri)
                viewModel.handleSharedImage(secondUri)

                val pending = viewModel.pendingSharedImageEvents.value
                pending.size shouldBe 2
                pending[0].payload shouldBe firstUri
                pending[1].payload shouldBe secondUri

                viewModel.consumePendingSharedImageEvent(pending[0].id)

                val remaining = viewModel.pendingSharedImageEvents.value
                remaining.size shouldBe 1
                remaining.single().payload shouldBe secondUri
            }
        }

        test("uiState is no-directory when root is missing") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()
                advanceUntilIdle()

                viewModel.uiState.value shouldBe MainViewModel.MainScreenState.NoDirectory
            }
        }

        test("opening the first workspace keeps the import visible before the selection is committed") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()
                advanceUntilIdle()
                engineReadinessRepository.publish(EngineReadiness.Opening)
                advanceUntilIdle()
                viewModel.uiState.value shouldBe MainViewModel.MainScreenState.OpeningEngine
            }
        }

        test("uiState is ready when root exists") {
            runTest(testDispatcher) {
                appConfigRepository.setLocation(StorageArea.ROOT, StorageLocation("/tmp/root"))
                engineReadinessRepository.activateWorkspace(StorageLocation("/tmp/root"), mediaChange = null)
                val viewModel = createViewModel()
                testDispatcher.scheduler.runCurrent()

                viewModel.uiState.value shouldBe MainViewModel.MainScreenState.Ready
            }
        }

        test("uiState stays opening when readiness has no committed workspace authority") {
            runTest(testDispatcher) {
                engineReadinessRepository.activateWorkspace(StorageLocation("/tmp/root"), mediaChange = null)
                engineReadinessRepository.clearAuthority()
                val viewModel = createViewModel()
                advanceUntilIdle()

                viewModel.uiState.value shouldBe MainViewModel.MainScreenState.OpeningEngine

                engineReadinessRepository.activateWorkspace(StorageLocation("/tmp/root"), mediaChange = null)
                advanceUntilIdle()

                viewModel.uiState.value shouldBe MainViewModel.MainScreenState.Ready
            }
        }

        test("an empty id cannot open or focus a note") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()

                viewModel.requestOpenMemo(" ")
                viewModel.requestFocusMemoInDefaultMainList("")

                viewModel.appActionEvents.value.isEmpty() shouldBe true
            }
        }

        test("opening a note and revealing another preserves the order of both requests") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()

                viewModel.requestOpenMemo("memo-open")
                viewModel.requestFocusMemoInDefaultMainList("memo-focus")

                val events = viewModel.appActionEvents.value
                events.size shouldBe 2
                events[0].payload shouldBe MainViewModel.AppAction.OpenMemo("memo-open")
                events[1].payload shouldBe MainViewModel.AppAction.FocusMemo("memo-focus")
            }
        }

        test("requestFocusMemoInDefaultMainList clears main filters before enqueueing focus") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()
                val date = LocalDate.of(2026, 3, 9)

                viewModel.onSearch("query")
                viewModel.memoListFilterController.filterByDate(date)
                viewModel.requestFocusMemoInDefaultMainList("memo-focus")

                viewModel.searchQuery.value shouldBe ""
                viewModel.memoListFilter.value shouldBe MemoListFilter()
                viewModel.appActionEvents.value.single().payload shouldBe MainViewModel.AppAction.FocusMemo(
                    "memo-focus",
                )
            }
        }

        test("refresh keeps generic error clear when refresh reports sync conflict") {
            runTest(testDispatcher) {
                val conflict =
                    com.lomo.domain.model.SyncConflictSet(
                        source = SyncBackendType.GIT,
                        files =
                        listOf(
                            com.lomo.domain.model.SyncConflictFile(
                                relativePath = "2026_03_26.md",
                                localContent = "local",
                                remoteContent = "remote",
                                isBinary = false,
                            ),
                        ),
                        timestamp = 123L,
                    )
                repository.refreshMemosFailure = com.lomo.domain.usecase.SyncConflictException(conflict)
                val viewModel = createViewModel()

                viewModel.refresh()
                advanceUntilIdle()

                viewModel.errorMessage.value shouldBe null
            }
        }

        test("refresh exposes generic error when refresh fails") {
            runTest(testDispatcher) {
                repository.refreshMemosFailure = IllegalStateException("refresh failed")
                val viewModel = createViewModel()

                viewModel.refresh()
                advanceUntilIdle()

                viewModel.errorMessage.value shouldBe "Failed to refresh memos: refresh failed"
            }
        }

        test("given background sync when no refresh was requested then the pull indicator stays idle") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()
                runCurrent()

                repository.setSyncing(true)
                runCurrent()

                viewModel.isSyncing.value shouldBe true
                viewModel.isRefreshing.value shouldBe false

                repository.setSyncing(false)
                runCurrent()
                viewModel.isRefreshing.value shouldBe false
            }
        }

        test("manual refresh is single flight and owns its terminal UI state") {
            runTest(testDispatcher) {
                val refreshGate = CompletableDeferred<Unit>()
                repository.refreshMemosGate = refreshGate
                val viewModel = createViewModel()
                runCurrent()

                val firstRefresh = async { viewModel.refresh() }
                runCurrent()

                viewModel.isRefreshing.value shouldBe true
                repository.workspaceRefreshes shouldBe 1

                val duplicateRefresh = async { viewModel.refresh() }
                runCurrent()
                repository.workspaceRefreshes shouldBe 1

                refreshGate.complete(Unit)
                firstRefresh.await()
                duplicateRefresh.await()
                runCurrent()

                viewModel.isRefreshing.value shouldBe false
            }
        }

        test("given manual refresh during background sync when it finishes then the pull indicator stops") {
            runTest(testDispatcher) {
                val refreshGate = CompletableDeferred<Unit>()
                repository.refreshMemosGate = refreshGate
                repository.setSyncing(true)
                val viewModel = createViewModel()
                runCurrent()

                val refresh = async { viewModel.refresh() }
                runCurrent()
                viewModel.isRefreshing.value shouldBe true

                refreshGate.complete(Unit)
                refresh.await()
                runCurrent()
                viewModel.isRefreshing.value shouldBe false
            }
        }

        test("given manual refresh when cancelled then the pull indicator returns to idle") {
            runTest(testDispatcher) {
                repository.refreshMemosGate = CompletableDeferred()
                val viewModel = createViewModel()
                runCurrent()

                val refresh = async { viewModel.refresh() }
                runCurrent()
                viewModel.isRefreshing.value shouldBe true
                refresh.cancel()
                refresh.join()
                runCurrent()
                viewModel.isRefreshing.value shouldBe false
                viewModel.errorMessage.value shouldBe null
            }
        }

        test("storage preference changes do not trigger a second image inventory") {
            runTest(testDispatcher) {
                createViewModel()
                advanceUntilIdle()
                val scansBefore = mediaRepository.inventoryScans

                appConfigRepository.setLocation(StorageArea.IMAGE, StorageLocation("/images/new"))
                advanceUntilIdle()

                mediaRepository.inventoryScans shouldBe scansBefore
            }
        }

        test("observed root change does not rebuild while engine identity does not match selection") {
            runTest(testDispatcher) {
                appConfigRepository.setLocation(StorageArea.ROOT, StorageLocation("/root/one"))

                val viewModel = createViewModel()
                advanceUntilIdle()
                val scansBefore = mediaRepository.inventoryScans

                // DataStore-only change without SwitchRoot activate leaves engine identity unmatched.
                appConfigRepository.setLocation(StorageArea.ROOT, StorageLocation("/root/two"))
                advanceUntilIdle()

                repository.workspaceRefreshes shouldBe 0
                mediaRepository.inventoryScans shouldBe scansBefore
                viewModel.errorMessage.value shouldBe null
            }
        }

        test("observed root echo never duplicates the session-owned projection rebuild") {
            runTest(testDispatcher) {
                appConfigRepository.setLocation(StorageArea.ROOT, StorageLocation("/root/one"))
                engineReadinessRepository.activateWorkspace(StorageLocation("/root/one"), mediaChange = null)

                val viewModel = createViewModel()
                advanceUntilIdle()
                val scansBefore = mediaRepository.inventoryScans

                engineReadinessRepository.activateWorkspace(StorageLocation("/root/two"), mediaChange = null)
                appConfigRepository.setLocation(StorageArea.ROOT, StorageLocation("/root/two"))
                advanceUntilIdle()

                repository.workspaceRefreshes shouldBe 0
                mediaRepository.inventoryScans shouldBe scansBefore
                viewModel.errorMessage.value shouldBe null
            }
        }

        test("a verified restored workspace opens directly to the feed") {
            runTest(testDispatcher) {
                appConfigRepository.setLocation(StorageArea.ROOT, StorageLocation("/root/current"))
                engineReadinessRepository.activateWorkspace(StorageLocation("/root/current"), mediaChange = null)

                val viewModel = createViewModel()
                advanceUntilIdle()

                viewModel.uiState.value shouldBe MainViewModel.MainScreenState.Ready
            }
        }

        test("cold start stays loading until the session leaves Opening") {
            runTest(testDispatcher) {
                engineReadinessRepository.publish(EngineReadiness.Opening)
                engineReadinessRepository.clearAuthority()
                val viewModel = createViewModel()
                runCurrent()

                viewModel.uiState.value shouldBe MainViewModel.MainScreenState.Loading

                engineReadinessRepository.activateWorkspace(StorageLocation("/root/current"), mediaChange = null)
                advanceUntilIdle()

                viewModel.uiState.value shouldBe MainViewModel.MainScreenState.Ready
            }
        }

        test("failed cold mount can retry the committed folder without an active workspace") {
            runTest {
                engineReadinessRepository.clearWorkspace()
                val root = StorageLocation("/tmp/large-root")
                appConfigRepository.setLocation(StorageArea.ROOT, root)
                engineReadinessRepository.publish(
                    EngineReadiness.ReadOnlyRecovery(
                        category = EngineFailureCategory.STORAGE,
                        code = "projection_refresh_failed",
                        retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                        diagnostic = "Workspace projection build failed",
                        retryLocation = root,
                    ),
                )

                val viewModel = createViewModel()
                advanceUntilIdle()
                viewModel.uiState.value shouldBe
                    MainViewModel.MainScreenState.ReadOnlyRecovery(
                        code = "projection_refresh_failed",
                        canRebuildDerivedIndex = false,
                        hasRecoveryTarget = true,
                    )

                viewModel.retryEngineOpen()
                advanceUntilIdle()

                viewModel.uiState.value shouldBe MainViewModel.MainScreenState.Ready
            }
        }

        test("late persisted root echo cannot leave a completed switch permanently importing") {
            runTest {
                val oldRoot = StorageLocation("/tmp/old-root")
                val newRoot = StorageLocation("/tmp/new-root")
                appConfigRepository.setLocation(StorageArea.ROOT, oldRoot)
                engineReadinessRepository.activateWorkspace(oldRoot, mediaChange = null)
                val releaseCommit = CompletableDeferred<Unit>()
                val delayed = object : DirectorySettingsRepository by appConfigRepository {
                    override suspend fun commitRootTransition(transitionId: String) {
                        engineReadinessRepository.publishProjectionFreshness(ProjectionFreshness.Unavailable)
                        releaseCommit.await()
                        appConfigRepository.commitRootTransition(transitionId)
                    }
                }
                val graph = application(delayed)
                val viewModel = createViewModel(graph)
                advanceUntilIdle()
                launch { graph.get<SwitchRootStorageUseCase>().updateRootLocation(newRoot) }
                advanceUntilIdle()

                appConfigRepository.currentRootLocation() shouldBe oldRoot
                releaseCommit.complete(Unit)
                advanceUntilIdle()
                appConfigRepository.currentRootLocation() shouldBe newRoot
                viewModel.rootDirectory.first { directory -> directory == newRoot.raw }
                val revision = checkNotNull(engineReadinessRepository.workspaceAuthority.value).projectionRevision
                engineReadinessRepository.publishProjectionFreshness(
                    ProjectionFreshness.Verified(revision),
                )
                runCurrent()

                viewModel.uiState.value shouldBe MainViewModel.MainScreenState.Ready
            }
        }

        test("the feed stays empty and does no reads until the current revision is verified") {
            runTest(testDispatcher) {
                val root = StorageLocation("/root/current")
                appConfigRepository.setLocation(StorageArea.ROOT, root)
                engineReadinessRepository.activateWorkspace(root, null)
                val revision = checkNotNull(engineReadinessRepository.workspaceAuthority.value).projectionRevision
                engineReadinessRepository.publishProjectionFreshness(ProjectionFreshness.Unavailable)
                repository.setActiveMemos(listOf(memo("visible", LocalDate.of(2026, 3, 1), 10)))
                val model = createViewModel()
                val list = present(model.pagedUiMemos, testDispatcher)
                advanceUntilIdle()
                list.size shouldBe 0
                repository.mainListPageLoads shouldBe emptyList()

                engineReadinessRepository.publishProjectionFreshness(ProjectionFreshness.Verified(revision))
                advanceUntilIdle()
                runCurrent()
                list.snapshot().items.map { it.memo.id } shouldBe listOf("visible")
                engineReadinessRepository.publishProjectionFreshness(ProjectionFreshness.Unavailable)
                runCurrent()
                list.size shouldBe 0
            }
        }

        test("completing one reminder selects the right memo and reminder") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()
                viewModel.markReminderDone("memo-id-1", "@2026-05-22-17:51x5")
                advanceUntilIdle()

                fixture.reminders.completed shouldBe setOf("memo-id-1" to "@2026-05-22-17:51x5")
            }
        }

        test(
            "given SQLite recovery when export and rebuild are requested then report emits and readiness returns Ready",
        ) {
            runTest(testDispatcher) {
                val recovery =
                    EngineReadiness.ReadOnlyRecovery(
                        category = EngineFailureCategory.CORRUPTION,
                        code = "sqlite_integrity_failed",
                        retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                        diagnostic = "secret=do-not-export",
                    )
                engineReadinessRepository.publish(recovery)
                val viewModel = createViewModel()
                viewModel.exportRecoveryDiagnostics()
                advanceUntilIdle()
                val report = viewModel.diagnosticExports.value.single().payload

                report.content.contains("do-not-export") shouldBe false
                engineReadinessRepository.diagnosticExportCount shouldBe 1
                viewModel.rebuildDerivedIndex()
                advanceUntilIdle()
                engineReadinessRepository.derivedIndexRebuildCount shouldBe 1
                engineReadinessRepository.readiness.value shouldBe
                    EngineReadiness.Ready
            }
        }

        test("given a reminder update failure when user marks reminder done then the failure is presented") {
            runTest(testDispatcher) {
                fixture.reminders.markDoneFailure = IllegalStateException("alarm store offline")
                val viewModel = createViewModel()

                viewModel.markReminderDone("memo-id-1", "@2026-05-22-17:51x5")
                advanceUntilIdle()

                (viewModel.errorMessage.value) shouldBe
                    "Failed to mark reminder done: alarm store offline"
            }
        }

        test(
            "given a recovery mount without a workspace location when retry is requested then an observable reason is presented",
        ) {
            runTest(testDispatcher) {
                engineReadinessRepository.publish(
                    EngineReadiness.ReadOnlyRecovery(
                        category = EngineFailureCategory.CORRUPTION,
                        code = "sqlite_integrity_failed",
                        retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                        diagnostic = "integrity failed",
                    ),
                )
                val viewModel = createViewModel()
                advanceUntilIdle()

                viewModel.retryEngineOpen()
                advanceUntilIdle()

                viewModel.errorMessage.value shouldBe
                    "No workspace location is available to retry opening the engine"
                engineReadinessRepository.activateCount shouldBe 0
            }
        }

        test(
            "given a recovery mount with a workspace location when retry is requested then the engine reopens at the mount location",
        ) {
            runTest(testDispatcher) {
                appConfigRepository.setLocation(
                    com.lomo.domain.model.StorageArea.ROOT,
                    StorageLocation("/workspace-a"),
                )
                engineReadinessRepository.activateWorkspace(StorageLocation("/workspace-a"), mediaChange = null)
                engineReadinessRepository.publish(
                    EngineReadiness.ReadOnlyRecovery(
                        category = EngineFailureCategory.CORRUPTION,
                        code = "sqlite_integrity_failed",
                        retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                        diagnostic = "integrity failed",
                    ),
                )
                val viewModel = createViewModel()
                advanceUntilIdle()

                viewModel.retryEngineOpen()
                advanceUntilIdle()

                engineReadinessRepository.lastActivated shouldBe StorageLocation("/workspace-a")
            }
        }

        test("read-only recovery state exposes whether the mount still has a recovery target") {
            runTest(testDispatcher) {
                engineReadinessRepository.publish(
                    EngineReadiness.ReadOnlyRecovery(
                        category = EngineFailureCategory.CORRUPTION,
                        code = "sqlite_integrity_failed",
                        retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                        diagnostic = "integrity failed",
                    ),
                )
                val viewModel = createViewModel()
                advanceUntilIdle()

                val recoveryWithoutTarget =
                    viewModel.uiState.value as MainViewModel.MainScreenState.ReadOnlyRecovery
                recoveryWithoutTarget.hasRecoveryTarget shouldBe false
            }
        }

        test("restoring a saved session publishes query and filter through the session owner") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()

                viewModel.restoreMainListSession(
                    query = "design",
                    filter = MemoListFilter(hasTodo = true),
                )
                advanceUntilIdle()

                viewModel.searchQuery.value shouldBe "design"
                viewModel.memoListFilter.value.hasTodo shouldBe true
            }
        }
    }

    private fun TestScope.application(directories: DirectorySettingsRepository = appConfigRepository): Koin =
        fixture.startHome(this, testDispatcher) { single<DirectorySettingsRepository> { directories } }

    private fun TestScope.createViewModel(graph: Koin = application()): MainViewModel = homeScreen(graph)

    private fun memo(id: String, date: LocalDate, hour: Int): Memo = Memo(
        id = id,
        timestamp =
        date
            .atTime(hour, 0)
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli(),
        content = id,
        rawContent = id,
        dateKey = date.toString().replace("-", "_"),
        localDate = date,
    )

    private fun fixedPagingSource(memos: List<Memo>): PagingSource<String, Memo> =
        object : PagingSource<String, Memo>() {
            override val jumpingSupported: Boolean = true

            override suspend fun load(params: LoadParams<String>): LoadResult<String, Memo> = LoadResult.Page(
                data = memos,
                prevKey = null,
                nextKey = null,
                itemsBefore = 0,
                itemsAfter = 0,
            )

            override fun getRefreshKey(state: PagingState<String, Memo>): String? = null
        }
}
