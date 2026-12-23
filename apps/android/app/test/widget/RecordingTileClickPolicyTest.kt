package com.lomo.app.widget

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.RecordingSessionState
import io.kotest.matchers.shouldBe

class RecordingTileClickPolicyTest : AppFunSpec() {
    init {
        test("given idle session when clicked then launch trusted start recording activity command") {
            val action = RecordingTileClickPolicy().decide(RecordingSessionState.Idle)

            action shouldBe TileClickAction.LaunchStartRecording
        }

        test("given recording session when clicked then launch trusted stop command bound to that capture") {
            val action =
                RecordingTileClickPolicy().decide(
                    RecordingSessionState.Recording(
                        filename = "voice_20260702_100000.m4a",
                        startedAtMillis = 1_000L,
                        captureId = com.lomo.domain.model.RecordingCaptureId("recording-test"),
                        draftId = com.lomo.domain.model.DraftId("recording-test"),
                    ),
                )

            action shouldBe TileClickAction.LaunchStopRecording(captureId = "recording-test")
        }

        test("presentation marks idle tile inactive with start label and recording tile active with stop label") {
            RecordingTileClickPolicy().presentation(RecordingSessionState.Idle) shouldBe
                RecordingTilePresentation.Start

            RecordingTileClickPolicy().presentation(
                RecordingSessionState.Recording(
                    filename = "voice_20260702_100000.m4a",
                    startedAtMillis = 1_000L,
                    captureId = com.lomo.domain.model.RecordingCaptureId("recording-test"),
                    draftId = com.lomo.domain.model.DraftId("recording-test"),
                ),
            ) shouldBe RecordingTilePresentation.Stop
        }
    }
}
