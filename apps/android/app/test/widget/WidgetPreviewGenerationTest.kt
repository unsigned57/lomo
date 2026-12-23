package com.lomo.app.widget

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.io.path.createTempDirectory

class WidgetPreviewGenerationTest : AppFunSpec() {
    init {
        test("the launcher gets four previews once per configuration, including after an interrupted publish") {
            runTest {
                val folder = createTempDirectory("widget-previews").toFile()
                val io = StandardTestDispatcher(testScheduler)
                suspend fun launch(
                    version: Long = 1L,
                    update: Long = 100L,
                    locale: String = "en",
                    theme: Int = 16,
                    reject: HomeWidget? = null,
                ): List<String> {
                    val published = mutableListOf<String>()
                    publishWidgetPreviews(
                        folder.resolve("preview"),
                        buildWidgetPreviewStamp(version, update, locale, theme),
                        io,
                    ) { target ->
                        published += target.receiver.name
                        target != reject
                    }
                    return published
                }

                val providers = listOf(
                    LomoWidgetReceiver::class.java.name,
                    LomoTasksWidgetReceiver::class.java.name,
                    LomoInsightsWidgetReceiver::class.java.name,
                    LomoReviewWidgetReceiver::class.java.name,
                )
                try {
                    launch(reject = HomeWidget.TASKS).shouldContainExactlyInAnyOrder(providers)
                    launch().shouldContainExactlyInAnyOrder(providers)
                    launch() shouldBe emptyList()
                    launch(locale = "zh-CN", reject = HomeWidget.INSIGHTS)
                    launch() shouldBe emptyList()
                    launch(locale = "zh-CN").shouldContainExactlyInAnyOrder(providers)
                    launch(locale = "zh-CN", theme = 32).shouldContainExactlyInAnyOrder(providers)
                    launch(locale = "zh-CN", theme = 32, version = 2).shouldContainExactlyInAnyOrder(providers)
                    launch(locale = "zh-CN", theme = 32, version = 2, update = 200)
                        .shouldContainExactlyInAnyOrder(providers)
                } finally {
                    folder.deleteRecursively()
                }
            }
        }

        test("sample preview fixture produces populated READY snapshot across all widgets") {
            val nowMillis = 1_700_000_120_000L
            val snapshot =
                buildSampleWidgetRenderSnapshot(
                    strings =
                    WidgetPreviewSampleStrings(
                        memoFirst = "Capture ideas fast with tags and Markdown.",
                        memoSecond = "Morning walk notes and reading highlights.",
                        taskFirst = "Finish reviewing Q4 notes",
                        taskSecond = "Sketch weekend reading list",
                        reviewQuote = "Let fleeting fragments compound into lasting clarity.",
                        tagPrimary = "ideas",
                        tagSecondary = "reading",
                    ),
                    nowMillis = nowMillis,
                    asOfEpochDay = 20_000L,
                )

            snapshot.availability shouldBe WidgetSnapshotAvailability.READY
            snapshot.items.map { it.previewText }.shouldContain("Capture ideas fast with tags and Markdown.")
            snapshot.tasks.filterNot { it.done }.map { it.text }.shouldContain("Sketch weekend reading list")
            snapshot.stats.shouldNotBeNull().heatmapDays.any { it.count > 0 } shouldBe true
            snapshot.reviews.map { it.previewText }.shouldContain(
                "Let fleeting fragments compound into lasting clarity.",
            )
        }
    }
}
