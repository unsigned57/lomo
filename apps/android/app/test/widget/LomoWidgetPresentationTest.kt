package com.lomo.app.widget

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.Memo
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class LomoWidgetPresentationTest : AppFunSpec() {
    init {
        test("given memo and explicit now when presentation resolved then row carries the supplied now") {
            val memo =
                Memo(
                    id = "memo-1",
                    timestamp = 1_000L,
                    content = "plain memo",
                    rawContent = "plain memo",
                    dateKey = "2026-05-23",
                )

            val presentation =
                resolveWidgetMemoItemPresentation(
                    memo = memo,
                    nowMillis = 5_000L,
                )

            presentation shouldBe
                WidgetMemoItemPresentation(
                    id = "memo-1",
                    timestampMillis = 1_000L,
                    nowMillis = 5_000L,
                    previewText = "plain memo",
                )
        }

        test("given long memo content when presentation resolved then preview is truncated") {
            val content = "a".repeat(101)
            val memo =
                Memo(
                    id = "memo-1",
                    timestamp = 1_000L,
                    content = content,
                    rawContent = content,
                    dateKey = "2026-05-23",
                )

            val presentation =
                resolveWidgetMemoItemPresentation(
                    memo = memo,
                    nowMillis = 5_000L,
                )

            presentation.previewText shouldBe "${"a".repeat(100)}..."
        }

        test("given projected plain-text content when presentation resolved then the host never re-renders markdown") {
            val memo =
                Memo(
                    id = "memo-1",
                    timestamp = 1_000L,
                    content = "# heading stays literal",
                    rawContent = "# heading stays literal",
                    dateKey = "2026-05-23",
                )

            val presentation =
                resolveWidgetMemoItemPresentation(
                    memo = memo,
                    nowMillis = 5_000L,
                )

            presentation.previewText shouldBe "# heading stays literal"
        }

        test("given list keys when stableWidgetListItemId resolves then IDs are positive, stable, and unique") {
            val first = stableWidgetListItemId("memo-1")
            val repeat = stableWidgetListItemId("memo-1")
            val second = stableWidgetListItemId("memo-2")

            first shouldBe repeat
            first shouldNotBe second
            first shouldBeGreaterThanOrEqualTo 0L
            second shouldBeGreaterThanOrEqualTo 0L
        }
    }
}
