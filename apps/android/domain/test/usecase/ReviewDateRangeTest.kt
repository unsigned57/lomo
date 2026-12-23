package com.lomo.domain.usecase

import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class ReviewDateRangeTest : DomainFunSpec() {
    init {
        test("given only a start date when building a filter then the end remains open") {
            val date = LocalDate.of(2026, 1, 1)
            val range = MemoQuerySpec.fromFilter(filter = MemoListFilter(startDate = date)).filter
            range.startDate shouldBe date
            range.endDate shouldBe null
        }
        test("given only an end date when building a filter then the start remains open") {
            val date = LocalDate.of(2026, 1, 31)
            val range = MemoQuerySpec.fromFilter(filter = MemoListFilter(endDate = date)).filter
            range.startDate shouldBe null
            range.endDate shouldBe date
        }
    }
}
