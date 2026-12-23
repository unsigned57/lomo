package com.lomo.app.feature.main

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.Recurrence
import com.lomo.domain.model.ReminderMarker
import com.lomo.domain.model.ReminderReference
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import io.kotest.matchers.shouldBe
import java.time.LocalDateTime

class MainReminderClickActionTest : AppFunSpec() {
    init {
        test("given memo reminder when main list dispatches click then mark-done receives memo id and raw token") {
            val recorder = RecordingReminderDoneSink()
            val action =
                createMainReminderDoneClickAction(
                    memoId = "memo-42",
                    onReminderDone = recorder::markDone,
                )
            val token = "@2026-05-22-17:51x5i15rw"
            action(
                ReminderMarker(
                    dueAtLocal = "2026-05-22-17:51",
                    dueAt = LocalDateTime.of(2026, 5, 22, 17, 51),
                    repeatCount = 5,
                    firedCount = 0,
                    done = false,
                    intervalMinutes = 15,
                    recurrence = Recurrence.WEEKLY,
                    reference =
                    ReminderReference(
                        opaqueId = "rem-1",
                        revision = "1",
                        memoIdentity = "memo-42",
                        sourceSpan = MarkdownSourceSpan(6u, 27u),
                        tokenFingerprint = "fp",
                    ),
                    token = token,
                ),
            )
            // Production action marks done by opaque reminder reference id from owner IR.
            recorder.memoId shouldBe "memo-42"
            recorder.tokenRaw shouldBe "rem-1"
            recorder.callCount shouldBe 1
        }
    }

    private class RecordingReminderDoneSink {
        var memoId: String? = null
            private set
        var tokenRaw: String? = null
            private set
        var callCount: Int = 0
            private set

        fun markDone(memoId: String, tokenRaw: String) {
            this.memoId = memoId
            this.tokenRaw = tokenRaw
            callCount++
        }
    }
}
