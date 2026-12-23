package com.lomo.ui.component.markdown

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MarkdownImagePagerIndicatorStateTest : UiComponentsFunSpec() {
    init {
        test("current page changes update the active indicator page") {
            resolveMarkdownImagePagerIndicatorState(
                currentPage = 2,
                pageCount = 4,
            ) shouldBe MarkdownImagePagerIndicatorState(currentPage = 2, pageCount = 4)
        }

        test("current page clamps when the image count shrinks") {
            resolveMarkdownImagePagerIndicatorState(
                currentPage = 5,
                pageCount = 3,
            ) shouldBe MarkdownImagePagerIndicatorState(currentPage = 2, pageCount = 3)
        }

        test("empty image pager has no renderable indicator state") {
            resolveMarkdownImagePagerIndicatorState(
                currentPage = 0,
                pageCount = 0,
            ) shouldBe null
        }
    }
}
