package com.lomo.app.feature.main

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.collectWhileSubscribed
import com.lomo.domain.model.RecordingSessionState
import com.lomo.domain.repository.RecordingSession
import com.lomo.domain.usecase.RecordingSessionUseCase
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingViewModelTest : AppFunSpec() {
    private val testDispatcher = StandardTestDispatcher()
    private val fakeSession = FakeRecordingSession()

    init {
        extension(MainDispatcherExtension(testDispatcher))

        beforeTest {
            fakeSession.reset()
        }

        test("startRecording enters recording mode") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()

                viewModel.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()

                viewModel.isRecording.value shouldBe true
                viewModel.errorMessage.value shouldBe null
            }
        }

        test("stopping a recording with a live timer and amplitude resets both and returns markdown") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()
                var resultMarkdown: String? = null

                viewModel.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()
                fakeSession.publishSample(durationMillis = 50L, amplitude = 42)
                viewModel.recordingDuration.value shouldBe 50L
                viewModel.recordingAmplitude.value shouldBe 42

                viewModel.stopRecording { resultMarkdown = it }
                advanceUntilIdle()

                viewModel.isRecording.value shouldBe false
                viewModel.recordingDuration.value shouldBe 0L
                viewModel.recordingAmplitude.value shouldBe 0
                resultMarkdown?.startsWith("![voice](") shouldBe true
            }
        }

        test("startRecording failure reports error and stays Idle") {
            runTest(testDispatcher) {
                fakeSession.startException = IllegalStateException("mic unavailable")
                val viewModel = createViewModel()

                viewModel.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()

                viewModel.isRecording.value shouldBe false
                viewModel.errorMessage.value shouldBe "Failed to start recording: mic unavailable"
            }
        }

        test("cancelRecording resets state") {
            runTest(testDispatcher) {
                val viewModel = createViewModel()

                viewModel.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()
                viewModel.cancelRecording()
                advanceUntilIdle()

                viewModel.isRecording.value shouldBe false
                viewModel.recordingDuration.value shouldBe 0L
                viewModel.recordingAmplitude.value shouldBe 0
            }
        }

        test("clearError removes existing failure message") {
            runTest(testDispatcher) {
                fakeSession.startException = IllegalStateException("mic unavailable")
                val viewModel = createViewModel()

                viewModel.startRecording(com.lomo.domain.model.DraftId("editor-test"))
                advanceUntilIdle()
                viewModel.errorMessage.value shouldBe "Failed to start recording: mic unavailable"

                viewModel.clearError()

                viewModel.errorMessage.value shouldBe null
            }
        }
    }

    private fun TestScope.createViewModel(): RecordingViewModel {
        val viewModel = RecordingViewModel(RecordingSessionUseCase(fakeSession))
        collectWhileSubscribed(viewModel.isRecording)
        return viewModel
    }
}

private class FakeRecordingSession : RecordingSession {
    private val _state = MutableStateFlow<RecordingSessionState>(RecordingSessionState.Idle)
    override val state: StateFlow<RecordingSessionState> = _state.asStateFlow()

    private val _durationMillis = MutableStateFlow(0L)
    override val durationMillis: StateFlow<Long> = _durationMillis.asStateFlow()

    private val _amplitude = MutableStateFlow(0)
    override val amplitude: StateFlow<Int> = _amplitude.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    override val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    var startException: Throwable? = null

    fun publishSample(durationMillis: Long, amplitude: Int) {
        _durationMillis.value = durationMillis
        _amplitude.value = amplitude
    }

    fun reset() {
        _state.value = RecordingSessionState.Idle
        _durationMillis.value = 0L
        _amplitude.value = 0
        _errorMessage.value = null
        startException = null
    }

    override suspend fun startRecording(draftId: com.lomo.domain.model.DraftId) {
        startException?.let {
            _errorMessage.value = "Failed to start recording: ${it.message}"
            return
        }
        _state.value =
            RecordingSessionState.Recording(
                filename = "voice_20260324_100000.m4a",
                startedAtMillis = System.currentTimeMillis(),
                captureId = com.lomo.domain.model.RecordingCaptureId("recording-test"),
                draftId = draftId,
            )
        _durationMillis.value = 0
        _amplitude.value = 0
    }

    override suspend fun stopRecording(): String? {
        val recording = _state.value as? RecordingSessionState.Recording ?: return null
        _state.value = RecordingSessionState.Idle
        _durationMillis.value = 0
        _amplitude.value = 0
        return "![voice](${recording.filename})"
    }

    override suspend fun cancelRecording() {
        _state.value = RecordingSessionState.Idle
        _durationMillis.value = 0
        _amplitude.value = 0
    }

    override fun clearError() {
        _errorMessage.value = null
    }
}
