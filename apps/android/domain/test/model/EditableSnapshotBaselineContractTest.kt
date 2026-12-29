package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.assertions.throwables.shouldThrow

class EditableSnapshotBaselineContractTest : DomainFunSpec() {
    private fun previewMemo(): Memo = Memo(
        id = "memo-1",
        timestamp = 1_700_000_000_000L,
        content = "truncated preview body…",
        rawContent = "truncated preview body…",
        dateKey = "2026_09_09",
        contentRevision = 7L,
        fileFingerprint = "fp-real-file",
        contentKind = MemoContentKind.Preview,
    )

    init {
        test("a genuine Preview memo is rejected as an edit baseline") {
            shouldThrow<IllegalArgumentException> {
                EditableMemoSnapshot.fromFullSnapshot(previewMemo())
            }
        }

        test("copying a Preview as Full cannot forge an editable baseline") {
            val forged = previewMemo().copy(contentKind = MemoContentKind.Full)

            shouldThrow<IllegalArgumentException> {
                EditableMemoSnapshot.fromFullSnapshot(forged)
            }
        }
    }
}
