package com.lomo.ui.component.common

import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.unit.IntOffset
import com.lomo.ui.theme.lomoMotionForDurationScale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class LomoListItemMotionContinuityTest :
    FunSpec({
        test("given row height owns movement then placement follows layout while height and effects still animate") {
            val layout = lomoMotionForDurationScale(null).layout
            val specs = LomoListItemMotionSpecs(
                fadeInSpec = layout.defaultEffectsSpec(),
                fadeOutSpec = layout.fastEffectsSpec(),
                placementSpec = layout.defaultSpatialSpec(),
                heightFractionSpec = layout.defaultSpatialSpec(),
            )
            val follow = TargetBasedAnimation(
                specs.placementFor(animatePlacement = false),
                IntOffset.VectorConverter,
                IntOffset(0, 842),
                IntOffset(0, 378),
            )
            follow.getValueFromNanos(0L) shouldBe IntOffset(0, 378)
            follow.durationNanos shouldBe 0L
            val height = TargetBasedAnimation(specs.heightFractionSpec, Float.VectorConverter, 1f, 0f)
            val heightSamples = (1..7).map { height.getValueFromNanos(height.durationNanos * it / 8) }
            (height.durationNanos > 0L) shouldBe true
            (heightSamples.count { it > 0f && it < 1f } >= 3) shouldBe true
            heightSamples.zipWithNext().all { (before, after) -> after <= before } shouldBe true
            for (spec in listOf(specs.fadeInSpec, specs.fadeOutSpec)) {
                val fade = TargetBasedAnimation(spec, Float.VectorConverter, 0f, 1f)
                (fade.durationNanos > 0L) shouldBe true
                val middle = fade.getValueFromNanos(fade.durationNanos / 2)
                (middle > 0f && middle < 1f) shouldBe true
            }
            val reorder = TargetBasedAnimation(
                specs.placementFor(animatePlacement = true),
                IntOffset.VectorConverter,
                IntOffset(0, 842),
                IntOffset(0, 378),
            )
            (reorder.durationNanos > 0L) shouldBe true
            (reorder.getValueFromNanos(reorder.durationNanos / 4).y in 379..841) shouldBe true
        }

        test("given the live duration scale changes then spatial animation restores without a process restart") {
            val scale = object : MotionDurationScale {
                override var scaleFactor = 0f
            }
            fun duration() = TargetBasedAnimation(
                lomoMotionForDurationScale(scale).layout.defaultSpatialSpec<Float>(),
                Float.VectorConverter,
                0f,
                1f,
            ).durationNanos
            duration() shouldBe 0L
            scale.scaleFactor = 1f
            (duration() > 0L) shouldBe true
            scale.scaleFactor = 0f
            duration() shouldBe 0L
        }
    })
