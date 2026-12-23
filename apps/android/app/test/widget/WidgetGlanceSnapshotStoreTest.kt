package com.lomo.app.widget

import com.lomo.app.testing.AppFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlin.io.path.createTempDirectory

class WidgetGlanceSnapshotStoreTest : AppFunSpec() {
    init {
        test("reopening the published snapshot recovers all widget sections including task versions") {
            val directory = createTempDirectory("widget-glance-snapshot").toFile()
            try {
                val store = WidgetGlanceSnapshotStore(directory.resolve(WIDGET_GLANCE_SNAPSHOT_FILE_NAME))
                val items =
                    listOf(
                        WidgetGlanceSnapshotItem(
                            id = "memo-1",
                            timestampMillis = 1_000L,
                            previewText = "first",
                            tags = listOf("work", "ideas"),
                            isPinned = true,
                        ),
                        WidgetGlanceSnapshotItem(
                            id = "memo-2",
                            timestampMillis = 2_000L,
                            previewText = "second with unicode 笔记",
                            tags = listOf("daily"),
                            isPinned = false,
                        ),
                    )
                val tasks =
                    listOf(
                        WidgetGlanceTaskItem(
                            key = WidgetTaskKey("memo-1", 2, 1L, "sample-source"),
                            done = false,
                            text = "Ship widget redesign",
                            dateKey = "2026-11-14",
                        ),
                        WidgetGlanceTaskItem(
                            key = WidgetTaskKey("memo-2", 0, 1L, "sample-source"),
                            done = true,
                            text = "Review blur spec",
                            dateKey = "2026-11-13",
                        ),
                    )
                val stats =
                    WidgetGlanceStats(
                        totalMemos = 48,
                        todayCount = 3,
                        thisWeekCount = 14,
                        currentStreak = 7,
                        longestStreak = 12,
                        activeDays = 30,
                        asOfEpochDay = 20_406L,
                        level1Max = 1,
                        level2Max = 3,
                        level3Max = 6,
                        heatmapDays =
                        listOf(
                            WidgetGlanceHeatmapDay(epochDay = 20_405L, count = 2),
                            WidgetGlanceHeatmapDay(epochDay = 20_406L, count = 3),
                        ),
                    )
                val reviews =
                    listOf(
                        WidgetGlanceReviewItem(
                            id = "memo-old-1",
                            timestampMillis = 900L,
                            previewText = "Older reflection worth revisiting",
                            dateKey = "2026-08-01",
                            tags = listOf("journal"),
                        ),
                    )

                store.write(
                    workspaceId = "workspace-1",
                    projectionStamp = 42L,
                    availability = WidgetSnapshotAvailability.READY,
                    items = items,
                    tasks = tasks,
                    stats = stats,
                    reviews = reviews,
                )

                store.read() shouldBe
                    WidgetGlanceSnapshot.Ready(
                        workspaceId = "workspace-1",
                        projectionStamp = 42L,
                        availability = WidgetSnapshotAvailability.READY,
                        items = items,
                        tasks = tasks,
                        stats = stats,
                        reviews = reviews,
                    )
            } finally {
                directory.deleteRecursively()
            }
        }

        test("given no snapshot file when read then the result is Absent not an empty vault") {
            val directory = createTempDirectory("widget-glance-missing").toFile()
            try {
                WidgetGlanceSnapshotStore(directory.resolve(WIDGET_GLANCE_SNAPSHOT_FILE_NAME)).read() shouldBe
                    WidgetGlanceSnapshot.Absent
            } finally {
                directory.deleteRecursively()
            }
        }

        test("given a corrupt snapshot file when read then corruption is surfaced") {
            val directory = createTempDirectory("widget-glance-corrupt").toFile()
            try {
                val file = directory.resolve(WIDGET_GLANCE_SNAPSHOT_FILE_NAME)
                file.writeText("{not-json")
                shouldThrow<kotlinx.serialization.SerializationException> { WidgetGlanceSnapshotStore(file).read() }
            } finally {
                directory.deleteRecursively()
            }
        }

        test("given an unavailable generation when written then the state survives a later read") {
            val directory = createTempDirectory("widget-glance-unavailable").toFile()
            try {
                val store = WidgetGlanceSnapshotStore(directory.resolve(WIDGET_GLANCE_SNAPSHOT_FILE_NAME))

                store.write(
                    workspaceId = null,
                    projectionStamp = 7L,
                    availability = WidgetSnapshotAvailability.UNAVAILABLE,
                    items = emptyList(),
                )

                store.read() shouldBe
                    WidgetGlanceSnapshot.Ready(
                        workspaceId = null,
                        projectionStamp = 7L,
                        availability = WidgetSnapshotAvailability.UNAVAILABLE,
                        items = emptyList(),
                        tasks = emptyList(),
                        stats = null,
                        reviews = emptyList(),
                    )
            } finally {
                directory.deleteRecursively()
            }
        }

        test("given a redacted generation when written then no body text, tasks, stats, or reviews reach the file") {
            val directory = createTempDirectory("widget-glance-redacted").toFile()
            try {
                val file = directory.resolve(WIDGET_GLANCE_SNAPSHOT_FILE_NAME)
                val store = WidgetGlanceSnapshotStore(file)

                store.write(
                    workspaceId = "workspace-1",
                    projectionStamp = 9L,
                    availability = WidgetSnapshotAvailability.REDACTED,
                    items =
                    listOf(
                        WidgetGlanceSnapshotItem(
                            id = "memo-1",
                            timestampMillis = 1_000L,
                            previewText = "",
                        ),
                    ),
                    tasks = emptyList(),
                    stats = null,
                    reviews = emptyList(),
                )

                val read = store.read() as WidgetGlanceSnapshot.Ready
                read.availability shouldBe WidgetSnapshotAvailability.REDACTED
                read.items.single().previewText shouldBe ""
                read.items.single().tags shouldBe emptyList()
                read.items.single().isPinned shouldBe false
                read.tasks shouldBe emptyList()
                read.stats shouldBe null
                read.reviews shouldBe emptyList()
                file.readText().contains("workspace-1") shouldBe true
            } finally {
                directory.deleteRecursively()
            }
        }

        test("given non-empty task, stats, or review payload in redacted write then validation rejects leakage") {
            val directory = createTempDirectory("widget-glance-redacted-reject").toFile()
            try {
                val store = WidgetGlanceSnapshotStore(directory.resolve(WIDGET_GLANCE_SNAPSHOT_FILE_NAME))
                shouldThrow<IllegalArgumentException> {
                    store.write(
                        workspaceId = "workspace-1",
                        projectionStamp = 9L,
                        availability = WidgetSnapshotAvailability.REDACTED,
                        items = emptyList(),
                        tasks =
                        listOf(
                            WidgetGlanceTaskItem(
                                key = WidgetTaskKey("memo-1", 0, 1L, "sample-source"),
                                done = false,
                                text = "secret task",
                                dateKey = "2026-11-14",
                            ),
                        ),
                    )
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }
}
