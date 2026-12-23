package com.lomo.app.feature.common

import app.cash.turbine.testIn
import app.cash.turbine.turbineScope
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceAttachmentDirectories
import com.lomo.domain.model.WorkspaceMount
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppConfigStateProviderTest : AppFunSpec() {
    private val testDispatcher = StandardTestDispatcher()

    init {
        extension(MainDispatcherExtension(testDispatcher))

        test("directory consumers observe the installed notes and independent image roots") {
            runTest {
                val initial = WorkspaceMount.Opening.copy(location = StorageLocation("/root/one"))
                val mounted = MutableStateFlow(initial)
                val appConfigRepository = FakeAppConfigRepository()

                val provider =
                    AppConfigStateProvider(
                        workspaceSession = com.lomo.domain.usecase.ObserveWorkspaceSessionUseCase(
                            object : com.lomo.domain.repository.EngineReadinessRepository by
                            com.lomo.app.testing.fakes.FakeEngineReadinessRepository() {
                                override val mount: kotlinx.coroutines.flow.StateFlow<WorkspaceMount> = mounted
                            },
                        ),
                        appConfigUiCoordinator = AppConfigUiCoordinator(appConfigRepository),
                        appPreferencesSnapshotRepository = appConfigRepository,
                        customFontHost = com.lomo.app.testing.fakes.testCustomFontHost(
                            com.lomo.app.testing.fakes.FakeCustomFontStore(),
                        ),
                        preferencesHealthRepository = com.lomo.app.testing.fakes.FakePreferencesHealthRepository(),
                        appScope = backgroundScope,
                    )

                turbineScope {
                    val root = provider.rootDirectory.testIn(backgroundScope)
                    val images = provider.imageDirectory.testIn(backgroundScope)
                    val voice = provider.voiceDirectory.testIn(backgroundScope)
                    root.awaitItem() shouldBe null
                    images.awaitItem() shouldBe null
                    voice.awaitItem() shouldBe null
                    root.awaitItem() shouldBe "/root/one"
                    images.expectNoEvents()
                    voice.expectNoEvents()

                    mounted.value = initial.copy(
                        location = StorageLocation("/root/two"),
                        attachments = WorkspaceAttachmentDirectories(
                            images = StorageLocation("/independent/images"),
                            recordings = StorageLocation("/independent/voice"),
                        ),
                    )
                    root.awaitItem() shouldBe "/root/two"
                    images.awaitItem() shouldBe "/independent/images"
                    voice.awaitItem() shouldBe "/independent/voice"
                    root.cancel()
                    images.cancel()
                }
            }
        }
    }
}
