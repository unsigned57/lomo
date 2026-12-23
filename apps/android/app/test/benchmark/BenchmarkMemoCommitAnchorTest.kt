package com.lomo.app.benchmark

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class BenchmarkMemoCommitAnchorTest :
    FunSpec({
        val committedCard = Regex("^benchmark_memo_card_.+$")

        test("given a pending create when awaiting a committed card then it cannot acknowledge the write") {
            committedCard.matches(BenchmarkAnchorContract.memoCard("memo-1", isPending = true)) shouldBe false
        }

        test("given a committed create when awaiting its card then it acknowledges the write") {
            committedCard.matches(BenchmarkAnchorContract.memoCard("memo-1", isPending = false)) shouldBe true
        }
    })
