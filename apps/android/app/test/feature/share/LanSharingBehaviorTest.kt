package com.lomo.app.feature.share

import androidx.lifecycle.SavedStateHandle
import com.lomo.app.navigation.ShareRoutePayloadStore
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.collectWhileSubscribed
import com.lomo.app.testing.fakes.FakeEngineDiagnosticsRecorder
import com.lomo.app.testing.fakes.FakeLanShareService
import com.lomo.app.testing.screen
import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.LanShareRuntimeState
import com.lomo.domain.model.LanShareStartupFailure
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class LanSharingBehaviorTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()
    private val network = FakeLanShareService()
    private val directory by lazy { Files.createTempDirectory("share-route").toFile() }
    private val shares by lazy { ShareRoutePayloadStore(directory, dispatcher) }
    private val peer = DiscoveredDevice("test-peer", "Peer", "192.168.1.2", 1080)

    init {
        extension(MainDispatcherExtension(dispatcher))
        afterTest { directory.deleteRecursively() }

        test("sending preserves the selected peer, timestamp and original Markdown references") {
            runTest {
                val content = "memo-content with photo ![photo](images/photo.png)"
                val page = open(content)
                page.send()
                network.sentMemos shouldBe listOf(
                    FakeLanShareService.SentMemo(
                        peer,
                        content,
                        123L,
                    ),
                )
            }
        }

        test("an expired route cannot send an empty memo and explains how to recover") {
            runTest {
                val page = Page(this, SavedStateHandle())
                page.problem shouldBe ShareFeedback(ShareProblem.ContentUnavailable)
                page.send()
                network.sentMemos shouldBe emptyList()
                page.problem shouldBe ShareFeedback(ShareProblem.ContentUnavailable)
            }
        }

        test("a saved inline memo can still be shared if its route key is no longer cached") {
            runTest {
                val page = Page(
                    this,
                    SavedStateHandle(
                        mapOf("payloadKey" to "missing", "memoContent" to "legacy text", "memoTimestamp" to 42L),
                    ),
                )
                page.send()
                network.sentMemos.single().content shouldBe "legacy text"
                network.sentMemos.single().timestamp shouldBe 42L
            }
        }

        test("reopening a share after losing process memory restores the saved memo and timestamp") {
            runTest {
                val route = route("from disk")
                val page = Page(this, route, ShareRoutePayloadStore(directory, dispatcher))
                page.send()
                network.sentMemos.single() shouldBe FakeLanShareService.SentMemo(peer, "from disk", 123L)
                page.problem shouldBe null
            }
        }

        test("a failed send exposes a useful explanation and replaces a stack trace with localized text") {
            runTest {
                val page = open("memo")
                network.sendMemoResult = Result.failure(IllegalStateException("Transfer rejected by Pixel-9"))
                page.send()
                page.problem?.detail shouldBe "Transfer rejected by Pixel-9"
                page.dismiss()
                page.problem shouldBe null
                network.sendMemoResult = Result.failure(
                    IllegalStateException("java.net.SocketTimeoutException: timeout\n\tat okhttp3.RealCall"),
                )
                page.send()
                page.problem shouldBe ShareFeedback(ShareProblem.Send)
                network.sendMemoResult = Result.success(Unit)
                page.send()
                page.problem shouldBe null
            }
        }

        test("editing the device name and dismissing a transfer both surface failures") {
            runTest {
                val page = open("memo")
                network.setLanShareDeviceNameError = IllegalArgumentException("name invalid")
                page.rename("name")
                page.problem?.detail shouldBe "name invalid"
                network.resetTransferStateError = IllegalStateException("reset failed")
                page.reset()
                page.problem?.detail shouldBe "reset failed"
            }
        }

        test("revoking permission hides previously discovered peers until access is granted again") {
            runTest {
                network.discoveredDevices.value = listOf(peer)
                val page = open("memo")
                page.discovery.permission shouldBe LanSharePermissionState.Unrequested
                page.discovery.devices shouldBe emptyList()
                page.grant()
                page.discovery.devices shouldBe listOf(peer)
                page.deny()
                page.discovery.permission shouldBe LanSharePermissionState.Denied
                page.discovery.devices shouldBe emptyList()
                page.grant()
                page.discovery.devices shouldBe listOf(peer)
            }
        }

        test("turning sharing off removes peers and prevents sending to an earlier selection") {
            runTest {
                val page = open("memo")
                network.discoveredDevices.value = listOf(peer)
                page.grant()
                page.discovery.devices shouldBe listOf(peer)
                network.setLanShareEnabled(false)
                settle()
                page.discovery.devices shouldBe emptyList()
                page.send()
                network.sentMemos shouldBe emptyList()
                page.problem shouldBe ShareFeedback(ShareProblem.Disabled)
            }
        }

        test("a runtime permission block hides stale devices without waiting for an Android callback") {
            runTest {
                val page = open("memo")
                network.discoveredDevices.value = listOf(peer)
                page.grant()
                network.lanShareRuntimeState.value = LanShareRuntimeState.PermissionBlocked
                settle()
                page.discovery.permission shouldBe LanSharePermissionState.Denied
                page.discovery.devices shouldBe emptyList()
            }
        }

        test("an unavailable network shows a discovery error and a retry can find the peer") {
            runTest {
                val page = open("memo")
                page.grant()
                network.lanShareStartupFailures.emit(LanShareStartupFailure.DiscoveryStartFailed)
                settle()
                page.discovery.error shouldBe LanShareStartupFailure.DiscoveryStartFailed
                network.discoveredDevices.value = listOf(peer)
                page.grant()
                page.discovery.devices shouldBe listOf(peer)
                page.discovery.error shouldBe null
            }
        }
    }

    private fun settle() {
        dispatcher.scheduler.runCurrent()
        dispatcher.scheduler.advanceUntilIdle()
        dispatcher.scheduler.runCurrent()
    }

    private suspend fun route(content: String) = SavedStateHandle(
        mapOf("payloadKey" to shares.putMemoContent(content), "memoTimestamp" to 123L),
    )

    private suspend fun TestScope.open(content: String) = Page(this, route(content))

    private inner class Page(scope: TestScope, route: SavedStateHandle, source: ShareRoutePayloadStore = shares) {
        private val model = scope.screen {
            ShareViewModel(
                diagnostics = FakeEngineDiagnosticsRecorder(),
                lan = LanShareUiCoordinator(network),
                savedStateHandle = route,
                shares = source,
            )
        }

        init {
            scope.collectWhileSubscribed(model.uiState)
            settle()
        }

        val discovery get() = model.uiState.value.discovery
        val problem get() = model.uiState.value.operationError

        fun grant() = model.lan.granted().also { settle() }
        fun deny() = model.lan.denied().also { settle() }
        fun send() = model.sendMemo(peer).also { settle() }
        fun rename(name: String) = model.updateLanShareDeviceName(name).also { settle() }
        fun reset() = model.resetTransferState().also { settle() }
        fun dismiss() = model.clearOperationError().also { settle() }
    }
}
