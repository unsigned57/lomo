package com.lomo.app.feature.main

import com.lomo.app.ExternalAppCommand
import com.lomo.app.ExternalAppCommandAction
import com.lomo.app.ExternalAppCommandSource
import com.lomo.app.ExternalAppCommandStatus
import com.lomo.app.ExternalAppCommandTerminalResult
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class QuickBallRecordingCommandTest : AppFunSpec() {
    init {
        test(
            "given no microphone permission when recording is requested then the editor and permission prompt precede capture",
        ) {
            val plan = planExternalAppCommandExecution(
                quickBallRecordingCommand(),
                recordingReadiness(permission = false),
            )
            plan.statusUpdate shouldBe ExternalAppCommandStatus.WaitingForRecordAudioPermission
            plan.steps shouldBe listOf(
                ExternalAppCommandStep.OpenDraftEditor,
                ExternalAppCommandStep.RequestRecordAudioPermission,
            )
            plan.terminalResult shouldBe null
        }

        test("given no voice directory when recording is requested then directory setup is required before capture") {
            val plan = planExternalAppCommandExecution(
                quickBallRecordingCommand(),
                recordingReadiness().copy(voiceDirectoryConfigured = false),
            )
            plan.statusUpdate shouldBe ExternalAppCommandStatus.WaitingForVoiceDirectory
            plan.steps shouldBe listOf(ExternalAppCommandStep.RequestVoiceDirectory)
        }

        test("given an existing editor when recording is requested then its draft is reused") {
            val plan = planExternalAppCommandExecution(
                quickBallRecordingCommand(),
                recordingReadiness().copy(editorVisible = true),
            )
            plan.steps shouldBe listOf(
                ExternalAppCommandStep.EnsureEditorVisible,
                ExternalAppCommandStep.StartRecording,
            )
            plan.terminalResult shouldBe ExternalAppCommandTerminalResult.Executed
        }

        test("given capture is already running when recording is requested again then a second capture never starts") {
            val plan = planExternalAppCommandExecution(
                quickBallRecordingCommand(),
                recordingReadiness().copy(isRecording = true),
            )
            plan.steps shouldBe emptyList()
            plan.terminalResult shouldBe ExternalAppCommandTerminalResult.AlreadySatisfied
        }
    }
}

private fun quickBallRecordingCommand(): ExternalAppCommand = ExternalAppCommand(
    id = "gesture-recording",
    action = ExternalAppCommandAction.StartRecording,
    source = ExternalAppCommandSource.QuickBall,
    status = ExternalAppCommandStatus.Pending,
    createdAtMillis = 1L,
    expiresAtMillis = 1_000L,
)

private fun recordingReadiness(permission: Boolean = true): ExternalAppCommandReadiness = ExternalAppCommandReadiness(
    appReady = true,
    voiceDirectoryConfigured = true,
    editorVisible = false,
    canOpenDraftEditor = true,
    hasRecordAudioPermission = permission,
    isRecording = false,
)
