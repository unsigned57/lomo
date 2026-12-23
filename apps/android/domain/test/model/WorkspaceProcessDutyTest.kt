package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe

class WorkspaceProcessDutyTest : DomainFunSpec() {
    init {
        test("given the default process when duty is asked then it owns the native engine") {
            WorkspaceProcessDuty.ownsNativeEngine(
                packageName = "com.lomo.app",
                processName = "com.lomo.app",
            ) shouldBe true
        }

        test("given a widget process when duty is asked then it does not own the native engine") {
            WorkspaceProcessDuty.ownsNativeEngine(
                packageName = "com.lomo.app",
                processName = "com.lomo.app:widget",
            ) shouldBe false
        }

        test("given an empty process name when duty is asked then ownership is denied") {
            WorkspaceProcessDuty.ownsNativeEngine(
                packageName = "com.lomo.app",
                processName = "",
            ) shouldBe false
        }
    }
}
