package com.lomo.ui.component.common

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.assertions.withClue
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll

class DraggableScrollbarLazyListEstimatorTest : UiComponentsFunSpec() {
    init {
        test("heterogeneous heights scroll monotonically from 0 to 1 without cliffs") {
            val itemHeights = listOf(80, 1_200, 60, 90, 1_500, 100, 80, 70, 900, 100, 140, 850, 95)
            val list = SimulatedLazyList(itemHeights = itemHeights, viewportHeight = 1_000)
            val estimator = LazyListScrollbarEstimator()

            var previousFraction = -1f
            for (scrollPx in 0..list.maxScrollPx step 10) {
                val metrics = estimator.update(list.snapshotAt(scrollPx))
                metrics shouldNotBe null
                val currentFraction = checkNotNull(metrics).scrollFraction
                if (previousFraction >= 0f) {
                    withClue("scrollPx=$scrollPx: $currentFraction should be >= $previousFraction") {
                        (currentFraction >= previousFraction) shouldBe true
                    }
                    withClue("scrollPx=$scrollPx: step ${currentFraction - previousFraction} should not cliff-jump") {
                        (currentFraction - previousFraction <= 0.1f) shouldBe true
                    }
                }
                previousFraction = currentFraction
            }

            checkNotNull(estimator.update(list.snapshotAt(0))).scrollFraction shouldBe (0f plusOrMinus 0.001f)
            val bottomFraction = checkNotNull(estimator.update(list.snapshotAt(list.maxScrollPx))).scrollFraction
            bottomFraction shouldBe (1f plusOrMinus 0.001f)
        }

        test("large content padding advances from first pixel and hits 1 only at true bottom") {
            // Mirrors PagedMemoListContent: top padding + large bottom padding (nav bar + FAB inset).
            val list =
                SimulatedLazyList(
                    itemHeights = List(8) { 200 },
                    viewportHeight = 1_000,
                    beforeContentPadding = 48,
                    afterContentPadding = 400,
                )
            val estimator = LazyListScrollbarEstimator()

            val atTop = checkNotNull(estimator.update(list.snapshotAt(0)))
            val afterFirstPixel = checkNotNull(estimator.update(list.snapshotAt(1)))
            val atMidpoint = checkNotNull(estimator.update(list.snapshotAt(list.maxScrollPx / 2)))
            val beforeBottom = checkNotNull(estimator.update(list.snapshotAt(list.maxScrollPx - 100)))
            val atBottom = checkNotNull(estimator.update(list.snapshotAt(list.maxScrollPx)))

            atTop.scrollFraction shouldBe (0f plusOrMinus 0.001f)
            withClue("First pixel of scroll must leave 0f without a top padding dead zone") {
                (afterFirstPixel.scrollFraction > 0f) shouldBe true
            }
            atMidpoint.scrollFraction shouldBe (0.5f plusOrMinus 0.01f)
            withClue("100px before true bottom must not hit 1f early") {
                (beforeBottom.scrollFraction < 0.95f) shouldBe true
            }
            atBottom.scrollFraction shouldBe (1f plusOrMinus 0.001f)
        }

        test("short list with sub-item overflow approaches 1 smoothly without a cliff") {
            val list = SimulatedLazyList(itemHeights = listOf(400, 400, 250), viewportHeight = 1_000)
            val estimator = LazyListScrollbarEstimator()

            // Total 1050px, viewport 1000px => only 50px scrollable (< 1 item).
            val almostBottom = checkNotNull(estimator.update(list.snapshotAt(45)))
            val atBottom = checkNotNull(estimator.update(list.snapshotAt(50)))

            withClue("45/50px scrolled must already be near 1f, not stuck near 0.1f") {
                (almostBottom.scrollFraction > 0.75f) shouldBe true
            }
            atBottom.scrollFraction shouldBe (1f plusOrMinus 0.001f)
        }

        test("single item taller than viewport tracks linearly on scroll and drag") {
            val list = SimulatedLazyList(itemHeights = listOf(3_000), viewportHeight = 1_000)
            val estimator = LazyListScrollbarEstimator()

            val atTop = checkNotNull(estimator.update(list.snapshotAt(0)))
            val atMid = checkNotNull(estimator.update(list.snapshotAt(1_000)))
            val atBottom = checkNotNull(estimator.update(list.snapshotAt(2_000)))

            atTop.scrollFraction shouldBe (0f plusOrMinus 0.001f)
            atMid.scrollFraction shouldBe (0.5f plusOrMinus 0.001f)
            atBottom.scrollFraction shouldBe (1f plusOrMinus 0.001f)

            val anchor = atTop.createDragAnchor()
            val midTarget = anchor.targetForFraction(0.5f, currentMetrics = atTop)
            val bottomTarget = anchor.targetForFraction(1f, currentMetrics = atTop)

            midTarget shouldBe LazyListScrollTarget(index = 0, scrollOffsetPx = 1_000)
            bottomTarget shouldBe LazyListScrollTarget(index = 0, scrollOffsetPx = 2_000)
        }

        test("spaced items stay continuous and monotonic across item gaps") {
            val list =
                SimulatedLazyList(
                    itemHeights = listOf(120, 480, 90, 300, 150, 600, 110, 220),
                    viewportHeight = 600,
                    mainAxisItemSpacing = 24,
                )
            val estimator = LazyListScrollbarEstimator()

            var previous = -1f
            for (scrollPx in 0..list.maxScrollPx step 4) {
                val fraction = checkNotNull(estimator.update(list.snapshotAt(scrollPx))).scrollFraction
                if (previous >= 0f) {
                    withClue("scrollPx=$scrollPx: $fraction should be >= $previous") {
                        (fraction >= previous) shouldBe true
                    }
                }
                previous = fraction
            }
        }

        test("random variable-height lists with padding and spacing scroll monotonically") {
            checkAll(
                iterations = 40,
                Arb.list(Arb.int(40..1_200), range = 2..30),
                Arb.int(0..80),
                Arb.int(0..240),
                Arb.int(0..24),
            ) { heights, topPadding, bottomPadding, spacing ->
                val list =
                    SimulatedLazyList(
                        itemHeights = heights,
                        viewportHeight = 800,
                        beforeContentPadding = topPadding,
                        afterContentPadding = bottomPadding,
                        mainAxisItemSpacing = spacing,
                    )
                if (list.maxScrollPx > 0) {
                    val estimator = LazyListScrollbarEstimator()
                    var previous = -1f
                    val step = (list.maxScrollPx / 25).coerceAtLeast(1)
                    var scrollPx = 0
                    while (scrollPx <= list.maxScrollPx) {
                        val metrics = checkNotNull(estimator.update(list.snapshotAt(scrollPx)))
                        if (previous >= 0f) {
                            (metrics.scrollFraction >= previous - 1e-6f) shouldBe true
                        }
                        previous = metrics.scrollFraction
                        if (scrollPx == list.maxScrollPx) break
                        scrollPx = (scrollPx + step).coerceAtMost(list.maxScrollPx)
                    }
                }
            }
        }

        test("drag session across alternating heights advances monotonically without oscillating") {
            val itemHeights =
                List(40) { index ->
                    if ((index / 5) % 2 == 0) 90 else 750
                }
            val list = SimulatedLazyList(itemHeights = itemHeights, viewportHeight = 900)
            val estimator = LazyListScrollbarEstimator()

            var currentMetrics = checkNotNull(estimator.update(list.snapshotAt(0)))
            val anchor = currentMetrics.createDragAnchor()

            var previousTarget = LazyListScrollTarget(index = 0, scrollOffsetPx = 0)
            for (step in 1..100) {
                val fraction = step / 100f
                val target = anchor.targetForFraction(fraction, currentMetrics = currentMetrics)
                val nonDecreasing =
                    target.index > previousTarget.index ||
                        (target.index == previousTarget.index && target.scrollOffsetPx >= previousTarget.scrollOffsetPx)
                withClue("fraction=$fraction: target=$target must not jump backward from $previousTarget") {
                    nonDecreasing shouldBe true
                }
                // Apply target to the simulated list so subsequent frames observe real layout changes.
                val appliedScrollPx = list.scrollPxForTarget(target)
                currentMetrics = checkNotNull(estimator.update(list.snapshotAt(appliedScrollPx)))
                previousTarget = target
            }
            previousTarget.index shouldBe itemHeights.lastIndex
        }

        test("drag to unvisited item keeps zero scrollOffset instead of tall-item overshoot") {
            val estimator = LazyListScrollbarEstimator()
            val list =
                SimulatedLazyList(
                    itemHeights = listOf(1_200) + List(49) { 100 },
                    viewportHeight = 800,
                )
            val metricsAtTop = checkNotNull(estimator.update(list.snapshotAt(0)))
            val anchor = metricsAtTop.createDragAnchor()

            val target = anchor.targetForFraction(0.5f, currentMetrics = metricsAtTop)

            (target.index > 0) shouldBe true
            target.scrollOffsetPx shouldBe 0
        }

        test("drag start at midpoint maps anchorFraction to current position without jumping") {
            val list =
                SimulatedLazyList(
                    itemHeights = List(30) { index -> if (index % 3 == 0) 500 else 120 },
                    viewportHeight = 800,
                )
            val estimator = LazyListScrollbarEstimator()
            val midMetrics = checkNotNull(estimator.update(list.snapshotAt(list.maxScrollPx / 2)))
            val anchor = midMetrics.createDragAnchor()

            val targetAtPress = anchor.targetForFraction(anchor.anchorFraction, currentMetrics = midMetrics)

            targetAtPress.index shouldBe midMetrics.firstProgress.toInt()
        }

        test("external total override keeps scroll fraction invariant on paging append") {
            val estimator = LazyListScrollbarEstimator()
            val beforeAppend =
                checkNotNull(
                    estimator.update(
                        snapshot =
                        SimulatedLazyList(itemHeights = List(20) { 100 }, viewportHeight = 400)
                            .snapshotAt(1_000),
                        totalItemsCountOverride = 100,
                    ),
                )
            val afterAppend =
                checkNotNull(
                    estimator.update(
                        snapshot =
                        SimulatedLazyList(itemHeights = List(40) { 100 }, viewportHeight = 400)
                            .snapshotAt(1_000),
                        totalItemsCountOverride = 100,
                    ),
                )

            beforeAppend.totalItemsCount shouldBe 100
            afterAppend.totalItemsCount shouldBe 100
            afterAppend.scrollFraction shouldBe (beforeAppend.scrollFraction plusOrMinus 0.001f)
        }

        test("drag clamps to materialized paging window and advances as pages load") {
            val anchor =
                LazyListScrollbarDragAnchor(
                    totalItemsCount = 100,
                    anchorFraction = 0f,
                    anchorTopProgress = 0f,
                    maxTopProgress = 96f,
                )

            val clampedAt20 = anchor.targetForFraction(fraction = 0.8f, scrollTargetItemsCount = 20)
            val clampedAt40 = anchor.targetForFraction(fraction = 0.8f, scrollTargetItemsCount = 40)
            val fullMaterialized = anchor.targetForFraction(fraction = 0.8f, scrollTargetItemsCount = 100)

            clampedAt20 shouldBe LazyListScrollTarget(index = 19, scrollOffsetPx = 0)
            clampedAt40 shouldBe LazyListScrollTarget(index = 39, scrollOffsetPx = 0)
            fullMaterialized.index shouldBe 76
        }

        test("given non-scrollable content when updating estimator then metrics are null") {
            val list = SimulatedLazyList(itemHeights = listOf(200, 200), viewportHeight = 1_000)
            val estimator = LazyListScrollbarEstimator()

            estimator.update(list.snapshotAt(0)) shouldBe null
        }
    }

