package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.fakes.FakeWorkspaceMutationLease
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceLayoutHealth
import com.lomo.domain.model.WorkspaceLayoutMigrationPhase
import com.lomo.domain.model.WorkspaceLayoutMigrationProgress
import com.lomo.domain.repository.WorkspaceLayoutRepository
import com.lomo.domain.usecase.ObserveWorkspaceSessionUseCase
import com.lomo.domain.usecase.WorkspaceLayoutUseCase
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

class SettingsWorkspaceLayoutViewModelTest : AppFunSpec() {
    init {
        val dispatcher = StandardTestDispatcher()
        extension(MainDispatcherExtension(dispatcher))
        test("opening settings reads the mounted mode without scanning until the picker opens") {
            runTest(dispatcher) {
                val engine = FakeEngineReadinessRepository()
                val repository = LayoutChoices()
                val viewModel = SettingsWorkspaceLayoutViewModel(
                    WorkspaceLayoutUseCase(repository, FakeWorkspaceMutationLease(engine)),
                    ObserveWorkspaceSessionUseCase(engine),
                )
                testScheduler.runCurrent()
                viewModel.state.value.showsManualFolders() shouldBe true
                repository.inspections shouldBe 0
                viewModel.inspect()
                testScheduler.runCurrent()
                repository.inspections shouldBe 1
            }
        }

        test("a second tap during slow storage access commits the latest choice without racing the first") {
            runTest(dispatcher) {
                val engine = FakeEngineReadinessRepository()
                val repository = LayoutChoices()
                val viewModel = SettingsWorkspaceLayoutViewModel(
                    WorkspaceLayoutUseCase(repository, FakeWorkspaceMutationLease(engine)),
                    ObserveWorkspaceSessionUseCase(engine),
                )
                testScheduler.runCurrent()
                viewModel.inspect()
                testScheduler.runCurrent()
                viewModel.choose(true)
                testScheduler.runCurrent()
                viewModel.choose(false)
                viewModel.state.value.showsManualFolders() shouldBe true
                repository.writes shouldBe listOf(true)
                repository.unblock.complete(Unit)
                testScheduler.runCurrent()
                repository.writes shouldBe listOf(true, false)
                viewModel.state.value shouldBe WorkspaceLayoutUiState.Ready(repository.health, 0)
                repository.health.sharded shouldBe false
            }
        }

        test("a rejected choice restores the actual mounted folders and can be inspected again") {
            runTest(dispatcher) {
                val engine = FakeEngineReadinessRepository()
                val repository = LayoutChoices()
                val viewModel = SettingsWorkspaceLayoutViewModel(
                    WorkspaceLayoutUseCase(repository, FakeWorkspaceMutationLease(engine)),
                    ObserveWorkspaceSessionUseCase(engine),
                )
                testScheduler.runCurrent()
                viewModel.inspect()
                testScheduler.runCurrent()
                viewModel.choose(true)
                repository.unblock.completeExceptionally(IllegalStateException("External journal appeared"))
                testScheduler.runCurrent()
                viewModel.state.value shouldBe WorkspaceLayoutUiState.Failed(false, 0)
                repository.health = repository.health.copy(canChoose = false, rootJournals = 1)
                viewModel.inspect()
                testScheduler.runCurrent()
                viewModel.state.value shouldBe WorkspaceLayoutUiState.Ready(repository.health, 0)
            }
        }

        test("empty workspace toggles freely and migration stays bound to its workspace generation") {
            runTest(dispatcher) {
                val engine = FakeEngineReadinessRepository()
                engine.publishProjectionFreshness(ProjectionFreshness.Revalidating(0uL))
                val empty = WorkspaceLayoutHealth(canChoose = true, sharded = false, 0, 0, false)
                var migrations = 0
                var health = empty
                val repository = object : WorkspaceLayoutRepository {
                    override suspend fun inspect() = health

                    override suspend fun chooseInitial(sharded: Boolean) {
                        health = health.copy(sharded = sharded)
                    }

                    override suspend fun migrate(): WorkspaceLayoutHealth {
                        migrations++
                        health = health.copy(canChoose = false, sharded = true)
                        return health
                    }

                    override suspend fun migrationProgress() = WorkspaceLayoutMigrationProgress(
                        phase = WorkspaceLayoutMigrationPhase.COPYING_MEDIA,
                        completed = 1,
                        total = 2,
                    )
                }
                val layout = WorkspaceLayoutUseCase(repository, FakeWorkspaceMutationLease(engine))
                val viewModel = SettingsWorkspaceLayoutViewModel(layout, ObserveWorkspaceSessionUseCase(engine))
                testScheduler.runCurrent()
                viewModel.state.value shouldBe WorkspaceLayoutUiState.Closed

                engine.publishProjectionFreshness(ProjectionFreshness.Verified(0uL))
                testScheduler.runCurrent()
                viewModel.inspect()
                testScheduler.runCurrent()
                viewModel.state.value shouldBe WorkspaceLayoutUiState.Ready(empty, 0)
                viewModel.state.value.showsManualFolders() shouldBe true

                // Empty workspaces can toggle freely both ways before files commit a layout.
                viewModel.choose(true)
                testScheduler.runCurrent()
                viewModel.state.value shouldBe WorkspaceLayoutUiState.Ready(empty.copy(sharded = true), 0)
                viewModel.state.value.showsManualFolders() shouldBe false

                viewModel.choose(false)
                testScheduler.runCurrent()
                viewModel.state.value shouldBe WorkspaceLayoutUiState.Ready(empty.copy(sharded = false), 0)
                viewModel.state.value.showsManualFolders() shouldBe true

                // Migration is ignored while empty (canChoose = true).
                viewModel.migrate()
                testScheduler.runCurrent()
                migrations shouldBe 0

                // Commit a flat layout on a new workspace generation.
                val committedFlat = WorkspaceLayoutHealth(canChoose = false, sharded = false, 12, 40, false)
                health = committedFlat
                engine.activateWorkspace(StorageLocation("/second"), null)
                testScheduler.runCurrent()
                viewModel.inspect()
                testScheduler.runCurrent()
                shouldThrow<IllegalStateException> { layout.migrate(0) }
                repository.inspect() shouldBe committedFlat

                viewModel.migrate()
                testScheduler.runCurrent()
                viewModel.state.value shouldBe WorkspaceLayoutUiState.Ready(
                    health = committedFlat.copy(sharded = true),
                    generation = 1,
                    migrationCompleted = true,
                )
                migrations shouldBe 1

                viewModel.acknowledgeMigrationCompleted()
                viewModel.state.value shouldBe WorkspaceLayoutUiState.Ready(
                    health = committedFlat.copy(sharded = true),
                    generation = 1,
                    migrationCompleted = false,
                )
            }
        }
    }
}

private class LayoutChoices : WorkspaceLayoutRepository {
    var health = WorkspaceLayoutHealth(true, false, 0, 0, false)
    var inspections = 0
    val unblock = CompletableDeferred<Unit>()
    val writes = mutableListOf<Boolean>()

    override suspend fun inspect(): WorkspaceLayoutHealth {
        inspections++
        return health
    }

    override suspend fun chooseInitial(sharded: Boolean) {
        writes.add(sharded)
        unblock.await()
        health = health.copy(sharded = sharded)
    }

    override suspend fun migrate(): WorkspaceLayoutHealth = error("No files to migrate")

    override suspend fun migrationProgress(): WorkspaceLayoutMigrationProgress = error("No migration in progress")
}
