package com.lomo.app.startup

import com.lomo.app.feature.update.UpdateStartupOrchestrator
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.MemoCollectionFixture
import com.lomo.app.widget.WidgetPreviewPublisher
import com.lomo.domain.model.AppUpdateCheckOutcome
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.ThemeMode
import com.lomo.domain.repository.SecuritySessionController
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppStartupBehaviorTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()
    private val library = MemoCollectionFixture()
    private val themes = mutableListOf<ThemeMode>()
    private val ready = CompletableDeferred<Unit>()
    private var locked = false
    private var restores = 0
    private var shortcuts = 0
    private var previews = 0
    private var updates = 0

    init {
        extension(MainDispatcherExtension(dispatcher))

        test("first frame releases launcher work while maintenance waits for the selected library") {
            runTest {
                library.engine.publish(EngineReadiness.Opening)
                library.settings.setThemeModeNow(ThemeMode.DARK)
                val app = application()
                ready.complete(Unit)
                repeat(2) { app.start() }
                runCurrent()
                restores shouldBe 1
                themes shouldBe listOf(ThemeMode.DARK)
                shortcuts shouldBe 0
                updates shouldBe 0
                previews shouldBe 0
                library.media.inventoryScans shouldBe 0

                app.onFirstFrameDrawn()
                runCurrent()
                shortcuts shouldBe 1
                updates shouldBe 1
                previews shouldBe 1
                library.version.lastAppVersion shouldBe ""
                library.media.inventoryScans shouldBe 0

                library.engine.activateWorkspace(StorageLocation("/notes"), null)
                runCurrent()
                library.version.lastAppVersion shouldBe "1.0.0(1)"
                library.store.workspaceRefreshes shouldBe 1
                app.onFirstFrameDrawn()
                app.start()
                library.settings.setThemeModeNow(ThemeMode.LIGHT)
                runCurrent()
                themes shouldBe listOf(ThemeMode.DARK, ThemeMode.LIGHT)
                library.store.workspaceRefreshes shouldBe 1
                shortcuts shouldBe 1
                updates shouldBe 1
                previews shouldBe 1
            }
        }

        test("an early frame cannot bypass security and a broken launcher cannot block startup") {
            runTest {
                val app = application(launcherFails = true)
                app.onFirstFrameDrawn()
                app.start()
                runCurrent()
                themes shouldBe listOf(ThemeMode.SYSTEM)
                shortcuts shouldBe 0
                updates shouldBe 0
                ready.complete(Unit)
                runCurrent()
                library.version.lastAppVersion shouldBe "1.0.0(1)"
                library.store.workspaceRefreshes shouldBe 0
                app.start()
                runCurrent()
                shortcuts shouldBe 1
                previews shouldBe 1
                updates shouldBe 1
            }
        }

        test("a failed upgrade retries without publishing shortcuts or checking for updates twice") {
            runTest {
                library.engine.activateWorkspace(StorageLocation("/notes"), null)
                library.store.refreshMemosFailure = IllegalStateException("drive unavailable")
                val app = application()
                ready.complete(Unit)
                app.start()
                app.onFirstFrameDrawn()
                runCurrent()
                library.version.lastAppVersion shouldBe ""
                shortcuts shouldBe 1
                updates shouldBe 1

                library.store.refreshMemosFailure = null
                app.start()
                runCurrent()
                library.version.lastAppVersion shouldBe "1.0.0(1)"
                library.store.workspaceRefreshes shouldBe 1
                shortcuts shouldBe 1
                previews shouldBe 1
                updates shouldBe 1
                restores shouldBe 1
            }
        }

        test("retrying a failed session restore retains an early frame and the live theme") {
            runTest {
                locked = true
                ready.complete(Unit)
                val app = application()
                app.onFirstFrameDrawn()
                app.start()
                runCurrent()
                library.version.lastAppVersion shouldBe ""
                shortcuts shouldBe 0
                themes shouldBe listOf(ThemeMode.SYSTEM)

                locked = false
                app.start()
                runCurrent()
                restores shouldBe 2
                themes shouldBe listOf(ThemeMode.SYSTEM)
                library.version.lastAppVersion shouldBe "1.0.0(1)"
                shortcuts shouldBe 1
            }
        }

        test("closing before the first frame leaves the journal and launcher untouched") {
            runTest {
                val app = application()
                ready.complete(Unit)
                app.start()
                runCurrent()
                backgroundScope.cancel()
                app.onFirstFrameDrawn()
                runCurrent()
                restores shouldBe 1
                shortcuts shouldBe 0
                previews shouldBe 0
                updates shouldBe 0
                library.version.lastAppVersion shouldBe ""
            }
        }
    }

    private fun TestScope.application(launcherFails: Boolean = false): AppStartupCoordinator =
        library.start(this, dispatcher) {
            single<SecuritySessionController> {
                object : SecuritySessionController {
                    override suspend fun refresh() {
                        restores++
                        ready.await()
                        check(!locked) { "Unlock required" }
                    }

                    override fun recordAuthenticated() = error("Startup cannot authenticate the user")
                    override fun recordBackgrounded() = error("No background event")
                }
            }
            single { ThemeSideEffect({ themes.lastOrNull() == it }, themes::add) }
            single<DynamicShortcutPublisher> {
                DynamicShortcutPublisher {
                    shortcuts++
                    check(!launcherFails) { "Launcher unavailable" }
                }
            }
            single<WidgetPreviewPublisher> { WidgetPreviewPublisher { previews++ } }
            single {
                UpdateStartupOrchestrator {
                    updates++
                    AppUpdateCheckOutcome.UpToDate
                }
            }
        }.get()
}
