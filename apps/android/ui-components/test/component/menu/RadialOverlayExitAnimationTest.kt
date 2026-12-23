package com.lomo.ui.component.menu

import androidx.compose.animation.core.Animatable
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.MotionDurationScale
import com.lomo.ui.testing.UiComponentsFunSpec
import com.lomo.ui.theme.lomoMotionForDurationScale
import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

private const val FRAME_STEP_NANOS = 16_000_000L

private fun fixedDurationScale(scale: Float): MotionDurationScale = object : MotionDurationScale {
    override val scaleFactor: Float = scale
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
class RadialOverlayExitAnimationTest : UiComponentsFunSpec() {
    init {
        test("dismiss keeps activeGroup mounted and disables interaction until exit settles") {
            val state = RadialOverlayVisibilityState<String>()
            state.open("Share")

            state.activeGroup shouldBe "Share"
            state.targetVisible shouldBe true
            state.canInteract shouldBe true
            state.isDismissing shouldBe false

            val exitToken = state.requestDismiss()
            exitToken.shouldNotBeNull()
            state.activeGroup shouldBe "Share"
            state.targetVisible shouldBe false
            state.canInteract shouldBe false
            state.isDismissing shouldBe true

            state.requestDismiss() shouldBe null
            state.completeDismiss(exitToken)

            state.activeGroup shouldBe null
            state.targetVisible shouldBe false
            state.canInteract shouldBe false
            state.isDismissing shouldBe false
        }

        test("re-opening a group invalidates a stale exit completion token") {
            val state = RadialOverlayVisibilityState<String>()
            state.open("Share")
            val staleToken = state.requestDismiss()!!

            state.open("ShareAgain")
            state.completeDismiss(staleToken)

            state.activeGroup shouldBe "ShareAgain"
            state.targetVisible shouldBe true
            state.canInteract shouldBe true
        }

        test("exit transition animates gradually to 0f before firing settlement callback") {
            runTest {
                val frameClock = BroadcastFrameClock()
                val motion = lomoMotionForDurationScale(fixedDurationScale(1f)).component
                val spatial = Animatable(1f)
                val effects = Animatable(1f)
                var settledCount = 0

                withContext(frameClock) {
                    val job =
                        launch {
                            runRadialOverlayTransition(
                                visible = false,
                                spatialProgress = spatial,
                                effectsAlpha = effects,
                                motionScheme = motion,
                                onDismissSettled = { settledCount++ },
                            )
                        }
                    var frameNanos = 0L
                    yield()
                    frameClock.sendFrame(frameNanos)
                    yield()
                    frameNanos += FRAME_STEP_NANOS
                    frameClock.sendFrame(frameNanos)
                    yield()
                    frameNanos += FRAME_STEP_NANOS
                    frameClock.sendFrame(frameNanos)
                    yield()

                    settledCount shouldBe 0
                    spatial.value.shouldBeGreaterThan(0.01f)
                    spatial.value.shouldBeLessThan(0.99f)
                    effects.value.shouldBeLessThan(0.99f)

                    while (!job.isCompleted) {
                        frameNanos += FRAME_STEP_NANOS
                        frameClock.sendFrame(frameNanos)
                        yield()
                    }
                    job.join()
                }

                spatial.value shouldBe 0f
                effects.value shouldBe 0f
                settledCount shouldBe 1
            }
        }

        test("interrupting an open animation reverses smoothly from mid-flight before settling") {
            runTest {
                val frameClock = BroadcastFrameClock()
                val motion = lomoMotionForDurationScale(fixedDurationScale(1f)).component
                val spatial = Animatable(0f)
                val effects = Animatable(0f)
                var settledCount = 0

                withContext(frameClock) {
                    var frameNanos = 0L
                    val revealJob =
                        launch {
                            runRadialOverlayTransition(
                                visible = true,
                                spatialProgress = spatial,
                                effectsAlpha = effects,
                                motionScheme = motion,
                                onDismissSettled = { settledCount++ },
                            )
                        }
                    repeat(4) {
                        yield()
                        frameClock.sendFrame(frameNanos)
                        frameNanos += FRAME_STEP_NANOS
                    }
                    val midSpatial = spatial.value
                    midSpatial.shouldBeGreaterThan(0.01f)
                    midSpatial.shouldBeLessThan(0.99f)
                    revealJob.cancel()
                    revealJob.join()

                    val dismissJob =
                        launch {
                            runRadialOverlayTransition(
                                visible = false,
                                spatialProgress = spatial,
                                effectsAlpha = effects,
                                motionScheme = motion,
                                onDismissSettled = { settledCount++ },
                            )
                        }
                    repeat(6) {
                        yield()
                        frameClock.sendFrame(frameNanos)
                        frameNanos += FRAME_STEP_NANOS
                        yield()
                    }

                    settledCount shouldBe 0
                    spatial.value.shouldBeGreaterThan(0.0f)
                    spatial.value.shouldBeLessThan(midSpatial)

                    while (!dismissJob.isCompleted) {
                        frameNanos += FRAME_STEP_NANOS
                        frameClock.sendFrame(frameNanos)
                        yield()
                    }
                    dismissJob.join()
                }

                spatial.value shouldBe 0f
                effects.value shouldBe 0f
                settledCount shouldBe 1
            }
        }

        test("duration scale 0f settles exit transition cleanly without stalling") {
            runTest {
                val frameClock = BroadcastFrameClock()
                val motion = lomoMotionForDurationScale(fixedDurationScale(0f)).component
                val spatial = Animatable(1f)
                val effects = Animatable(1f)
                var settledCount = 0

                withContext(frameClock) {
                    val job =
                        launch {
                            runRadialOverlayTransition(
                                visible = false,
                                spatialProgress = spatial,
                                effectsAlpha = effects,
                                motionScheme = motion,
                                onDismissSettled = { settledCount++ },
                            )
                        }
                    var frameNanos = 0L
                    while (!job.isCompleted) {
                        yield()
                        frameClock.sendFrame(frameNanos)
                        frameNanos += FRAME_STEP_NANOS
                    }
                    job.join()
                }

                spatial.value shouldBe 0f
                effects.value shouldBe 0f
                settledCount shouldBe 1
            }
        }
    }
}
