package com.lomo.ui.theme

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class AppShapesContractTest : UiComponentsFunSpec() {
    init {
        test("the Material shape sizes follow screen density without merging distinct increased radii") {
            val sizes = listOf(
                Shapes.extraSmall,
                Shapes.small,
                Shapes.medium,
                Shapes.large,
                Shapes.largeIncreased,
                Shapes.extraLarge,
                Shapes.extraLargeIncreased,
                Shapes.extraExtraLarge,
            )
            sizes.map { radius(it, 1f) } shouldBe listOf(4f, 8f, 12f, 16f, 20f, 28f, 32f, 48f)
            sizes.map { radius(it, 2f) } shouldBe listOf(8f, 16f, 24f, 32f, 40f, 56f, 64f, 96f)
        }

        test("the drawer keeps its start edge square and rounds only the end edge at screen density") {
            val size = Size(480f, 320f)
            val density = Density(2f)
            val drawer = AppShapes.LargeEnd
            listOf(drawer.topStart, drawer.bottomStart, drawer.topEnd, drawer.bottomEnd)
                .map { it.toPx(size, density) } shouldBe listOf(0f, 0f, 56f, 56f)
        }
    }

    private fun radius(shape: Shape, density: Float): Float {
        val outline = shape.createOutline(Size(480f, 320f), LayoutDirection.Ltr, Density(density))
        val box = outline.shouldBeInstanceOf<Outline.Rounded>().roundRect
        return listOf(
            box.topLeftCornerRadius,
            box.topRightCornerRadius,
            box.bottomRightCornerRadius,
            box.bottomLeftCornerRadius,
        )
            .flatMap { corner -> listOf(corner.x, corner.y) }.distinct().single()
    }
}
