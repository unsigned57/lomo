package com.lomo.data.recording

import com.lomo.data.repository.RecordingMediaRepository
import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.model.RecordingSessionState
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.VoiceRecordingRepository
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingSessionImplTest : DataFunSpec() {
    private val testScheduler = TestCoroutineScheduler()
    private val testDispatcher = UnconfinedTestDispatcher(testScheduler)

    init {
        test(
            "given two captures in one editor draft when restarted then stale stop commands cannot name the new capture",
        ) {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)
                val draft = com.lomo.domain.model.DraftId("same-editor")
                fixture.session.startRecording(draft)
                val firstCapture = fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Recording>()
                    .captureId
                fixture.session.stopRecording()
                fixture.session.startRecording(draft)
                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Recording>().captureId shouldNotBe
                    firstCapture
                fixture.session.cancelRecording()
            }
        }

        test("given an editor draft when capture starts then recording retains that media lease owner") {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)
                val draft = com.lomo.domain.model.DraftId("editor-with-existing-attachments")
                fixture.session.startRecording(draft)
                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Recording>().draftId shouldBe draft
                fixture.session.cancelRecording()
            }
        }

        test("startRecording transitions to Recording and starts foreground service") {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)

                fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()

                val state = fixture.session.state.value
                state.shouldBeInstanceOf<RecordingSessionState.Recording>()
                state.filename shouldNotBe null
                state.startedAtMillis shouldNotBe 0L
                fixture.serviceController.startCallCount shouldBe 1
            }
        }

        test("stopRecording returns markdown, returns to Idle, and stops foreground service") {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)

                fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()

                val recordingState = fixture.session.state.value as RecordingSessionState.Recording
                val markdown = fixture.session.stopRecording()
                advanceUntilIdle()

                // Markdown dest is finalizeVoiceCapture result (D4 stage path), not raw capture basename alone.
                markdown shouldBe "![voice](media/${recordingState.filename})"
                fixture.mediaRepository.finalizeCallCount shouldBe 1
                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Idle>()
                fixture.session.durationMillis.value shouldBe 0L
                fixture.session.amplitude.value shouldBe null
                fixture.serviceController.stopCallCount shouldNotBe 0
            }
        }

        test("stopRecording failure returns null, returns to Idle, and surfaces error") {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)

                fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()
                fixture.voiceRecordingRepository.stopException = IllegalStateException("encoder failed")

                val markdown = fixture.session.stopRecording()
                advanceUntilIdle()

                markdown.shouldBeNull()
                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Idle>()
                fixture.session.errorMessage.value shouldBe "Failed to stop recording: encoder failed"
                fixture.serviceController.stopCallCount shouldNotBe 0
            }
        }

        test("cancelRecording returns to Idle, stops foreground service, without markdown") {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)

                fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()

                fixture.session.cancelRecording()
                advanceUntilIdle()

                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Idle>()
                fixture.session.durationMillis.value shouldBe 0L
                fixture.session.amplitude.value shouldBe null
                fixture.serviceController.stopCallCount shouldNotBe 0
            }
        }

        test("stopRecording while Idle is idempotent and returns null without side effects") {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)

                val markdown = fixture.session.stopRecording()

                markdown.shouldBeNull()
                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Idle>()
                fixture.serviceController.stopCallCount shouldBe 0
            }
        }

        test("cancelRecording while Idle is idempotent without side effects") {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)

                fixture.session.cancelRecording()

                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Idle>()
                fixture.serviceController.stopCallCount shouldBe 0
            }
        }

        test("startRecording while Recording is idempotent: does not start a second service") {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)

                fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()

                fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()

                fixture.serviceController.startCallCount shouldBe 1
            }
        }

        test("concurrent startRecording calls publish exactly one recorder-backed session") {
            runTest(StandardTestDispatcher()) {
                val startMayComplete = CompletableDeferred<Unit>()
                val fixture =
                    createFixture(backgroundScope, testScheduler).also {
                        it.voiceRecordingRepository.awaitStartCompletion = startMayComplete
                    }

                val first = async { fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test")) }
                val second = async { fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test")) }
                runCurrent()

                fixture.voiceRecordingRepository.startCallCount shouldBe 1
                fixture.serviceController.startCallCount shouldBe 0

                startMayComplete.complete(Unit)
                advanceUntilIdle()

                first.await()
                second.await()
                fixture.voiceRecordingRepository.startCallCount shouldBe 1
                fixture.serviceController.startCallCount shouldBe 1
                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Recording>()
            }
        }

        test("startRecording failure keeps state Idle, sets errorMessage, does not start service") {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)
                fixture.voiceRecordingRepository.startException = IllegalStateException("mic unavailable")

                fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()

                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Idle>()
                fixture.session.errorMessage.value shouldBe "Failed to start recording: mic unavailable"
                fixture.serviceController.startCallCount shouldBe 0
            }
        }

        test(
            "given an active capture when the recorder reports a mid-capture failure then the session fails closed with timing stopped",
        ) {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)

                fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()
                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Recording>()

                fixture.voiceRecordingRepository.captureFailure = IllegalStateException("encoder died")
                testScheduler.advanceTimeBy(VISUALIZER_UPDATE_INTERVAL_FOR_TEST + 1)
                advanceUntilIdle()

                fixture.session.state.value.shouldBeInstanceOf<RecordingSessionState.Idle>()
                fixture.session.errorMessage.value shouldBe "Recording failed: encoder died"
                fixture.serviceController.stopCallCount shouldNotBe 0
                val durationAfterFailure = fixture.session.durationMillis.value
                testScheduler.advanceTimeBy(VISUALIZER_UPDATE_INTERVAL_FOR_TEST * 4)
                advanceUntilIdle()
                fixture.session.durationMillis.value shouldBe durationAfterFailure
            }
        }

        test("given an unavailable amplitude device when sampled then the session publishes no amplitude value") {
            runTest(testDispatcher) {
                val fixture = createFixture(backgroundScope, testScheduler)
                fixture.voiceRecordingRepository.amplitudeSample = null

                fixture.session.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                testScheduler.advanceTimeBy(VISUALIZER_UPDATE_INTERVAL_FOR_TEST + 1)
                advanceUntilIdle()

                fixture.session.amplitude.value shouldBe null
            }
        }
    }
}

