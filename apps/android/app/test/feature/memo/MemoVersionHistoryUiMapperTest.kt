package com.lomo.app.feature.memo

import com.lomo.app.provider.MediaLocations
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeMarkdownWorkspaceRepository
import com.lomo.app.testing.fakes.emptyRenderDocument
import com.lomo.domain.model.MemoRevision
import com.lomo.domain.model.MemoRevisionLifecycleState
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MemoVersionHistoryUiMapperTest : AppFunSpec() {
    private val mapper = MemoVersionHistoryUiMapper(FakeMarkdownWorkspaceRepository())

    init {
        test("the history list follows additions and removals in display order") {
            val revisions = listOf(rev("r1", "a"), rev("r2", "b"))
            val models = mapper.mapToUiModels(revisions, null, null, MediaLocations())
            models.map { it.revision.revisionId } shouldBe listOf("r1", "r2")
            models.map { (it.preview as MemoVersionPreview.Rendered).document.plainText } shouldBe listOf("a", "b")
            val remaining = mapper.mapToUiModels(revisions.drop(1), null, null, MediaLocations())
            remaining.single().revision.revisionId shouldBe "r2"
        }

        test("given one revision beyond the render budget when mapped then every revision stays listed") {
            val oversized = "oversized body"
            val failing =
                MemoVersionHistoryUiMapper(
                    FakeMarkdownWorkspaceRepository(
                        onRender = { content ->
                            if (content == oversized) {
                                throw com.lomo.domain.model.markdown.MarkdownRenderContractException(
                                    "render_document_too_large",
                                    "RenderDocumentV1 exceeds the 8192 node limit",
                                )
                            }
                        },
                    ),
                )
            val models =
                io.kotest.assertions.throwables.shouldNotThrowAny {
                    failing.mapToUiModels(
                        listOf(rev("big", oversized), rev("small", "b")),
                        null,
                        null,
                        MediaLocations(),
                    )
                }
            models.map { it.revision.revisionId } shouldBe listOf("big", "small")
            models.map { it.preview } shouldBe
                listOf(
                    MemoVersionPreview.Unavailable("render_document_too_large"),
                    MemoVersionPreview.Rendered(emptyRenderDocument("b")),
                )
        }

        test("clearing history while loading keeps old workspace previews out of the next library") {
            runTest {
                val loading = CountDownLatch(1)
                val release = CountDownLatch(1)
                val active = AtomicReference("First library")
                val history = MemoVersionHistoryUiMapper(
                    FakeMarkdownWorkspaceRepository {
                        val snapshot = active.get()
                        if (snapshot == "First library") {
                            loading.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        emptyRenderDocument(snapshot)
                    },
                )
                fun visible(): String {
                    val row = history.mapToUiModels(listOf(rev("r1", "body")), null, null, MediaLocations()).single()
                    return (row.preview as MemoVersionPreview.Rendered).document.plainText
                }

                val old = async(Dispatchers.Default) { visible() }
                try {
                    loading.await(5, TimeUnit.SECONDS) shouldBe true
                    active.set("Next library")
                    history.clear()
                } finally {
                    release.countDown()
                }
                old.await()
                visible() shouldBe "Next library"
                active.set("Third library")
                history.clear()
                visible() shouldBe "Third library"
            }
        }
    }
}

private fun rev(id: String, content: String): MemoRevision = MemoRevision(
    revisionId = id,
    memoId = "m1",
    createdAt = 1L,
    lifecycleState = MemoRevisionLifecycleState.ACTIVE,
    memoContent = content,
    isCurrent = true,
)
