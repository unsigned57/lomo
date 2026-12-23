package com.lomo.ui.component.menu

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.unit.dp
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe

class RadialOverlayBlurPolicyTest : UiComponentsFunSpec() {
    init {
        test("given effectsAlpha outside bounds when resolved then alpha clamps to zero and one") {
            val scheme = lightColorScheme()
            val under = resolveRadialOverlayBlurSpec(effectsAlpha = -0.35f, colorScheme = scheme)
            val over = resolveRadialOverlayBlurSpec(effectsAlpha = 1.75f, colorScheme = scheme)

            assertSoftly {
                under.alpha shouldBe 0f
                under.blurRadius shouldBe 20.dp
                over.alpha shouldBe 1f
                over.blurRadius shouldBe 20.dp
            }
        }

        test("given midpoint effectsAlpha when resolved then tint stays constant and fallback scales cleanly") {
            val scheme = lightColorScheme()
            val spec = resolveRadialOverlayBlurSpec(effectsAlpha = 0.5f, colorScheme = scheme)

            assertSoftly(spec) {
                alpha shouldBe 0.5f
                tintColor shouldBe scheme.scrim.copy(alpha = ActionSheetTokens.RadialScrimAlpha)
                fallbackTintColor shouldBe scheme.scrim.copy(alpha = ActionSheetTokens.RadialScrimAlpha * 0.5f)
            }
        }
    }
}