private const val VISUALIZER_UPDATE_INTERVAL_FOR_TEST = 50L

private data class RecordingSessionFixture(
    val session: RecordingSessionImpl,
    val voiceRecordingRepository: FakeVoiceRecordingRepository,
    val serviceController: FakeRecordingServiceController,
    val mediaRepository: RecordingMediaRepository,
)

@OptIn(ExperimentalCoroutinesApi::class)
private fun createFixture(appScope: CoroutineScope, scheduler: TestCoroutineScheduler): RecordingSessionFixture {
    val voiceRecordingRepository = FakeVoiceRecordingRepository()
    val serviceController = FakeRecordingServiceController()
    val mediaRepository = RecordingMediaRepository()
    val session =
        RecordingSessionImpl(
            appScope = appScope,
            voiceRecordingRepository = voiceRecordingRepository,
            mediaRepository = mediaRepository,
            serviceController = serviceController,
        ).also {
            it.recordingTimerDispatcher = StandardTestDispatcher(scheduler)
        }
    return RecordingSessionFixture(
        session = session,
        voiceRecordingRepository = voiceRecordingRepository,
        serviceController = serviceController,
        mediaRepository = mediaRepository,
    )
}

private class FakeVoiceRecordingRepository : VoiceRecordingRepository {
    var startException: Throwable? = null
    var stopException: Throwable? = null
    var awaitStartCompletion: CompletableDeferred<Unit>? = null
    var amplitudeSample: Int? = 0
    var captureFailure: Throwable? = null
    var startCallCount = 0
        private set

    override suspend fun start(outputLocation: StorageLocation) {
        startCallCount += 1
        awaitStartCompletion?.await()
        startException?.let { throw it }
    }

    override suspend fun stop() {
        stopException?.let { throw it }
    }

    override fun sampleAmplitude(): Int? = amplitudeSample

    override fun captureFailure(): Throwable? = captureFailure
}

private class FakeRecordingServiceController : RecordingServiceController {
    var startCallCount = 0
        private set
    var stopCallCount = 0
        private set

    override fun start() {
        startCallCount += 1
    }

    override fun stop() {
        stopCallCount += 1
    }
}
