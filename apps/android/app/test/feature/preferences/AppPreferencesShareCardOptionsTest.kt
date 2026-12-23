package com.lomo.app.feature.preferences

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.app.testing.fakes.FakeCustomFontStore
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class AppPreferencesShareCardOptionsTest : AppFunSpec() {
    private val appConfigRepository = FakeAppConfigRepository()

    init {
        test("observeAppPreferences includes share card signature text") {
            runTest {
                appConfigRepository.setShareCardSignatureText("Unsigned57")

                val state = appConfigRepository.observeAppPreferences(
                    com.lomo.app.testing.fakes.testCustomFontHost(FakeCustomFontStore()),
                ).first()

                state.shareCardSignatureText shouldBe "Unsigned57"
            }
        }
    }
}
