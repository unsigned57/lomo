package com.lomo.ui.text

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MemoTextSelectionBlockOrderTest : UiComponentsFunSpec() {
    init {
        test("blocks sort by Y position regardless of registration order") {
            val ordered =
                resolveMemoBlockOrderByY(
                    registrationOrder = listOf<Any>("third", "first", "second"),
                    yByKey = mapOf<Any, Float>("first" to 0f, "second" to 100f, "third" to 200f),
                )

            ordered shouldBe listOf<Any>("first", "second", "third")
        }

        test("blocks with the same Y retain their registration order (stable sort)") {
            val ordered =
                resolveMemoBlockOrderByY(
                    registrationOrder = listOf<Any>("a", "b", "c"),
                    yByKey = mapOf<Any, Float>("a" to 10f, "b" to 10f, "c" to 10f),
                )

            ordered shouldBe listOf<Any>("a", "b", "c")
        }

        test("blocks missing a Y measurement fall back to their registration index after measured blocks") {
            val ordered =
                resolveMemoBlockOrderByY(
                    registrationOrder = listOf<Any>("measured-late", "unmeasured", "measured-early"),
                    yByKey = mapOf<Any, Float>("measured-early" to 0f, "measured-late" to 200f),
                )

            ordered shouldBe listOf<Any>("measured-early", "measured-late", "unmeasured")
        }

        test("an empty registration produces an empty order") {
            val ordered =
                resolveMemoBlockOrderByY(
                    registrationOrder = emptyList(),
                    yByKey = emptyMap(),
                )

            ordered shouldBe emptyList<Any>()
        }
    }
}
