package com.lomo.ui.component.input

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class InputSheetOwnerSubmissionProjectionTest : UiComponentsFunSpec() {
    init {
        test("owner failure releases a lock whose acknowledgement never returned and restores the sheet") {
            val session =
                InputSheetSessionState(initialInputText = "draft").apply {
                    isSubmitting = true
                    pendingSubmissionTriggerText = "draft"
                    submissionLockSourceText = "draft"
                    isDismissing = true
                    isSheetVisible = false
                }

            applyInputSheetOwnerSubmission(session, InputSheetOwnerSubmission.Rejected)

            session.isSubmitting shouldBe false
            session.isDismissing shouldBe false
            session.isSheetVisible shouldBe true
        }

        test("owner commit releases the lock and keeps the sheet withdrawn") {
            val session =
                InputSheetSessionState(initialInputText = "draft").apply {
                    isSubmitting = true
                    isDismissing = true
                    isSheetVisible = false
                }

            applyInputSheetOwnerSubmission(session, InputSheetOwnerSubmission.Resolved)

            session.isSubmitting shouldBe false
            session.isSheetVisible shouldBe false
        }

        test("a pending owner submission keeps the lock") {
            val session =
                InputSheetSessionState(initialInputText = "draft").apply {
                    isSubmitting = true
                    isSheetVisible = false
                }

            applyInputSheetOwnerSubmission(session, InputSheetOwnerSubmission.Pending)

            session.isSubmitting shouldBe true
            session.isSheetVisible shouldBe false
        }

        test("a terminal owner state never revives a sheet that holds no submission") {
            val session =
                InputSheetSessionState(initialInputText = "draft").apply {
                    isSheetVisible = false
                    isDismissing = true
                }

            applyInputSheetOwnerSubmission(session, InputSheetOwnerSubmission.Rejected)

            session.isSubmitting shouldBe false
            session.isSheetVisible shouldBe false
            session.isDismissing shouldBe true
        }
    }
}
