package com.lomo.app.feature.memo

import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.verifiedEditSession
import com.lomo.app.util.CameraMode
import com.lomo.app.util.PendingCapture
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.Memo
import com.lomo.ui.component.input.InputEditorDisplayMode
import io.kotest.matchers.shouldBe
import kotlin.io.path.createTempDirectory

class MemoEditorControllerTest : AppFunSpec() {
    init {
        test("appendMarkdownBlock inserts strictly at active selection cursor and range") {
            val controller = MemoEditorController()

            // Scenario 1: Cursor is in the middle of text
            controller.openForCreate("Hello World")
            controller.updateInputValue(TextFieldValue("Hello World", TextRange(5)))

            controller.appendMarkdownBlock("![image](path)")
            controller.inputValue.text shouldBe "Hello\n![image](path)\n World"

            // Scenario 2: Selection range (replaces selected range)
            controller.openForCreate("Hello Beautiful World")
            controller.updateInputValue(TextFieldValue("Hello Beautiful World", TextRange(6, 15)))

            controller.appendMarkdownBlock("![image](path)")
            controller.inputValue.text shouldBe "Hello \n![image](path)\n World"
        }

        test("appendImagesMarkdown formats multiple images as consecutive block lines") {
            val controller = MemoEditorController()
            controller.openForCreate("Prefix Note")
            controller.updateInputValue(TextFieldValue("Prefix Note", TextRange(11)))

            // Empty list leaves text untouched
            controller.appendImagesMarkdown(emptyList())
            controller.inputValue.text shouldBe "Prefix Note"
            controller.inputValue.selection shouldBe TextRange(11)

            // Multiple images appended atomically
            val images = listOf("images/1.jpg", "images/2.png")
            controller.appendImagesMarkdown(images)
            controller.inputValue.text shouldBe "Prefix Note\n![image](images/1.jpg)\n![image](images/2.png)"
            controller.inputValue.selection shouldBe TextRange(controller.inputValue.text.length)
        }
        test("camera results keep only nonempty successful captures for the originating draft") {
            val cache = createTempDirectory("camera").toFile()
            val draft = DraftId("camera")
            try {
                val clip = PendingCapture.create(cache, CameraMode.VIDEO, draft)
                clip.file.extension shouldBe "mp4"
                clip.file.writeBytes(byteArrayOf(1))
                clip.accept(true, draft) shouldBe true
                clip.file.exists() shouldBe true
                clip.discard()
                clip.file.exists() shouldBe false

                val cancelled = PendingCapture.create(cache, CameraMode.PHOTO, draft)
                cancelled.file.extension shouldBe "jpg"
                cancelled.file.writeBytes(byteArrayOf(2))
                cancelled.accept(false, draft) shouldBe false
                cancelled.file.exists() shouldBe false

                val empty = PendingCapture.create(cache, CameraMode.VIDEO, draft)
                empty.accept(true, draft) shouldBe false
                empty.file.exists() shouldBe false

                val stale = PendingCapture.create(cache, CameraMode.VIDEO, draft)
                stale.file.writeBytes(byteArrayOf(3))
                stale.accept(true, DraftId("other")) shouldBe false
                stale.file.exists() shouldBe false
            } finally {
                cache.deleteRecursively()
            }
        }

        test("photo and video picking requires an active image directory") {
            val session = MemoEditorSessionState(imageDirectory = null, ownerDraftId = DraftId("picker"))
            session.pickerMediaType() shouldBe null
            val workspace = session.copy(rootPath = "/notes")
            workspace.pickerMediaType() shouldBe null
            workspace.copy(imageDirectory = "/notes").pickerMediaType() shouldBe PickVisualMedia.ImageAndVideo
            workspace.copy(imageDirectory = "/images").pickerMediaType() shouldBe PickVisualMedia.ImageAndVideo
        }

        test("mixed visual attachments preserve picker order at the selection") {
            val controller = MemoEditorController()
            controller.openForCreate("a-b")
            controller.updateInputValue(TextFieldValue("a-b", TextRange(1, 2)))
            controller.appendImagesMarkdown(listOf("media/a.jpg", "media/b.mp4"))
            controller.inputValue.text shouldBe "a\n![image](media/a.jpg)\n![video](media/b.mp4)\nb"
        }

        test("updateInputValue auto continues list marker on newline and clears empty markers") {
            val controller = MemoEditorController()

            // Scenario 1: Unordered list item - non-empty -> auto continue
            controller.openForCreate("- Item A")
            controller.updateInputValue(TextFieldValue("- Item A\n", TextRange(9)))
            controller.inputValue.text shouldBe "- Item A\n- "
            controller.inputValue.selection shouldBe TextRange(11)

            // Scenario 2: Unordered list item - empty -> clear list marker
            controller.openForCreate("- ")
            controller.updateInputValue(TextFieldValue("- \n", TextRange(3)))
            controller.inputValue.text shouldBe "\n"
            controller.inputValue.selection shouldBe TextRange(1)

            // Scenario 3: Task list item - non-empty -> auto continue
            controller.openForCreate("  * [x] Task 1")
            controller.updateInputValue(TextFieldValue("  * [x] Task 1\n", TextRange(15)))
            controller.inputValue.text shouldBe "  * [x] Task 1\n  * [ ] "
            controller.inputValue.selection shouldBe TextRange(23)

            // Scenario 4: Ordered list item - non-empty -> auto continue and increment
            controller.openForCreate("9. Item 9")
            controller.updateInputValue(TextFieldValue("9. Item 9\n", TextRange(10)))
            controller.inputValue.text shouldBe "9. Item 9\n10. "
            controller.inputValue.selection shouldBe TextRange(14)

            // Scenario 5: Ordered list item - empty -> clear list marker
            controller.openForCreate("9. ")
            controller.updateInputValue(TextFieldValue("9. \n", TextRange(4)))
            controller.inputValue.text shouldBe "\n"
            controller.inputValue.selection shouldBe TextRange(1)
        }

        test("open for create edit append ensure visible and close update controller state") {
            val controller = MemoEditorController()
            val memo =
                Memo(
                    id = "memo-1",
                    timestamp = 10L,
                    content = "existing body",
                    rawContent = "- 10:00 existing body",
                    dateKey = "2026_03_26",
                )

            controller.openForCreate("draft")
            ((controller.isVisible)) shouldBe true
            (controller.editingMemo) shouldBe null
            (controller.inputValue.selection) shouldBe (TextRange(5))
            (controller.inputValue.text) shouldBe ("draft")

            controller.appendMarkdownBlock("- [ ] todo")
            controller.appendImageMarkdown("images/cover.jpg")
            (controller.inputValue.text) shouldBe ("draft\n- [ ] todo\n![image](images/cover.jpg)")

            controller.updateInputValue(TextFieldValue("manual", TextRange(2)))
            (controller.inputValue.text) shouldBe ("manual")
            (controller.inputValue.selection) shouldBe (TextRange(2))

            controller.openForEdit(memo.verifiedEditSession())
            (controller.editingMemo?.id) shouldBe (memo.id)
            (controller.inputValue.text) shouldBe ("existing body")
            (controller.inputValue.selection) shouldBe (TextRange(memo.content.length))

            controller.close()
            ((controller.isVisible)) shouldBe false
            (controller.editingMemo) shouldBe null
            (controller.inputValue.text) shouldBe ("")
        }

        test("append markdown uses single line when input is initially empty and ensureVisible reopens") {
            val controller = MemoEditorController()

            controller.openForCreate()
            controller.appendMarkdownBlock("```kotlin")
            controller.close()
            controller.ensureVisible()

            ((controller.isVisible)) shouldBe true
            (controller.inputValue.text) shouldBe ("")

            controller.openForCreate()
            controller.appendMarkdownBlock("```kotlin")
            (controller.inputValue.text) shouldBe ("```kotlin")
        }

        test("create session defaults to compact and expanded mode can collapse without losing draft") {
            val controller = MemoEditorController()

            controller.openForCreate("draft")

            (controller.mode) shouldBe (MemoEditorMode.Compact)
            (controller.inputValue.text) shouldBe ("draft")
            (controller.inputValue.selection) shouldBe (TextRange(5))

            controller.setExpanded(true)

            (controller.mode) shouldBe (MemoEditorMode.Expanded)
            (controller.inputValue.text) shouldBe ("draft")
            (controller.inputValue.selection) shouldBe (TextRange(5))

            controller.setExpanded(false)
            (controller.mode) shouldBe (MemoEditorMode.Compact)
            (controller.inputValue.text) shouldBe ("draft")
            (controller.inputValue.selection) shouldBe (TextRange(5))

            controller.setExpanded(false)
            (controller.mode) shouldBe (MemoEditorMode.Compact)

            controller.close()
            controller.openForCreate("fresh")

            (controller.mode) shouldBe (MemoEditorMode.Compact)
            (controller.inputValue.text) shouldBe ("fresh")
        }

        test("backfill timestamp is stored only for create sessions and resets with session boundaries") {
            val controller = MemoEditorController()
            val timestampMillis = 1_777_777_777_123L
            val memo =
                Memo(
                    id = "memo-edit",
                    timestamp = 10L,
                    content = "existing body",
                    rawContent = "- 10:00 existing body",
                    dateKey = "2026_03_26",
                )

            controller.openForCreate("draft")
            controller.backfillSelection.setTimestampForCreate(timestampMillis, isEditingExistingMemo = false)

            (controller.backfillSelection.timestampMillis) shouldBe (timestampMillis)
            (controller.backfillSelection.timestampMillisForCreateSubmit(false)) shouldBe (timestampMillis)

            controller.openForEdit(memo.verifiedEditSession())

            (controller.backfillSelection.timestampMillis) shouldBe null
            (controller.backfillSelection.timestampMillisForCreateSubmit(true)) shouldBe null

            controller.openForCreate("fresh")
            (controller.backfillSelection.timestampMillis) shouldBe null

            controller.backfillSelection.setTimestampForCreate(timestampMillis, isEditingExistingMemo = false)
            controller.close()

            (controller.backfillSelection.timestampMillis) shouldBe null
        }

        test("backfill selection can be cancelled from badge without losing the create draft") {
            val controller = MemoEditorController()
            val timestampMillis = 1_777_777_777_123L

            controller.openForCreate("draft")
            controller.backfillSelection.setTimestampForCreate(timestampMillis, isEditingExistingMemo = false)

            controller.cancelBackfillSelection()

            ((controller.isVisible)) shouldBe true
            (controller.editingMemo) shouldBe null
            (controller.inputValue.text) shouldBe ("draft")
            (controller.backfillSelection.timestampMillis) shouldBe null
            (controller.backfillSelection.timestampMillisForCreateSubmit(false)) shouldBe null
        }

        test("submitting refuses dismiss and only a matching commit closes the editor") {
            val controller = MemoEditorController()
            controller.openForCreate("keep this draft")

            val first = checkNotNull(controller.submission.begin())

            controller.close() shouldBe false
            controller.isVisible shouldBe true
            controller.inputValue.text shouldBe "keep this draft"
            controller.submission.status shouldBe MemoEditorSubmissionStatus.Submitting

            controller.submission.fail(first)
            controller.submission.status shouldBe MemoEditorSubmissionStatus.Failed
            controller.isVisible shouldBe true
            controller.inputValue.text shouldBe "keep this draft"

            val retry = checkNotNull(controller.submission.begin())
            controller.submission.commit(first)
            controller.isVisible shouldBe true
            controller.submission.commit(retry)

            controller.isVisible shouldBe false
            controller.inputValue.text shouldBe ""
            controller.submission.status shouldBe MemoEditorSubmissionStatus.Idle
        }

        test(
            "given closed editor and empty draft when receiving external text then opens with text and requests focus",
        ) {
            val controller = MemoEditorController()
            val initialFocusToken = controller.focusRequestToken

            controller.receiveExternalText(text = "selected snippet", createDraftText = "")

            controller.isVisible shouldBe true
            controller.editingMemo shouldBe null
            controller.inputValue.text shouldBe "selected snippet"
            controller.inputValue.selection shouldBe TextRange("selected snippet".length)
            controller.focusRequestToken shouldBe initialFocusToken + 1L
        }

        test(
            "given closed editor and unsaved draft when receiving external text then preserves draft and appends text",
        ) {
            val controller = MemoEditorController()
            val initialFocusToken = controller.focusRequestToken

            controller.receiveExternalText(text = "selected snippet", createDraftText = "unsaved draft")

            controller.isVisible shouldBe true
            controller.editingMemo shouldBe null
            controller.inputValue.text shouldBe "unsaved draft\nselected snippet"
            controller.inputValue.selection shouldBe TextRange("unsaved draft\nselected snippet".length)
            controller.focusRequestToken shouldBe initialFocusToken + 1L
        }

        test("given open create editor with cursor in middle when receiving external text then inserts at cursor") {
            val controller = MemoEditorController()
            controller.openForCreate("Hello World")
            controller.updateInputValue(TextFieldValue("Hello World", TextRange(5)))
            val tokenBeforeReceive = controller.focusRequestToken

            controller.receiveExternalText(text = "inserted", createDraftText = "stale")

            controller.isVisible shouldBe true
            controller.inputValue.text shouldBe "Hello\ninserted\n World"
            controller.focusRequestToken shouldBe tokenBeforeReceive + 1L
        }

        test("given open edit session when receiving external text then keeps editing memo and inserts text") {
            val controller = MemoEditorController()
            val memo =
                Memo(
                    id = "memo-edit-1",
                    timestamp = 10L,
                    content = "existing memo",
                    rawContent = "- 10:00 existing memo",
                    dateKey = "2026_03_26",
                )
            controller.openForEdit(memo.verifiedEditSession())
            val tokenBeforeReceive = controller.focusRequestToken

            controller.receiveExternalText(text = "quote", createDraftText = "")

            controller.isVisible shouldBe true
            controller.editingMemo?.id shouldBe memo.id
            controller.inputValue.text shouldBe "existing memo\nquote"
            controller.focusRequestToken shouldBe tokenBeforeReceive + 1L
        }

        test("given open editor in preview mode when receiving external text then switches to edit and appends text") {
            val controller = MemoEditorController()
            controller.openForCreate("initial")
            controller.setExpanded(true)
            controller.updateDisplayMode(InputEditorDisplayMode.Preview)
            val tokenBeforeReceive = controller.focusRequestToken

            controller.receiveExternalText(text = "from preview", createDraftText = "")

            controller.isVisible shouldBe true
            controller.displayMode shouldBe InputEditorDisplayMode.Edit
            controller.inputValue.text shouldBe "initial\nfrom preview"
            controller.focusRequestToken shouldBe tokenBeforeReceive + 1L
        }

        test("given closed editor and unsaved draft when receiving two external texts then appends both in order") {
            val controller = MemoEditorController()

            controller.receiveExternalText(text = "first", createDraftText = "draft")
            controller.receiveExternalText(text = "second", createDraftText = "draft")

            controller.isVisible shouldBe true
            controller.inputValue.text shouldBe "draft\nfirst\nsecond"
        }
    }
}
