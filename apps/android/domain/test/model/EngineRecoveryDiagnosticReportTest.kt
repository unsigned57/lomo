package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class EngineRecoveryDiagnosticReportTest : DomainFunSpec() {
    init {
        test("given sensitive native diagnostic when report is built then only typed facts are exported") {
            val recovery =
                EngineReadiness.ReadOnlyRecovery(
                    category = EngineFailureCategory.CORRUPTION,
                    code = "journal_checksum_mismatch",
                    retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                    diagnostic =
                    "secret=remote-password body=private memo token=capability-123 " +
                        "path=/storage/emulated/0/Notes",
                )

            val report = recovery.toDiagnosticReport(RecoveryWorkspaceKind.SAF)

            report.schemaVersion shouldBe 1
            report.fileName shouldBe "lomo-recovery-diagnostic-v1.txt"
            report.content shouldContain "category=corruption"
            report.content shouldContain "code=journal_checksum_mismatch"
            report.content shouldContain "retry=after_user_action"
            report.content shouldContain "workspace_kind=saf"
            report.content shouldNotContain "remote-password"
            report.content shouldNotContain "private memo"
            report.content shouldNotContain "capability-123"
            report.content shouldNotContain "/storage/emulated"
            report.content.encodeToByteArray().size shouldBeLessThanOrEqual 4096
        }

        test("given an ambiguous error code when report is built then export fails closed") {
            val recovery =
                EngineReadiness.ReadOnlyRecovery(
                    category = EngineFailureCategory.INTERNAL,
                    code = "bad\nworkspace_path=/secret",
                    retryDisposition = EngineRetryDisposition.NEVER,
                    diagnostic = "not exported",
                )

            shouldThrow<IllegalArgumentException> {
                recovery.toDiagnosticReport(RecoveryWorkspaceKind.DIRECT)
            }
        }
    }
}
