package com.lomo.app.feature.main

import com.lomo.app.provider.MediaLocations
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeMarkdownWorkspaceRepository
import com.lomo.app.testing.fakes.emptyRenderDocument
import com.lomo.app.testing.fakes.testMemoUiMapper
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoContentKind
import com.lomo.domain.model.MemoPreviewRenderRequest
import com.lomo.domain.model.MemoPreviewRenderState
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest

class MemoUiMapperTest : AppFunSpec() {
    private val mapper = testMemoUiMapper()

    init {
        test("a card displays the preview and tags without exposing the journal header") {
            runTest {
                val row = memo(
                    content = "**Launch** #work",
                    tags = listOf("work"),
                    contentKind = MemoContentKind.Preview,
                )
                    .copy(
                        previewRenderState = MemoPreviewRenderState.Ready(emptyRenderDocument("Launch #work")),
                        imageUrls = listOf("images/a.png"),
                    )
                val card = mapper.mapToUiModel(row, null, null, MediaLocations())
                card.processedContent shouldBe "**Launch** #work"
                card.renderDocument.plainText shouldBe "Launch #work"
                card.tags shouldBe listOf("work")
                card.imageUrls shouldBe listOf("images/a.png")
            }
        }

        test("editing the body replaces the displayed text") {
            runTest {
                val first = memo(content = "first body")
                val initial = mapper.mapToUiModel(first, null, null, MediaLocations())
                val updated =
                    mapper.mapToUiModel(first.copy(content = "second body"), null, null, MediaLocations())

                initial.renderDocument.plainText shouldBe "first body"
                updated.renderDocument.plainText shouldBe "second body"
            }
        }

        test("a batch preserves order and both versions of the same memo") {
            runTest {
                val memos = buildList {
                    add(memo(id = "a", content = "alpha", contentRevision = 1L))
                    repeat(64) { add(memo(id = "memo-$it", content = "note $it")) }
                    add(memo(id = "a", content = "revised", contentRevision = 2L))
                }
                val models = mapper.mapToUiModels(memos, null, null, MediaLocations())
                models.map { it.memo.id } shouldBe memos.map { it.id }
                models.map { it.renderDocument.plainText } shouldBe memos.map { it.content }
            }
        }

        test("given preview and full facts for one revision when cached mapping runs then bodies do not alias") {
            runTest {
                val preview = memo(
                    content = "preview",
                    contentRevision = 7L,
                    fileFingerprint = "fp",
                    contentKind = MemoContentKind.Preview,
                )
                val full = memo(
                    content = "preview plus the complete body",
                    contentRevision = 7L,
                    fileFingerprint = "fp",
                )

                mapper.mapToUiModel(preview, null, null, MediaLocations())
                val fullModel = mapper.mapToUiModel(full, null, null, MediaLocations())

                fullModel.renderDocument.plainText shouldBe "preview plus the complete body"
            }
        }

        test("a short preview offers expansion only when the body has more characters") {
            runTest {
                val text = "short preview"
                for ((count, expand) in listOf(null to false, text.length.toLong() to false, 900L to true)) {
                    val preview = memo(
                        content = text,
                        contentKind = MemoContentKind.Preview,
                        projectedCharCount = count,
                    )
                    val card = mapper.mapToUiModel(preview, null, null, MediaLocations())
                    card.shouldShowExpand shouldBe expand
                    card.collapsedSummary shouldBe ""
                }
            }
        }

        test("changing the photo directory updates the same card and a remount discards the prior rendering") {
            runTest {
                var generation = 1L
                val cards = MemoUiMapper(
                    markdownWorkspaceRepository = FakeMarkdownWorkspaceRepository {
                        emptyRenderDocument("Mounted library $generation")
                    },
                    workspaceAuthorityProvider = { WorkspaceAuthority("library", generation, 10uL) },
                )
                val note = memo(content = "photo ![](images/pic.png)", contentRevision = 4L)
                    .copy(imageUrls = listOf("images/pic.png"))
                suspend fun show(directory: String) = cards.mapToUiModel(note, "/vault", directory, MediaLocations())

                show("/photos").imageUrls shouldBe listOf("/photos/pic.png")
                val moved = show("/other")
                moved.imageUrls shouldBe listOf("/other/pic.png")
                moved.renderDocument.plainText shouldBe "Mounted library 1"
                generation = 2L
                show("/other").renderDocument.plainText shouldBe "Mounted library 2"
            }
        }

        test("preloaded and batched previews remain readable without a per-note renderer") {
            runTest {
                val previews = object : MarkdownWorkspaceRepository {
                    override suspend fun loadMemoPreviews(requests: List<MemoPreviewRenderRequest>) =
                        mapOf("second" to emptyRenderDocument("Batch"))

                    override fun renderMarkdown(content: String): MarkdownRenderDocument = error("offline")
                }
                val ready = memo("first", "**Ready**", contentRevision = 2L, contentKind = MemoContentKind.Preview)
                    .copy(previewRenderState = MemoPreviewRenderState.Ready(emptyRenderDocument("Ready")))
                val batch = memo("second", "**Batch**", contentRevision = 3L, contentKind = MemoContentKind.Preview)
                val cards = testMemoUiMapper(previews).mapToUiModels(listOf(ready, batch), null, null, MediaLocations())
                cards.map { it.renderDocument.plainText } shouldBe listOf("Ready", "Batch")
            }
        }
    }
}

private fun memo(
    id: String = "memo-1",
    content: String,
    tags: List<String> = emptyList(),
    contentRevision: Long? = null,
    fileFingerprint: String? = null,
    contentKind: MemoContentKind = MemoContentKind.Full,
    projectedCharCount: Long? = null,
): Memo = Memo(
    id = id,
    timestamp = 1_700_000_000_000L,
    content = content,
    rawContent = "- 10:00 $content",
    dateKey = "2026_03_27",
    tags = tags,
    contentRevision = contentRevision,
    fileFingerprint = fileFingerprint,
    contentKind = contentKind,
    projectedCharCount = projectedCharCount,
)
