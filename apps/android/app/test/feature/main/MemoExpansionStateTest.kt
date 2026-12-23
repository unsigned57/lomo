package com.lomo.app.feature.main

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.Memo
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.persistentListOf
import java.time.LocalDate
import java.time.ZoneId

class MemoExpansionStateTest : AppFunSpec() {
    init {
        test("row that requires the affordance keeps it even when the Full model reports none") {
            val model = memoUiModel(shouldShowExpand = false)

            val presented = expandedRowCardModel(uiModel = model, affordanceRequired = true)

            presented.shouldShowExpand shouldBe true
            presented.memo.id shouldBe model.memo.id
        }

        test("row without an affordance requirement presents the model's own verdict untouched") {
            val model = memoUiModel(shouldShowExpand = false)

            val presented = expandedRowCardModel(uiModel = model, affordanceRequired = false)

            presented.shouldShowExpand shouldBe false
            presented shouldBe model
        }

        test("affordant model is not copied when the row requires it") {
            val model = memoUiModel(shouldShowExpand = true)

            val presented = expandedRowCardModel(uiModel = model, affordanceRequired = true)

            presented shouldBe model
        }

        // A collapsed row must present the preview model even while the coordinator keeps the
        // Expanded snapshot cached — otherwise the clipped preview leaks the full body.
        test("collapsed row presents the preview model while an Expanded snapshot stays cached") {
            val preview = memoUiModel(shouldShowExpand = true)
            val full = memoUiModel(shouldShowExpand = false)

            val presented =
                expandedRowSourceModel(
                    previewModel = preview,
                    expandEntry = MemoExpandEntry.Expanded(model = full),
                    expandRequested = false,
                )

            presented shouldBe preview
        }

        test("actively expanded row presents the cached Full snapshot") {
            val preview = memoUiModel(shouldShowExpand = true)
            val full = memoUiModel(shouldShowExpand = false)

            val presented =
                expandedRowSourceModel(
                    previewModel = preview,
                    expandEntry = MemoExpandEntry.Expanded(model = full),
                    expandRequested = true,
                )

            presented shouldBe full
        }

        test("requested row without a published snapshot still presents the preview model") {
            val preview = memoUiModel(shouldShowExpand = true)

            val presented =
                expandedRowSourceModel(
                    previewModel = preview,
                    expandEntry = MemoExpandEntry.Loading,
                    expandRequested = true,
                )

            presented shouldBe preview
        }

        test("actively expanded row reflects live unpin and pending metadata from preview model") {
            val preview =
                memoUiModel(
                    shouldShowExpand = true,
                    content = "preview body",
                    contentKind = com.lomo.domain.model.MemoContentKind.Preview,
                    isPinned = false,
                    isPending = true,
                )
            val full =
                memoUiModel(
                    shouldShowExpand = false,
                    content = "full body",
                    contentKind = com.lomo.domain.model.MemoContentKind.Full,
                    isPinned = true,
                    isPending = false,
                )

            val presented =
                expandedRowSourceModel(
                    previewModel = preview,
                    expandEntry = MemoExpandEntry.Expanded(model = full),
                    expandRequested = true,
                )

            presented.memo.content shouldBe "full body"
            presented.memo.contentKind shouldBe com.lomo.domain.model.MemoContentKind.Full
            presented.memo.isPinned shouldBe false
            presented.memo.isPending shouldBe true
        }

        test("actively expanded row reflects live pin metadata when pinned while expanded") {
            val preview =
                memoUiModel(
                    shouldShowExpand = true,
                    content = "preview body",
                    contentKind = com.lomo.domain.model.MemoContentKind.Preview,
                    isPinned = true,
                )
            val full =
                memoUiModel(
                    shouldShowExpand = false,
                    content = "full body",
                    contentKind = com.lomo.domain.model.MemoContentKind.Full,
                    isPinned = false,
                )

            val presented =
                expandedRowSourceModel(
                    previewModel = preview,
                    expandEntry = MemoExpandEntry.Expanded(model = full),
                    expandRequested = true,
                )

            presented.memo.content shouldBe "full body"
            presented.memo.isPinned shouldBe true
        }

        test("refreshing expanded row reflects live unpin metadata while keeping previous full body") {
            val preview =
                memoUiModel(
                    shouldShowExpand = true,
                    content = "new preview",
                    contentKind = com.lomo.domain.model.MemoContentKind.Preview,
                    isPinned = false,
                )
            val previous =
                memoUiModel(
                    shouldShowExpand = false,
                    content = "old full body",
                    contentKind = com.lomo.domain.model.MemoContentKind.Full,
                    isPinned = true,
                )

            val presented =
                expandedRowSourceModel(
                    previewModel = preview,
                    expandEntry = MemoExpandEntry.Refreshing(previous = previous),
                    expandRequested = true,
                )

            presented.memo.content shouldBe "old full body"
            presented.memo.isPinned shouldBe false
        }
    }

    private fun memoUiModel(
        shouldShowExpand: Boolean,
        content: String = "full body",
        contentKind: com.lomo.domain.model.MemoContentKind = com.lomo.domain.model.MemoContentKind.Full,
        isPinned: Boolean = false,
        isPending: Boolean = false,
    ): MemoUiModel = MemoUiModel(
        memo =
        Memo(
            id = "memo-1",
            timestamp =
            LocalDate.of(2026, 4, 10)
                .atStartOfDay(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli(),
            content = content,
            rawContent = content,
            dateKey = "2026_04_10",
            localDate = LocalDate.of(2026, 4, 10),
            isPinned = isPinned,
            isPending = isPending,
            contentKind = contentKind,
        ),
        processedContent = content,
        renderDocument = com.lomo.app.testing.fakes.emptyRenderDocument(),
        tags = persistentListOf(),
        shouldShowExpand = shouldShowExpand,
    )
}
