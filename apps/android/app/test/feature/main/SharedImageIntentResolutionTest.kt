package com.lomo.app.feature.main

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class SharedImageIntentResolutionTest : AppFunSpec() {
    init {
        test("a successful import appends markdown, shows the editor, and consumes the intent") {
            val appended = mutableListOf<String>()
            var editorShown = 0
            var guideRequested = 0
            val consumed = mutableListOf<Long>()

            resolveSharedImageIntent(
                intentId = 7L,
                imageDirectory = "images",
                onRequireImageDirectory = { guideRequested += 1 },
                onSaveImage = { onResult, _ -> onResult("media/a.png") },
                onAppendImageMarkdown = { path -> appended += path },
                onEnsureEditorVisible = { editorShown += 1 },
                onConsume = { id -> consumed += id },
            )

            appended shouldBe listOf("media/a.png")
            editorShown shouldBe 1
            guideRequested shouldBe 0
            consumed shouldBe listOf(7L)
        }

        test("a failed import still reaches a terminal state and consumes the intent") {
            val appended = mutableListOf<String>()
            val consumed = mutableListOf<Long>()

            resolveSharedImageIntent(
                intentId = 9L,
                imageDirectory = "images",
                onRequireImageDirectory = {},
                onSaveImage = { _, onError -> onError() },
                onAppendImageMarkdown = { path -> appended += path },
                onEnsureEditorVisible = {},
                onConsume = { id -> consumed += id },
            )

            appended shouldBe emptyList()
            consumed shouldBe listOf(9L)
        }

        test("a missing image directory requests the guide and consumes the intent") {
            var guideRequested = 0
            val consumed = mutableListOf<Long>()
            var saveAttempts = 0

            resolveSharedImageIntent(
                intentId = 11L,
                imageDirectory = null,
                onRequireImageDirectory = { guideRequested += 1 },
                onSaveImage = { _, _ -> saveAttempts += 1 },
                onAppendImageMarkdown = {},
                onEnsureEditorVisible = {},
                onConsume = { id -> consumed += id },
            )

            guideRequested shouldBe 1
            saveAttempts shouldBe 0
            consumed shouldBe listOf(11L)
        }
    }
}
