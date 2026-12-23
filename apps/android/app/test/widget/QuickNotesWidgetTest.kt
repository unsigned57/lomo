package com.lomo.app.widget

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class QuickNotesWidgetTest : AppFunSpec() {
    init {
        val notes = listOf(WidgetGlanceSnapshotItem("m1", 1L, "private text"))

        test("only a readable, empty notebook offers create from the empty message") {
            val empty = WidgetRenderSnapshot(WidgetSnapshotAvailability.READY)
            empty.quickNotes.shouldBeInstanceOf<QuickNotesContent.Notice>().target shouldBe
                WidgetLaunchTarget.CreateMemo
            empty.copy(items = notes).quickNotes shouldBe QuickNotesContent.Notes(notes)
        }

        test("a locked or unavailable widget offers no preview or create shortcut even with stale items") {
            for (status in listOf(WidgetSnapshotAvailability.UNAVAILABLE, WidgetSnapshotAvailability.REDACTED)) {
                for (cached in listOf(notes, emptyList())) {
                    val snapshot = WidgetRenderSnapshot(status, items = cached)
                    val card = snapshot.quickNotes.shouldBeInstanceOf<QuickNotesContent.Notice>()
                    card.target shouldBe WidgetLaunchTarget.DefaultMain
                }
            }
        }

        test("a locked note preview, a locked empty notebook and an unavailable snapshot have distinct notices") {
            val locked = WidgetRenderSnapshot(WidgetSnapshotAvailability.REDACTED)
            val unavailable = WidgetRenderSnapshot(WidgetSnapshotAvailability.UNAVAILABLE)
            locked.quickNotes shouldBe QuickNotesContent.Notice.Locked
            locked.copy(items = notes).quickNotes shouldBe QuickNotesContent.Notice.HiddenPreview
            unavailable.quickNotes shouldBe QuickNotesContent.Notice.Unavailable
        }
    }
}
