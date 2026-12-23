package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.MediaClass
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.usecase.PrepareShareCardContentUseCase
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import java.io.File
import java.net.URI
import java.util.Base64

class WorkspaceAttachmentsTest : DataFunSpec() {
    private val wave = Base64.getDecoder().decode(
        "UklGRiwAAABXQVZFZm10IBAAAAABAAEAQB8AAEAfAAABAAgAZGF0YQgAAACAgICAgICAgA==",
    )

    init {
        test("Markdown identifies standalone tags and keeps the hash in C# as normal text") {
            workspaceTest { notes ->
                openLibrary(notes)
                val message = "Meeting with C# team #work and #todo today."
                val rendered = get<MarkdownWorkspaceRepository>().renderMarkdown(message)
                rendered.tagNames shouldBe listOf("work", "todo")
                rendered.plainText shouldBe message
            }
        }

        test("a share card uses the Markdown renderer’s text and includes each tag only once") {
            workspaceTest { notes ->
                openLibrary(notes)
                val document = get<MarkdownWorkspaceRepository>().renderMarkdown("**Launch** #work #work")
                val prepare = PrepareShareCardContentUseCase()
                val card = prepare(document, emptyList())
                card.tags shouldBe listOf("work")
                card.bodyText shouldBe "Launch"
            }
        }

        test("Markdown attachments retain their media type and first-use order across the engine boundary") {
            workspaceTest { notes ->
                openLibrary(notes)
                val body = "![[images/a.png]] ![[videos/b.mp4]] ![[recordings/c.ogg]] ![[files/d.bin]]"
                val rendered = get<MarkdownWorkspaceRepository>().renderMarkdown(body)
                rendered.attachments.map { it.destination to it.mediaClass } shouldBe listOf(
                    "images/a.png" to MediaClass.IMAGE,
                    "videos/b.mp4" to MediaClass.VIDEO,
                    "recordings/c.ogg" to MediaClass.AUDIO,
                    "files/d.bin" to MediaClass.FILE,
                )
            }
        }

        test("a photo is saved once under its selected folder, even when that folder also holds the notes") {
            workspaceTest { base ->
                val bytes = Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aZeoAAAAASUVORK5CYII=",
                )
                val photo = base.resolve("trip.png").apply { writeBytes(bytes) }
                val images = get<MediaRepository>()
                for (shared in listOf(false, true)) {
                    val notes = base.resolve("notes-$shared")
                    val selected = if (shared) notes else base.resolve("photos")
                    openLibrary(notes, pictures = selected)
                    val draft = DraftId.mint()
                    val reference = images.importImage(StorageLocation(photo.path), draft)
                    reference.raw shouldBe "images/trip.png"
                    saveNote("Trip ![](${reference.raw})", draft = draft)
                    get<EngineReadinessRepository>().clearWorkspace()
                    val saved = if (shared) notes.resolve(reference.raw) else selected.resolve("trip.png")
                    saved.readBytes() shouldBe bytes
                    if (!shared) notes.resolve(reference.raw).exists() shouldBe false
                }
            }
        }

        test("recording and photo imports require explicit destinations") {
            workspaceTest { root ->
                openLibrary(root)
                val images = get<MediaRepository>()
                shouldThrow<IllegalStateException> {
                    images.importImage(StorageLocation(root.resolve("unselected.png").path), DraftId.mint())
                }
                shouldThrow<IllegalStateException> { images.allocateVoiceCaptureTarget(MediaEntryId("take.m4a")) }
            }
        }

        test("cancelling one voice capture cannot remove a different draft's recording with the same name") {
            workspaceTest { root ->
                val recordings = root.resolve("clips")
                openLibrary(root.resolve("notes"), voice = recordings)
                val media = get<MediaRepository>()
                val draft = DraftId.mint()
                val capture = media.allocateVoiceCaptureTarget(MediaEntryId("memo.wav"))
                File(URI(capture.raw)).writeBytes(wave)
                val clip = media.finalizeVoiceCapture(capture, "memo.wav", draft)
                val cancelled = media.allocateVoiceCaptureTarget(MediaEntryId("memo.wav"))
                File(URI(cancelled.raw)).writeBytes(wave)
                media.removeVoiceCapture(MediaEntryId("memo.wav"), cancelled, DraftId.mint())
                File(URI(cancelled.raw)).exists() shouldBe false
                val retained = media.reconcileDraftMedia(draft).records.single()
                retained.relativePath shouldBe clip.raw
                retained.stagedBytesPresent shouldBe true
                media.releaseDraftLeases(draft)
                media.reconcileDraftMedia(draft).records shouldBe emptyList()
            }
        }

        test("a recording made in a path with spaces survives closing the library") {
            workspaceTest { root ->
                val recordings = root.resolve("voice files")
                openLibrary(root.resolve("notes"), voice = recordings)
                val media = get<MediaRepository>()
                val draft = DraftId.mint()
                val target = media.allocateVoiceCaptureTarget(MediaEntryId("take.wav"))
                File(URI(target.raw)).writeBytes(wave)
                val clip = media.finalizeVoiceCapture(target, "take.wav", draft)
                clip.raw shouldBe "voice/take.wav"
                saveNote("[voice](${clip.raw})", draft = draft)
                get<EngineReadinessRepository>().clearWorkspace()
                recordings.resolve("take.wav").readBytes() shouldBe wave
            }
        }
    }
}
