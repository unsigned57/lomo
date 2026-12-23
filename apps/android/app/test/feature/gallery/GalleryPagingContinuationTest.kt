package com.lomo.app.feature.gallery

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.MemoCollectionFixture
import com.lomo.app.testing.collectionMemo
import com.lomo.app.testing.fakes.FakeMarkdownWorkspaceRepository
import com.lomo.app.testing.homeScreen
import com.lomo.app.testing.present
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceAttachmentDirectories
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class GalleryPagingContinuationTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()

    init {
        extension(MainDispatcherExtension(dispatcher))

        test("reordered mosaic bands reach the oldest photo even when Markdown is unavailable") {
            runTest(dispatcher) {
                val library = MemoCollectionFixture()
                val photos = List(113) { index ->
                    collectionMemo("memo-$index", "#trip **day $index**").copy(
                        imageUrls = listOf("images/photo-$index.jpg", "https://cdn.example.com/$index.jpg"),
                    )
                }
                library.store.setActiveMemos(photos)
                library.engine.publishAttachments(WorkspaceAttachmentDirectories(images = StorageLocation("/pictures")))
                val graph = library.startHome(this, dispatcher) {
                    single<MarkdownWorkspaceRepository> {
                        FakeMarkdownWorkspaceRepository(onRender = { error("no Markdown service") })
                    }
                }
                val home = homeScreen(graph)
                val grid = present(home.galleryPagedUiItems, dispatcher)
                runCurrent()
                advanceUntilIdle()
                runCurrent()

                while (grid.size < photos.size) {
                    val loaded = grid.snapshot().items
                    val indexById = loaded.withIndex().associate { it.value.memoId to it.index }
                    // The last source item can appear before another tile on screen.
                    val band = GalleryMosaicLayout(
                        tiles = listOf(loaded.last(), loaded.first()).map { photo ->
                            GalleryMosaicTile(
                                photo.memoId,
                                photo.imageUrls.first(),
                                GalleryAspectKind.Square,
                                1f,
                                0,
                                0,
                                4,
                                4,
                            )
                        }.toImmutableList(),
                        rowCount = 4,
                    )
                    grid[galleryBandPagingIndex(band, indexById)]
                    runCurrent()
                    (grid.size > loaded.size) shouldBe true
                }
                val images = grid.snapshot().items
                images.map { it.memoId } shouldBe photos.map { it.id }
                images.first().imageUrls shouldBe listOf("/pictures/photo-0.jpg", "https://cdn.example.com/0.jpg")
                images.last().imageUrls shouldBe listOf("/pictures/photo-112.jpg", "https://cdn.example.com/112.jpg")
            }
        }
    }
}
