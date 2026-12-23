package com.lomo.ui.component.dialog

import com.lomo.domain.model.SimpleLineDiff
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ConflictTextDiffPresentationTest : UiComponentsFunSpec() {
    init {
        test("given computed diff has hunks when presentation resolved then diff hunks are retained") {
            val hunk =
                SimpleLineDiff.DiffHunk(
                    lines =
                    listOf(
                        SimpleLineDiff.DiffLine(
                            op = SimpleLineDiff.DiffOp.INSERT,
                            text = "remote",
                            newLineNumber = 1,
                        ),
                    ),
                )

            val presentation =
                resolveConflictTextDiffPresentation(SimpleLineDiff.DiffResult.Computed(listOf(hunk)))

            presentation.shouldBeInstanceOf<ConflictTextDiffPresentation.Diff>().hunks shouldBe listOf(hunk)
        }

        test("given computed diff has no hunks when presentation resolved then empty state is returned") {
            val presentation =
                resolveConflictTextDiffPresentation(SimpleLineDiff.DiffResult.Computed(emptyList()))

            presentation shouldBe ConflictTextDiffPresentation.NoTextDiffs
        }

        test("given domain diff is too large when presentation resolved then too large state is returned") {
            val presentation =
                resolveConflictTextDiffPresentation(
                    SimpleLineDiff.DiffResult.TooLarge(
                        oldLineCount = 501,
                        newLineCount = 501,
                        maxComparedCells = 250_000,
                    ),
                )

            presentation shouldBe ConflictTextDiffPresentation.TooLarge
        }

        test("given too large fallback when resources inspected then each supported locale has text") {
            assertSoftly {
                conflictStringResource(
                    localeDirectory = "values",
                    name = "sync_conflict_text_diff_too_large",
                ) shouldBe "Text diff is too large to display."
                conflictStringResource(
                    localeDirectory = "values-zh-rCN",
                    name = "sync_conflict_text_diff_too_large",
                ) shouldBe "\u6587\u672c\u5dee\u5f02\u8fc7\u5927\uff0c\u65e0\u6cd5\u663e\u793a\u3002"
            }
        }
    }

    private fun conflictStringResource(localeDirectory: String, name: String): String {
        val file =
            listOf(
                File("ui-components/composeResources/$localeDirectory/strings.xml"),
                File("composeResources/$localeDirectory/strings.xml"),
            ).first(File::isFile)
        val document =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(file)
        val strings = document.getElementsByTagName("string")
        return (0 until strings.length)
            .asSequence()
            .map { index -> strings.item(index) }
            .first { node -> node.attributes.getNamedItem("name")?.nodeValue == name }
            .textContent
    }
}
