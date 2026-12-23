package com.lomo.data.repository

import android.content.Context
import com.lomo.data.engine.store.StoreCreatedMemo
import com.lomo.data.engine.store.StoreMemoCreate
import com.lomo.data.engine.store.StoreMemoCreator
import com.lomo.data.engine.store.StorePort
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.ImageLocationSnapshot
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.SyncReviewItemState
import com.lomo.domain.model.SyncReviewResolution
import com.lomo.domain.model.SyncReviewResolutionChoice
import com.lomo.domain.model.SyncReviewSession
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.SyncInboxPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.koin.core.Koin
import org.koin.dsl.module
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Base64

class WorkspaceInboxTest : DataFunSpec() {
    private val image = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aZeoAAAAASUVORK5CYII=",
    )

    init {
        test("approving a Markdown drop keeps the original timestamp and the referenced photo after restart") {
            workspaceTest { root ->
                val drop = prepare(root, "incoming text\n\n![photo](images/photo.png)\n")
                val source = drop.supplyPhoto()
                val timestamp = 1_780_000_000_000L
                check(drop.setLastModified(timestamp))
                val inbox = get<SyncInboxRepository>()
                val review = inbox.review()
                review.items.single().state shouldBe SyncReviewItemState.READY_TO_IMPORT
                get<MemoQueryRepository>().getRecentMemos(5) shouldBe emptyList()
                inbox.choose(
                    review,
                    SyncReviewResolutionChoice.KEEP_INCOMING,
                ).shouldBeInstanceOf<UnifiedSyncResult.Success>()
                drop.exists() shouldBe false
                source.exists() shouldBe false
                val notes = root.resolve("notes")
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(notes, pictures = notes)
                val imported = get<MemoQueryRepository>().getRecentMemos(5).single()
                imported.content shouldContain "incoming text"
                imported.timestamp shouldBe timestamp
                notes.resolve(imported.imageUrls.single()).readBytes() shouldBe image
            }
        }

        test("only attachment targets are renamed, even when a photo path is also explained in prose and code") {
            workspaceTest { root ->
                val example = "Keep photo.png, `photo.png` and https://example.org/photo.png"
                val drop = prepare(root, "图示 $example\n\n![photo](photo.png)\n")
                drop.supplyPhoto()
                val inbox = get<SyncInboxRepository>()
                val review = inbox.review()
                review.items.single().state shouldBe SyncReviewItemState.READY_TO_IMPORT
                inbox.choose(
                    review,
                    SyncReviewResolutionChoice.KEEP_INCOMING,
                ).shouldBeInstanceOf<UnifiedSyncResult.Success>()
                val saved = get<MemoQueryRepository>().getRecentMemos(5).single()
                saved.content shouldContain example
                root.resolve("notes").resolve(saved.imageUrls.single()).readBytes() shouldBe image
            }
        }

        test("two drops can import one shared image in separate reviews") {
            workspaceTest { root ->
                val drop = prepare(root, "first ![photo](images/photo.png)\n")
                val photo = drop.supplyPhoto()
                val later = drop.resolveSibling("second.md").apply { writeText("second ![photo](images/photo.png)\n") }
                val inbox = get<SyncInboxRepository>()
                val review = inbox.review()
                val first = review.items.single { it.incomingContent?.startsWith("first ") == true }
                inbox.resolveReview(
                    SyncReviewResolution(
                        perItemChoices = mapOf(first.relativePath to SyncReviewResolutionChoice.KEEP_INCOMING),
                    ),
                    review,
                ).shouldBeInstanceOf<UnifiedSyncResult.Review>()
                drop.exists() shouldBe false
                later.exists() shouldBe true
                photo.readBytes() shouldBe image

                val remaining = inbox.review()
                remaining.items.single().state shouldBe SyncReviewItemState.READY_TO_IMPORT
                inbox.choose(remaining, SyncReviewResolutionChoice.KEEP_INCOMING)
                    .shouldBeInstanceOf<UnifiedSyncResult.Success>()
                val imported = get<MemoQueryRepository>().getRecentMemos(5)
                imported.map { it.content.substringBefore(" ") }.sorted() shouldBe listOf("first", "second")
                imported.forEach { root.resolve("notes").resolve(it.imageUrls.single()).readBytes() shouldBe image }
                photo.exists() shouldBe false
            }
        }

        test("a resolution from an earlier review cannot discard a new drop with the same filename") {
            workspaceTest { root ->
                val drop = prepare(root, "first note\n")
                val inbox = get<SyncInboxRepository>()
                val earlier = inbox.review()
                inbox.choose(
                    earlier,
                    SyncReviewResolutionChoice.KEEP_LOCAL,
                ).shouldBeInstanceOf<UnifiedSyncResult.Success>()
                drop.writeText("second note\n")
                val current = inbox.review()
                inbox.choose(
                    earlier,
                    SyncReviewResolutionChoice.KEEP_LOCAL,
                ).shouldBeInstanceOf<UnifiedSyncResult.Error>()
                drop.readText() shouldBe "second note\n"
                inbox.choose(current, SyncReviewResolutionChoice.KEEP_INCOMING)
                    .shouldBeInstanceOf<UnifiedSyncResult.Success>()
                get<MemoQueryRepository>().getRecentMemos(5).single().content shouldContain "second note"
            }
        }

        test("a review cannot be applied to a different inbox even if it contains an identical file") {
            workspaceTest { root ->
                val drop = prepare(root, "read in the original folder\n")
                val inbox = get<SyncInboxRepository>()
                val earlier = inbox.review()
                val other = root.resolve("other")
                check(other.mkdir())
                val copy = drop.copyTo(other.resolve(drop.name))
                check(copy.setLastModified(drop.lastModified()))
                get<DirectorySettingsRepository>().applyLocation(
                    StorageAreaUpdate(StorageArea.SYNC_INBOX, StorageLocation(other.absolutePath)),
                )
                inbox.ensureDirectoryStructure()
                inbox.choose(
                    earlier,
                    SyncReviewResolutionChoice.KEEP_LOCAL,
                ).shouldBeInstanceOf<UnifiedSyncResult.Error>()
                drop.exists() shouldBe true
                copy.exists() shouldBe true
                inbox.choose(inbox.review(), SyncReviewResolutionChoice.KEEP_INCOMING)
                    .shouldBeInstanceOf<UnifiedSyncResult.Success>()
                drop.exists() shouldBe true
                copy.exists() shouldBe false
            }
        }

        test("cancelling a review after commit stops the spinner and leaves the same import retryable") {
            workspaceTest(
                module { single<StoreMemoCreator> { LostAcknowledgement(get<StorePort>(), CancellationException()) } },
            ) { root ->
                val drop = prepare(root, "cancel at commit\n")
                val inbox = get<SyncInboxRepository>()
                val decision = inbox.review()
                shouldThrow<CancellationException> {
                    inbox.choose(decision, SyncReviewResolutionChoice.KEEP_INCOMING)
                }
                inbox.syncState().first() shouldBe UnifiedSyncState.Idle
                drop.exists() shouldBe true
                inbox.choose(inbox.review(), SyncReviewResolutionChoice.KEEP_INCOMING)
                    .shouldBeInstanceOf<UnifiedSyncResult.Success>()
                get<MemoQueryRepository>().getRecentMemos(5).single().content shouldBe "cancel at commit"
                drop.exists() shouldBe false
            }
        }

        test("a lost acknowledgement leaves the drop retryable without importing the same note twice") {
            workspaceTest(
                module { single<StoreMemoCreator> { LostAcknowledgement(get<StorePort>()) } },
            ) { root ->
                val drop = prepare(root, "only once\n")
                val inbox = get<SyncInboxRepository>()
                val review = inbox.review()
                val first = inbox.choose(review, SyncReviewResolutionChoice.KEEP_INCOMING)
                first.shouldBeInstanceOf<UnifiedSyncResult.Review>()
                drop.exists() shouldBe true
                val reader = get<MemoQueryRepository>()
                val committed = reader.getRecentMemos(5).single()
                val resumed = inbox.review()
                inbox.choose(resumed, SyncReviewResolutionChoice.KEEP_INCOMING)
                    .shouldBeInstanceOf<UnifiedSyncResult.Success>()
                drop.exists() shouldBe false
                reader.getRecentMemos(5).map { it.id } shouldBe listOf(committed.id)
            }
        }

        test("declining a drop leaves no note or promoted attachment") {
            workspaceTest { root ->
                val drop = prepare(root, "![photo](images/photo.png)\n")
                drop.supplyPhoto()
                val inbox = get<SyncInboxRepository>()
                val review = inbox.review()
                review.items.single().state shouldBe SyncReviewItemState.READY_TO_IMPORT
                inbox.choose(
                    review,
                    SyncReviewResolutionChoice.KEEP_LOCAL,
                ).shouldBeInstanceOf<UnifiedSyncResult.Success>()
                drop.exists() shouldBe false
                get<MemoQueryRepository>().getRecentMemos(5) shouldBe emptyList()
                root.resolve("notes").walkTopDown().any { it.isFile && it.extension == "png" } shouldBe false
            }
        }

        test("discarding a drop and a draft cannot consume a second draft's copy of the same photo") {
            workspaceTest { root ->
                val drop = prepare(root, "photo in inbox ![photo](images/photo.png)\n")
                val photo = drop.supplyPhoto()
                val media = get<MediaRepository>()
                val discarded = DraftId.mint()
                val kept = DraftId.mint()
                val first = media.importImage(StorageLocation(photo.path), discarded)
                val second = media.importImage(StorageLocation(photo.path), kept)
                val inbox = get<SyncInboxRepository>()
                inbox.choose(inbox.review(), SyncReviewResolutionChoice.KEEP_LOCAL)
                    .shouldBeInstanceOf<UnifiedSyncResult.Success>()

                suspend fun preview(): ByteArray {
                    val ready = media.observeImageLocations().first { it !is ImageLocationSnapshot.Loading }
                        .shouldBeInstanceOf<ImageLocationSnapshot.Ready>()
                    val location = ready.entries.getValue(MediaEntryId(second.raw)).location
                    return File(URI(location.raw)).readBytes()
                }

                first shouldBe second
                preview() shouldBe image
                media.releaseDraftLeases(discarded)
                media.reconcileDraftMedia(discarded).records shouldBe emptyList()
                preview() shouldBe image

                get<EngineReadinessRepository>().clearWorkspace()
                val notes = root.resolve("notes")
                openLibrary(notes, pictures = notes)
                media.reconcileDraftMedia(kept).records.single().stagedBytesPresent shouldBe true
                val saved = saveNote("retained ![photo](${second.raw})", draft = kept)
                media.reconcileDraftMedia(kept).records shouldBe emptyList()
                notes.resolve(saved.imageUrls.single()).readBytes() shouldBe image
            }
        }

        test("if the original photo changes after preview, only newly approved bytes can be imported") {
            workspaceTest { root ->
                val drop = prepare(root, "new photo ![photo](images/photo.png)\n")
                val photo = drop.supplyPhoto()
                val inbox = get<SyncInboxRepository>()
                val earlier = inbox.review()
                val replacement = image + byteArrayOf(1)
                photo.writeBytes(replacement)
                inbox.choose(
                    earlier,
                    SyncReviewResolutionChoice.KEEP_INCOMING,
                ).shouldBeInstanceOf<UnifiedSyncResult.Error>()
                val reader = get<MemoQueryRepository>()
                reader.getRecentMemos(5) shouldBe emptyList()
                photo.readBytes() shouldBe replacement
                drop.exists() shouldBe true
                inbox.choose(inbox.review(), SyncReviewResolutionChoice.KEEP_INCOMING)
                    .shouldBeInstanceOf<UnifiedSyncResult.Success>()
                val saved = reader.getRecentMemos(5).single()
                root.resolve("notes").resolve(saved.imageUrls.single()).readBytes() shouldBe replacement
                photo.exists() shouldBe false
            }
        }

        test("a preview can be resumed after closing the library, without copying note bodies to the review file") {
            workspaceTest { root ->
                val original = "draft wording stays only in the incoming file"
                prepare(root, original)
                val inbox = get<SyncInboxRepository>()
                val earlier = inbox.review()
                val table = get<Context>().filesDir.resolve("lomo-sync-tables/pending_reviews.json")
                table.readText() shouldNotContain original

                get<EngineReadinessRepository>().clearWorkspace()
                val notes = root.resolve("notes")
                openLibrary(notes, pictures = notes)
                inbox.review().items.single().incomingContent shouldBe original
                inbox.choose(earlier, SyncReviewResolutionChoice.KEEP_INCOMING)
                    .shouldBeInstanceOf<UnifiedSyncResult.Success>()
                get<MemoQueryRepository>().getRecentMemos(5).single().content shouldBe original
            }
        }

        test("a missing photo blocks the import and preserves the original Markdown") {
            workspaceTest { root ->
                val text = "![gone](images/missing.png)\n"
                val drop = prepare(root, text)
                val inbox = get<SyncInboxRepository>()
                val review = inbox.review()
                review.items.single().state shouldBe SyncReviewItemState.BLOCKED
                inbox.choose(
                    review,
                    SyncReviewResolutionChoice.KEEP_INCOMING,
                ).shouldBeInstanceOf<UnifiedSyncResult.Review>()
                get<MemoQueryRepository>().getRecentMemos(5) shouldBe emptyList()
                drop.readText() shouldBe text
            }
        }
    }

    private fun File.supplyPhoto(): File = resolveSibling("images/photo.png").apply {
        val folder = checkNotNull(parentFile)
        check(folder.mkdirs() || folder.isDirectory)
        writeBytes(image)
    }

    private suspend fun Koin.prepare(root: File, text: String): File {
        val notes = root.resolve("notes")
        openLibrary(notes, pictures = notes)
        val inbox = root.resolve("inbox")
        check(inbox.mkdir())
        get<DirectorySettingsRepository>().applyLocation(
            StorageAreaUpdate(StorageArea.SYNC_INBOX, StorageLocation(inbox.absolutePath)),
        )
        get<SyncInboxPreferencesRepository>().setSyncInboxEnabled(true)
        return inbox.resolve("note.md").apply { writeText(text) }
    }
}

private suspend fun SyncInboxRepository.review() =
    sync(UnifiedSyncOperation.MANUAL_SYNC).shouldBeInstanceOf<UnifiedSyncResult.Review>().review

private suspend fun SyncInboxRepository.choose(review: SyncReviewSession, choice: SyncReviewResolutionChoice) =
    resolveReview(SyncReviewResolution(perItemChoices = mapOf(review.items.single().relativePath to choice)), review)

private class LostAcknowledgement(
    private val durable: StoreMemoCreator,
    private val failure: Exception = IOException("acknowledgement lost after durable write"),
) : StoreMemoCreator {
    private var lost = false

    override fun createMemo(request: StoreMemoCreate, onAccepted: (String) -> Unit): StoreCreatedMemo {
        val created = durable.createMemo(request, onAccepted)
        if (!lost) {
            lost = true
            throw failure
        }
        return created
    }
}
