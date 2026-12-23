package com.lomo.app.feature.trash

import com.lomo.ui.component.common.LomoListExitPhase
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class TrashContentStateTest :
    FunSpec({
        test("given no source rows and a hidden retained exit then trash is empty") {
            trashIsEmpty(0, listOf(LomoListExitPhase.Hidden)) shouldBe true
        }
        test("given a visible exit or source row then trash still has visible content") {
            trashIsEmpty(0, listOf(LomoListExitPhase.Exiting)) shouldBe false
            trashIsEmpty(0, listOf(null)) shouldBe false
            trashIsEmpty(1, listOf(LomoListExitPhase.Hidden)) shouldBe false
        }
        test("given no rows or retained exits then trash is empty") {
            trashIsEmpty(0, emptyList()) shouldBe true
        }
    })
