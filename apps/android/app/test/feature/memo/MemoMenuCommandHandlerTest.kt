package com.lomo.app.feature.memo

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.Memo
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.persistentListOf
import java.time.LocalDate

class MemoMenuCommandHandlerTest : AppFunSpec() {
    private val shares = mutableListOf<MemoMenuShareCardRequest>()
    private val sent = mutableListOf<Pair<String, Long>>()
    private val pinned = mutableMapOf<String, Boolean>()
    private val edited = mutableListOf<String>()
    private val deleted = mutableListOf<Pair<String, String?>>()
    private val copied = mutableListOf<Pair<String, String>>()
    private val texts = mutableListOf<String>()
    private val history = mutableListOf<String>()

    init {
        test("the share card honors preferences, original metadata and the resolved image location") {
            val selection = memoMenuSelection(memo(false), listOf("content://selected/a.png"))
            menu().shareCard(selection)
            shares.single() shouldBe MemoMenuShareCardRequest(
                content = "body",
                createdAtText = "2026_05_25 09:30:00",
                timestamp = 1234L,
                tags = listOf("daily"),
                resolvedImagePaths = listOf("content://selected/a.png"),
                showTime = true,
                showSignature = false,
                signatureText = "sig",
            )
        }

        test("sharing as text and sending over LAN carry the selected note") {
            val selection = memoMenuSelection(memo(false))
            val menu = menu()
            menu.shareText(selection)
            menu.lanShare(selection)
            texts shouldBe listOf("body")
            sent shouldBe listOf("body" to 1234L)
        }

        test("edit, delete, copy and history operate on the selected note and preserve its list anchor") {
            val selection = memoMenuSelection(memo(false), anchoredAfterKey = "previous-row")
            val menu = menu()
            menu.edit(selection)
            menu.delete(selection)
            menu.copy(selection, "Memo")
            menu.versionHistory(selection)
            edited shouldBe listOf("memo-1")
            deleted shouldBe listOf("memo-1" to "previous-row")
            copied shouldBe listOf("memo-1" to "Memo")
            history shouldBe listOf("memo-1")
        }

        test("main list offers pin, quote and history and can both pin and unpin") {
            val menu = menu()
            val actions = memoMenuActionLayout(menu)
            actions.map { it.id } shouldBe listOf(
                MemoActionId.EDIT,
                MemoActionId.COPY,
                MemoActionId.PIN,
                MemoActionId.SHARE_MENU,
                MemoActionId.QUOTE,
                MemoActionId.HISTORY,
                MemoActionId.DELETE,
            )
            actions.single { it.id == MemoActionId.SHARE_MENU }.subSlots shouldBe
                listOf(MemoActionId.SHARE_IMAGE, MemoActionId.SHARE_TEXT, MemoActionId.LAN_SHARE)
            menu.runContextAction(memoMenuSelection(memo(false)))
            pinned["memo-1"] shouldBe true
            menu.runContextAction(memoMenuSelection(memo(true)))
            pinned["memo-1"] shouldBe false
        }

        test("a collection can jump back to the selected note without pinning or exposing unavailable actions") {
            var target: String? = null
            var visibleOnMain: String? = null
            val jump = MemoMenuContextAction.Jump({ target = it }, { visibleOnMain = target })
            val menu = menu(jump, extras = false)
            val actions = memoMenuActionLayout(menu)
            actions.map { it.id } shouldBe listOf(
                MemoActionId.EDIT,
                MemoActionId.COPY,
                MemoActionId.JUMP,
                MemoActionId.SHARE_MENU,
                MemoActionId.DELETE,
            )
            actions.single { it.id == MemoActionId.SHARE_MENU }.subSlots shouldBe
                listOf(MemoActionId.SHARE_IMAGE, MemoActionId.SHARE_TEXT)
            menu.runContextAction(memoMenuSelection(memo(true)))
            visibleOnMain shouldBe "memo-1"
            pinned shouldBe emptyMap()
        }
    }

    private fun menu(
        context: MemoMenuContextAction = MemoMenuContextAction.TogglePin { memo, value -> pinned[memo.id] = value },
        extras: Boolean = true,
    ) = MemoMenuCommandHandler(
        presentationState = MemoMenuPresentationState(true, false, "sig"),
        onEditMemo = edited::add,
        onDeleteMemo = { memo, anchor -> deleted += memo.id to anchor },
        onCopyMemo = { selection, label -> copied += selection.memo.id to label },
        onShareCard = shares::add,
        onShareText = texts::add,
        onLanShare = if (extras) ({ content, timestamp -> sent += content to timestamp }) else null,
        onVersionHistory = if (extras) ({ selection -> history += selection.memo.id }) else null,
        onQuote = if (extras) ({ _, _ -> }) else null,
        contextAction = context,
    )

    private fun memo(isPinned: Boolean): Memo = Memo(
        id = "memo-1",
        timestamp = 1234L,
        content = "body",
        rawContent = "body",
        dateKey = "2026_05_25",
        timePart = "09:30:00",
        localDate = LocalDate.of(2026, 5, 25),
        tags = persistentListOf("daily"),
        imageUrls = listOf("images/a.png"),
        isPinned = isPinned,
    )
}
