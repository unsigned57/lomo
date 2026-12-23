package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class EngineCommandFailureTest : DomainFunSpec() {
    init {
        test("given a rust rejection when carried as an exception then the message names code and diagnostic") {
            val failure =
                EngineCommandFailure(
                    category = EngineFailureCategory.CONFLICT,
                    code = "stale_snapshot",
                    retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                    operationId = "op-1",
                    jobId = null,
                    diagnostic = "Memo projection changed before the workspace mutation began",
                )

            val exception = EngineCommandFailureException(failure)

            exception.failure shouldBe failure
            val message = exception.message.orEmpty()
            message.shouldContain("stale_snapshot")
            message.shouldContain("Memo projection changed before the workspace mutation began")
        }

        test("given a rejection without a diagnostic when carried as an exception then the code still surfaces") {
            val exception =
                EngineCommandFailureException(
                    EngineCommandFailure(
                        category = EngineFailureCategory.INTERNAL,
                        code = "trash_marker_missing",
                        retryDisposition = EngineRetryDisposition.NEVER,
                        operationId = null,
                        jobId = null,
                        diagnostic = "",
                    ),
                )

            exception.message.orEmpty().shouldContain("trash_marker_missing")
        }

        test("given a blank code when a failure is constructed then it is rejected") {
            shouldThrow<IllegalArgumentException> {
                EngineCommandFailure(
                    category = EngineFailureCategory.VALIDATION,
                    code = "  ",
                    retryDisposition = EngineRetryDisposition.NEVER,
                    operationId = null,
                    jobId = null,
                    diagnostic = "anything",
                )
            }
        }

        test("given each stable wire token when parsed then it round-trips") {
            EngineFailureCategory.entries.forEach { category ->
                EngineFailureCategory.fromWireOrNull(category.wireValue) shouldBe category
            }
            EngineRetryDisposition.entries.forEach { disposition ->
                EngineRetryDisposition.fromWireOrNull(disposition.wireValue) shouldBe disposition
            }
            EngineFailureCategory.fromWireOrNull("corruption") shouldBe EngineFailureCategory.CORRUPTION
            EngineRetryDisposition.fromWireOrNull("after_user_action") shouldBe
                EngineRetryDisposition.AFTER_USER_ACTION
        }

        test("given an unrecognized wire token when parsed leniently then the result is null") {
            EngineFailureCategory.fromWireOrNull("teapot").shouldBeNull()
            EngineRetryDisposition.fromWireOrNull("maybe").shouldBeNull()
        }
    }
}
