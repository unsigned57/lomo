package com.lomo.domain.usecase

import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.testing.fakes.FakeDirectorySettingsRepository
import com.lomo.domain.testing.fakes.FakeEngineReadinessRepository
import com.lomo.domain.testing.fakes.FakeWorkspaceMutationLease
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

class MediaDirectoryRestoreCancellationTest :
    FunSpec({
        test("given cancelled candidate activation when a media rebind exits then previous authority is restored") {
            runTest {
                val directories = FakeDirectorySettingsRepository()
                val previous = StorageLocation("/old-images")
                directories.setLocation(StorageArea.IMAGE, previous)
                val engine = FakeEngineReadinessRepository()
                val workspace = StorageLocation("/notes")
                engine.activateWorkspace(workspace, mediaChange = null)
                var attempts = 0
                engine.activateCheckpoint = {
                    attempts += 1
                    if (attempts == 1) throw CancellationException("candidate cancelled")
                }
                val useCase = SwitchRootStorageUseCase(
                    directories,
                    FakeWorkspaceMutationLease(engine),
                    engine,
                )
                val failure = runCatching {
                    useCase.updateMediaLocation(StorageAreaUpdate(StorageArea.IMAGE, StorageLocation("/new-images")))
                }.exceptionOrNull()
                failure.shouldBeInstanceOf<CancellationException>().message shouldBe "candidate cancelled"
                directories.currentLocation(StorageArea.IMAGE) shouldBe previous
                engine.activeWorkspaceLocation.value shouldBe workspace
            }
        }

        test("given cancelled authority restoration when a media rebind fails then cancellation remains observable") {
            runTest {
                val directories = FakeDirectorySettingsRepository()
                val previous = StorageLocation("/old-images")
                directories.setLocation(StorageArea.IMAGE, previous)
                val engine = FakeEngineReadinessRepository()
                engine.activateWorkspace(StorageLocation("/notes"), mediaChange = null)
                var attempts = 0
                engine.activateCheckpoint = {
                    attempts += 1
                    if (attempts == 1) throw IllegalStateException("candidate activation failed")
                    throw CancellationException("restore cancelled")
                }
                val useCase = SwitchRootStorageUseCase(
                    directories,
                    FakeWorkspaceMutationLease(engine),
                    engine,
                )
                val failure = runCatching {
                    useCase.updateMediaLocation(StorageAreaUpdate(StorageArea.IMAGE, StorageLocation("/new-images")))
                }.exceptionOrNull()
                failure.shouldBeInstanceOf<CancellationException>().message shouldBe "restore cancelled"
                directories.currentLocation(StorageArea.IMAGE) shouldBe previous
                engine.activeWorkspaceLocation.value shouldBe null
            }
        }
    })