    /** Exact geometry simulator matching Jetpack Compose LazyColumn layout info semantics. */
    private class SimulatedLazyList(
        private val itemHeights: List<Int>,
        private val viewportHeight: Int,
        private val beforeContentPadding: Int = 0,
        private val afterContentPadding: Int = 0,
        private val mainAxisItemSpacing: Int = 0,
    ) {
        private val itemStarts: IntArray = IntArray(itemHeights.size)
        private val totalItemsExtentPx: Int

        init {
            var cursor = 0
            for (index in itemHeights.indices) {
                itemStarts[index] = cursor
                cursor += itemHeights[index]
                if (index < itemHeights.lastIndex) {
                    cursor += mainAxisItemSpacing
                }
            }
            totalItemsExtentPx = cursor
        }

        val contentViewportHeight: Int =
            (viewportHeight - beforeContentPadding - afterContentPadding).coerceAtLeast(1)

        val maxScrollPx: Int = (totalItemsExtentPx - contentViewportHeight).coerceAtLeast(0)

        fun snapshotAt(rawScrollPx: Int): LazyListScrollbarSnapshot {
            val scrollPx = rawScrollPx.coerceIn(0, maxScrollPx)
            val viewportStartOffset = -beforeContentPadding
            val viewportEndOffset = viewportHeight - beforeContentPadding
            val visible = mutableListOf<LazyListScrollbarVisibleItem>()
            for (index in itemHeights.indices) {
                val offset = itemStarts[index] - scrollPx
                val size = itemHeights[index]
                if (offset + size > viewportStartOffset && offset < viewportEndOffset) {
                    visible.add(LazyListScrollbarVisibleItem(index = index, offset = offset, size = size))
                }
            }
            return LazyListScrollbarSnapshot(
                totalItemsCount = itemHeights.size,
                viewportStartOffset = viewportStartOffset,
                viewportEndOffset = viewportEndOffset,
                beforeContentPadding = beforeContentPadding,
                afterContentPadding = afterContentPadding,
                mainAxisItemSpacing = mainAxisItemSpacing,
                canScrollBackward = scrollPx > 0,
                canScrollForward = scrollPx < maxScrollPx,
                visibleItems = visible,
            )
        }

        fun scrollPxForTarget(target: LazyListScrollTarget): Int {
            val safeIndex = target.index.coerceIn(0, itemHeights.lastIndex)
            return (itemStarts[safeIndex] + target.scrollOffsetPx.coerceAtLeast(0)).coerceIn(0, maxScrollPx)
        }
    }
}
