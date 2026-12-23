package com.lomo.ui.icon

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import java.awt.Font
import java.awt.font.FontRenderContext
import java.awt.font.TextAttribute
import java.io.File

class LomoIconsTest : UiComponentsFunSpec() {
    private val moduleRoot = resolveModuleRoot("ui-components")

    init {
        test("every public icon renders a single glyph in the packaged font") {
            val font = Font.createFont(
                Font.TRUETYPE_FONT,
                moduleRoot.resolve("composeResources/font/material_symbols_rounded.ttf"),
            ).deriveFont(mapOf(TextAttribute.LIGATURES to TextAttribute.LIGATURES_ON))
            val context = FontRenderContext(null, true, true)

            for (icon in LomoIcons.entries) {
                withClue(icon.name) {
                    val name = icon.glyphName.toCharArray()
                    val vector = font.layoutGlyphVector(context, name, 0, name.size, Font.LAYOUT_LEFT_TO_RIGHT)
                    vector.numGlyphs shouldBe 1
                    (vector.getGlyphCode(0) != font.missingGlyphCode) shouldBe true
                    vector.getGlyphVisualBounds(0).bounds.isEmpty shouldBe false
                }
            }
        }

        test("filled variants preserve the base symbol and layout direction") {
            val pairs = listOf(
                LomoIcons.CheckCircle to LomoIcons.CheckCircleFilled,
                LomoIcons.DateRange to LomoIcons.DateRangeFilled,
                LomoIcons.Delete to LomoIcons.DeleteFilled,
                LomoIcons.Error to LomoIcons.ErrorFilled,
                LomoIcons.Keep to LomoIcons.KeepFilled,
                LomoIcons.Pause to LomoIcons.PauseFilled,
                LomoIcons.PlayArrow to LomoIcons.PlayArrowFilled,
            )
            for ((base, selected) in pairs) {
                base.filled shouldBe false
                selected.filled shouldBe true
                selected.glyphName shouldBe base.glyphName
                selected.autoMirror shouldBe base.autoMirror
            }
        }

        test("navigation follows reading direction while symmetric controls stay fixed") {
            for (icon in listOf(LomoIcons.ArrowBack, LomoIcons.Undo, LomoIcons.Redo)) {
                icon.autoMirror shouldBe true
            }
            for (icon in listOf(LomoIcons.Add, LomoIcons.Close, LomoIcons.Pause)) {
                icon.autoMirror shouldBe false
            }
        }
    }

    private fun resolveModuleRoot(moduleName: String): File {
        val currentDir = File(System.getProperty("user.dir") ?: ".")
        val candidateRoots =
            listOf(
                currentDir,
                currentDir.resolve(moduleName),
                currentDir.parentFile?.resolve(moduleName),
                currentDir.parentFile?.parentFile?.resolve(moduleName),
            )
        return candidateRoots.filterNotNull().firstOrNull { it.resolve("src").exists() }
            ?: currentDir.resolve(moduleName)
    }
}
