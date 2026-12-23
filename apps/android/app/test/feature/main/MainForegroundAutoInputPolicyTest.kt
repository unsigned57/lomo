package com.lomo.app.feature.main

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class MainForegroundAutoInputPolicyTest : AppFunSpec() {
    init {
        test("given enabled ready main when foreground entry is new then draft editor opens") {
            val decision =
                resolveMainForegroundAutoInputDecision(
                    MainForegroundAutoInputFacts(
                        foregroundEntryId = 7L,
                        handledForegroundEntryId = 6L,
                        enabled = true,
                        isReady = true,
                        explicitEntryPending = false,
                        editorVisible = false,
                        isRecording = false,
                        hasPendingNewMemoCreation = false,
                    ),
                )

            decision shouldBe MainForegroundAutoInputPolicy.OpenDraftEditor
        }

        test("given visible editor when foreground entry is new then editor is refocused") {
            val decision =
                resolveMainForegroundAutoInputDecision(
                    MainForegroundAutoInputFacts(
                        foregroundEntryId = 7L,
                        handledForegroundEntryId = 6L,
                        enabled = true,
                        isReady = true,
                        explicitEntryPending = false,
                        editorVisible = true,
                        isRecording = false,
                        hasPendingNewMemoCreation = false,
                    ),
                )

            decision shouldBe MainForegroundAutoInputPolicy.RefocusEditor
        }

        test("given explicit entry or busy editor state when foreground entry is new then auto input is suppressed") {
            val explicitEntryDecision =
                resolveMainForegroundAutoInputDecision(
                    MainForegroundAutoInputFacts(
                        foregroundEntryId = 7L,
                        handledForegroundEntryId = 6L,
                        enabled = true,
                        isReady = true,
                        explicitEntryPending = true,
                        editorVisible = false,
                        isRecording = false,
                        hasPendingNewMemoCreation = false,
                    ),
                )
            val recordingDecision =
                resolveMainForegroundAutoInputDecision(
                    MainForegroundAutoInputFacts(
                        foregroundEntryId = 7L,
                        handledForegroundEntryId = 6L,
                        enabled = true,
                        isReady = true,
                        explicitEntryPending = false,
                        editorVisible = false,
                        isRecording = true,
                        hasPendingNewMemoCreation = false,
                    ),
                )
            val pendingCreationDecision =
                resolveMainForegroundAutoInputDecision(
                    MainForegroundAutoInputFacts(
                        foregroundEntryId = 7L,
                        handledForegroundEntryId = 6L,
                        enabled = true,
                        isReady = true,
                        explicitEntryPending = false,
                        editorVisible = false,
                        isRecording = false,
                        hasPendingNewMemoCreation = true,
                    ),
                )

            explicitEntryDecision shouldBe MainForegroundAutoInputPolicy.Suppress
            recordingDecision shouldBe MainForegroundAutoInputPolicy.Suppress
            pendingCreationDecision shouldBe MainForegroundAutoInputPolicy.Suppress
        }

        test("given not ready main when foreground entry is new then policy waits without consuming") {
            val decision =
                resolveMainForegroundAutoInputDecision(
                    MainForegroundAutoInputFacts(
                        foregroundEntryId = 7L,
                        handledForegroundEntryId = 6L,
                        enabled = true,
                        isReady = false,
                        explicitEntryPending = false,
                        editorVisible = false,
                        isRecording = false,
                        hasPendingNewMemoCreation = false,
                    ),
                )

            decision shouldBe MainForegroundAutoInputPolicy.WaitForReady
        }

        test("given disabled or already handled foreground entry then no editor command is requested") {
            val disabledDecision =
                resolveMainForegroundAutoInputDecision(
                    MainForegroundAutoInputFacts(
                        foregroundEntryId = 7L,
                        handledForegroundEntryId = 6L,
                        enabled = false,
                        isReady = true,
                        explicitEntryPending = false,
                        editorVisible = false,
                        isRecording = false,
                        hasPendingNewMemoCreation = false,
                    ),
                )
            val handledDecision =
                resolveMainForegroundAutoInputDecision(
                    MainForegroundAutoInputFacts(
                        foregroundEntryId = 7L,
                        handledForegroundEntryId = 7L,
                        enabled = true,
                        isReady = true,
                        explicitEntryPending = false,
                        editorVisible = false,
                        isRecording = false,
                        hasPendingNewMemoCreation = false,
                    ),
                )

            disabledDecision shouldBe MainForegroundAutoInputPolicy.Suppress
            handledDecision shouldBe MainForegroundAutoInputPolicy.Ignore
        }
    }
}
