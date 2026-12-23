package com.lomo.app.util

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class MarkdownCleanupFormatterTest : AppFunSpec() {
    init {
        test("collapseSpacing compacts spaces and blank lines") {
            val input = "  a   b\n\n\nc  "
            (MarkdownCleanupFormatter.collapseSpacing(input)) shouldBe ("a b\n\nc")
            (MarkdownCleanupFormatter.collapseSpacing(input, trim = false)) shouldBe (" a b\n\nc ")
        }
    }
}
