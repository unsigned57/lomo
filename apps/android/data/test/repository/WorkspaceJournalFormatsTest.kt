package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.StorageFilenameFormats
import com.lomo.domain.model.StorageTimestampFormats
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.StoragePreferencesRepository
import io.kotest.matchers.shouldBe
import java.time.LocalDate
import java.time.ZoneId

class WorkspaceJournalFormatsTest : DataFunSpec() {
    init {
        test("external journals keep their date, time and Markdown across reopening") {
            workspaceTest { notes ->
                val entries = listOf(
                    Entry("2026_05_23.md", "\uFEFF- ", "17:56:16", "Captured with #tag and ![[photo.png]]"),
                    Entry("2026-05-24.md", "- ", "9:05", "[[Project]] follow-up"),
                    Entry("2026.05.25.md", "-\t", "08:07", "tabbed line"),
                    Entry("20260526.md", "-\u200B", "10:27", "invisible separator"),
                    Entry("05-27-2026.md", "- ", "9:13:24", "月份在前"),
                )
                entries.forEach { entry ->
                    notes.resolve(entry.file).writeText(entry.dash + entry.time + "\t" + entry.text + "\n")
                }
                notes.resolve("2026_05_30").writeText("- 11:00 extensionless")
                repeat(2) {
                    openLibrary(notes)
                    val imported = get<MemoQueryRepository>().getRecentMemos(20).sortedBy { it.localDate }
                    imported.map { it.content } shouldBe entries.map { it.text }
                    imported.map { it.timePart } shouldBe entries.map { it.time }
                    imported.map { it.localDate } shouldBe (23..27).map { LocalDate.of(2026, 5, it) }
                    get<EngineReadinessRepository>().clearWorkspace()
                }
            }
        }

        test("every filename and time format offered by settings can be read back from disk") {
            workspaceTest { notes ->
                openLibrary(notes)
                val settings = get<StoragePreferencesRepository>()
                val start = LocalDate.of(2024, 2, 29)
                val saved = linkedMapOf<String, LocalDate>()
                for (filename in StorageFilenameFormats.supportedPatterns) {
                    settings.setStorageFilenameFormat(filename)
                    for (time in StorageTimestampFormats.supportedPatterns) {
                        settings.setStorageTimestampFormat(time)
                        val date = start.plusDays(saved.size.toLong())
                        val timestamp = date.atTime(
                            13,
                            14,
                            15,
                        ).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                        val text = "$filename / $time"
                        saveNote(text, timestamp)
                        saved[text] = date
                    }
                }
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(notes)
                val entries = get<MemoQueryRepository>().getRecentMemos(saved.size + 1)
                entries.associate { it.content to it.localDate } shouldBe saved
            }
        }
    }

    private data class Entry(val file: String, val dash: String, val time: String, val text: String)
}
