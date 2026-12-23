package com.lomo.domain.usecase

import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.WorkspaceCandidateValidator
import com.lomo.domain.testing.DomainFunSpec
import com.lomo.domain.testing.fakes.FakeDirectorySettingsRepository
import com.lomo.domain.testing.fakes.FakeEngineReadinessRepository
import com.lomo.domain.testing.fakes.FakeWorkspaceMutationLease
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SwitchRootStorageUseCaseTest : DomainFunSpec() {
    private val eventLog = mutableListOf<String>()
    private val directorySettingsRepository = FakeDirectorySettingsRepository(eventLog)
    private val workspaceMutationLease = FakeWorkspaceMutationLease()
    private val engineReadinessRepository = FakeEngineReadinessRepository()
    private lateinit var useCase: SwitchRootStorageUseCase

    init {
        beforeTest {
            eventLog.clear()
            directorySettingsRepository.applyFailure = null
            engineReadinessRepository.remainingActivateFailures = 0
            engineReadinessRepository.activateCount = 0
            engineReadinessRepository.clearCount = 0
            engineReadinessRepository.activateFailure = IllegalStateException("open failed")
            useCase =
                SwitchRootStorageUseCase(
                    directorySettingsRepository = directorySettingsRepository,
                    workspaceMutationLease = workspaceMutationLease,
                    engineReadinessRepository = engineReadinessRepository,
                    workspaceCandidateValidator =
                    WorkspaceCandidateValidator { location ->
                        eventLog += "workspace.validateCandidate"
                        require(location.raw.isNotBlank()) { "blank candidate" }
                    },
                )
        }

        test("updateRootLocation commits through activation without a second rebuild then reopens") {
            runTest {
                val previous = StorageLocation("/tmp/previous")
                directorySettingsRepository.setLocation(StorageArea.ROOT, previous)
                val location = StorageLocation("/tmp/lomo")

                useCase.updateRootLocation(location)

                directorySettingsRepository.appliedUpdates shouldBe emptyList()
                engineReadinessRepository.activateCount shouldBe 1
                engineReadinessRepository.lastActivated shouldBe location
                workspaceMutationLease.transitionCount shouldBe 1
                workspaceMutationLease.isWritable() shouldBe true
                eventLog shouldBe
                    listOf(
                        "workspace.validateCandidate",
                        "directory.prepareRootTransition",
                        "directory.markRootTransitionActivated",
                        "directory.commitRootTransition",
                    )
            }
        }

        test("updateRootLocation still commits the durable transition when the caller is cancelled mid-activation") {
            runTest {
                val location = StorageLocation("/tmp/lomo")
                val activationGate = CompletableDeferred<Unit>()
                engineReadinessRepository.activateCheckpoint = { activationGate.await() }

                val job = launch { useCase.updateRootLocation(location) }
                advanceUntilIdle()
                // The journal is prepared and the switch is parked inside engine activation.
                directorySettingsRepository.pendingRootTransition()?.candidate shouldBe location
                engineReadinessRepository.activateCount shouldBe 0

                // Caller abandons the wait (screen navigated away / viewModelScope cancelled).
                job.cancel()
                activationGate.complete(Unit)
                advanceUntilIdle()

                // The durable journal still reaches commit; no prepared transition is abandoned.
                directorySettingsRepository.pendingRootTransition() shouldBe null
                directorySettingsRepository.currentRootLocation() shouldBe location
                engineReadinessRepository.activateCount shouldBe 1
                eventLog shouldBe
                    listOf(
                        "workspace.validateCandidate",
                        "directory.prepareRootTransition",
                        "directory.markRootTransitionActivated",
                        "directory.commitRootTransition",
                    )
            }
        }

        test("updateRootLocation takes no transition and persists nothing when candidate validation fails") {
            runTest {
                val failing =
                    SwitchRootStorageUseCase(
                        directorySettingsRepository = directorySettingsRepository,
                        workspaceMutationLease = workspaceMutationLease,
                        engineReadinessRepository = engineReadinessRepository,
                        workspaceCandidateValidator =
                        WorkspaceCandidateValidator {
                            eventLog += "workspace.validateCandidate"
                            error("candidate unavailable")
                        },
                    )

                val error = runCatching { failing.updateRootLocation(StorageLocation("/tmp/bad")) }.exceptionOrNull()

                error.shouldBeInstanceOf<IllegalStateException>()
                directorySettingsRepository.appliedUpdates shouldBe emptyList()
                engineReadinessRepository.activateCount shouldBe 0
                workspaceMutationLease.transitionCount shouldBe 0
                eventLog shouldBe listOf("workspace.validateCandidate")
            }
        }

        test("updateRootLocation reopens admissions when persist fails") {
            runTest {
                directorySettingsRepository.applyFailure = IllegalStateException("failed")

                val error =
                    runCatching { useCase.updateRootLocation(StorageLocation("content://root")) }
                        .exceptionOrNull()

                error.shouldBeInstanceOf<IllegalStateException>()
                directorySettingsRepository.appliedUpdates shouldBe emptyList()
                engineReadinessRepository.activateCount shouldBe 0
                workspaceMutationLease.transitionCount shouldBe 1
                workspaceMutationLease.isWritable() shouldBe true
            }
        }

        test("updateRootLocation restores previous selection when activate fails") {
            runTest {
                val previous = StorageLocation("/tmp/previous")
                directorySettingsRepository.setLocation(StorageArea.ROOT, previous)
                engineReadinessRepository.remainingActivateFailures = 1
                engineReadinessRepository.activateFailure = IllegalStateException("open failed")

                val error =
                    runCatching { useCase.updateRootLocation(StorageLocation("/tmp/candidate")) }
                        .exceptionOrNull()

                error.shouldBeInstanceOf<IllegalStateException>()
                // The candidate remains uncommitted; recovery reopens the previous authority.
                directorySettingsRepository.appliedUpdates shouldBe emptyList()
                // activate attempted for candidate then for restore
                engineReadinessRepository.activateCount shouldBe 2
                workspaceMutationLease.transitionCount shouldBe 1
                workspaceMutationLease.isWritable() shouldBe true
            }
        }

        test(
            "given a retained verified previous mount when candidate activation fails then rollback keeps its sole owner",
        ) {
            runTest {
                val previous = StorageLocation("/tmp/previous")
                directorySettingsRepository.setLocation(StorageArea.ROOT, previous)
                engineReadinessRepository.activateWorkspace(previous, mediaChange = null)
                val authority = engineReadinessRepository.workspaceAuthority.value
                engineReadinessRepository.activateCount = 0
                engineReadinessRepository.remainingActivateFailures = 2
                engineReadinessRepository.activateFailure = IllegalStateException("candidate rejected")

                val error = runCatching {
                    useCase.updateRootLocation(
                        StorageLocation("/tmp/candidate"),
                    )
                }.exceptionOrNull()

                error.shouldBeInstanceOf<IllegalStateException>().message shouldBe "candidate rejected"
                engineReadinessRepository.mount.value.authority shouldBe authority
                engineReadinessRepository.activateCount shouldBe 1
                directorySettingsRepository.currentRootLocation() shouldBe previous
                workspaceMutationLease.isWritable() shouldBe true
            }
        }

        test("updateRootLocation surfaces restore failure when previous engine cannot reopen") {
            runTest {
                val previous = StorageLocation("/tmp/previous")
                directorySettingsRepository.setLocation(StorageArea.ROOT, previous)
                // Candidate activate fails, then restore activate also fails.
                engineReadinessRepository.remainingActivateFailures = 2
                engineReadinessRepository.activateFailure = IllegalStateException("open failed")

                val error =
                    runCatching { useCase.updateRootLocation(StorageLocation("/tmp/candidate")) }
                        .exceptionOrNull()

                val restoreError = error.shouldBeInstanceOf<WorkspaceAuthorityRestoreException>()
                restoreError.suppressed.single().shouldBeInstanceOf<IllegalStateException>()
                workspaceMutationLease.transitionCount shouldBe 1
                workspaceMutationLease.isWritable() shouldBe true
            }
        }

        test("updateRootLocation reactivates the same location when the engine is not Ready") {
            runTest {
                val location = StorageLocation("/tmp/lomo")
                directorySettingsRepository.setLocation(StorageArea.ROOT, location)
                engineReadinessRepository.activateWorkspace(location, mediaChange = null)
                engineReadinessRepository.publish(
                    EngineReadiness.ReadOnlyRecovery(
                        category = EngineFailureCategory.STORAGE,
                        code = "projection_refresh_failed",
                        retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                        diagnostic = "Workspace projection build failed",
                    ),
                )
                eventLog.clear()
                engineReadinessRepository.activateCount = 0

                useCase.updateRootLocation(location)

                engineReadinessRepository.activateCount shouldBe 1
                engineReadinessRepository.lastActivated shouldBe location
                engineReadinessRepository.readiness.value shouldBe EngineReadiness.Ready
                workspaceMutationLease.transitionCount shouldBe 1
                eventLog shouldBe listOf("workspace.validateCandidate")
            }
        }

        test("updateRootLocation is a no-op when the same Ready location is requested") {
            runTest {
                val location = StorageLocation("/tmp/lomo")
                directorySettingsRepository.setLocation(StorageArea.ROOT, location)
                engineReadinessRepository.activateWorkspace(location, mediaChange = null)
                eventLog.clear()
                engineReadinessRepository.activateCount = 0

                useCase.updateRootLocation(location)

                engineReadinessRepository.activateCount shouldBe 0
                workspaceMutationLease.transitionCount shouldBe 0
                eventLog shouldBe listOf("workspace.validateCandidate")
            }
        }

        test("updateRootLocation resumes a pending transition aimed at the same candidate") {
            runTest {
                // An interrupted earlier attempt left a PREPARED transition for the same target;
                // retrying is the same operation and must not mint a second transition journal.
                val candidate = StorageLocation("/tmp/candidate")
                val interrupted = directorySettingsRepository.prepareRootTransition(candidate, mediaChange = null)
                eventLog.clear()

                useCase.updateRootLocation(candidate)

                engineReadinessRepository.activateCount shouldBe 1
                engineReadinessRepository.lastActivated shouldBe candidate
                directorySettingsRepository.pendingRootTransition() shouldBe null
                directorySettingsRepository.currentRootLocation() shouldBe candidate
                eventLog shouldBe
                    listOf(
                        "workspace.validateCandidate",
                        "directory.markRootTransitionActivated",
                        "directory.commitRootTransition",
                    )
            }
        }

        test("updateRootLocation commits an already-activated transition aimed at the same candidate") {
            runTest {
                // A crash after activation left an ACTIVATED transition: resume re-asserts engine
                // activation and commits under the original operation id.
                val candidate = StorageLocation("/tmp/candidate")
                val interrupted = directorySettingsRepository.prepareRootTransition(candidate, mediaChange = null)
                directorySettingsRepository.markRootTransitionActivated(interrupted.id)
                eventLog.clear()

                useCase.updateRootLocation(candidate)

                engineReadinessRepository.activateCount shouldBe 1
                directorySettingsRepository.pendingRootTransition() shouldBe null
                directorySettingsRepository.currentRootLocation() shouldBe candidate
                eventLog shouldBe
                    listOf(
                        "workspace.validateCandidate",
                        "directory.commitRootTransition",
                    )
            }
        }

        test("updateRootLocation clears stale pending transition before starting a new transition") {
            runTest {
                // Simulate a leftover transition in datastore from a prior crash
                directorySettingsRepository.prepareRootTransition(StorageLocation("/tmp/stale"), mediaChange = null)
                eventLog.clear()

                val location = StorageLocation("/tmp/fresh")
                useCase.updateRootLocation(location)

                engineReadinessRepository.activateCount shouldBe 1
                engineReadinessRepository.lastActivated shouldBe location
                directorySettingsRepository.pendingRootTransition() shouldBe null
                eventLog shouldBe
                    listOf(
                        "workspace.validateCandidate",
                        "directory.rollbackRootTransition",
                        "directory.prepareRootTransition",
                        "directory.markRootTransitionActivated",
                        "directory.commitRootTransition",
                    )
            }
        }
    }
}
