package com.lomo.ui.component.markdown

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.floats.shouldBeExactly

class MarkdownImageLayoutPolicyTest : UiComponentsFunSpec() {
    init {
        test("missing ratios resolve to stable fallback ratio") {
            resolveMarkdownImageLayoutRatio(
                cachedRatio = null,
                freshRatio = null,
            ).shouldBeExactly(DEFAULT_MARKDOWN_IMAGE_LAYOUT_RATIO)
        }

        test("cached ratio wins while image reloads") {
            resolveMarkdownImageLayoutRatio(
                cachedRatio = 1.5f,
                freshRatio = null,
            ).shouldBeExactly(1.5f)
        }

        test("fresh ratio wins over cached ratio after decode") {
            resolveMarkdownImageLayoutRatio(
                cachedRatio = 1.5f,
                freshRatio = 0.75f,
            ).shouldBeExactly(0.75f)
        }

        test("invalid ratios fall back to stable ratio") {
            resolveMarkdownImageLayoutRatio(
                cachedRatio = Float.NaN,
                freshRatio = Float.POSITIVE_INFINITY,
            ).shouldBeExactly(DEFAULT_MARKDOWN_IMAGE_LAYOUT_RATIO)
        }
    }
}
