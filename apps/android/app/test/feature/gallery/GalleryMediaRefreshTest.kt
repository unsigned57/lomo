package com.lomo.app.feature.gallery

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.MemoCollectionFixture
import com.lomo.app.testing.collectionMemo
import com.lomo.app.testing.homeScreen
import com.lomo.app.testing.present
import com.lomo.domain.model.ImagePreview
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceAttachmentDirectories
import com.lomo.domain.repository.ImagePreviewRepository
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class GalleryMediaRefreshTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()

    init {
        extension(MainDispatcherExtension(dispatcher))

        test("a photo follows its selected directory from staging through publication and reopening") {
            runTest(dispatcher) {
                val library = MemoCollectionFixture()
                val path = "images/photo.jpg"
                val remote = "https://images.example/recent.jpg"
                val stage = "file:///stage/photo.jpg"
                val published = "content://provider/final-photo.jpg"
                val photos = WorkspaceAttachmentDirectories(images = StorageLocation("content://provider/tree/photos"))
                library.store.setActiveMemos(listOf(collectionMemo("photo").copy(imageUrls = listOf(path, remote))))
                val graph = library.startHome(this, dispatcher) {
                    single<ImagePreviewRepository> {
                        ImagePreviewRepository { location, _ ->
                            when (location.raw) {
                                stage -> ImagePreview("stage", 90, 180, ByteArray(0), ByteArray(0))
                                published -> ImagePreview("final", 240, 120, ByteArray(0), ByteArray(0))
                                else -> null
                            }
                        }
                    }
                }

                fun openGallery() = present(homeScreen(graph).galleryPagedUiItems, dispatcher)
                val gallery = openGallery()
                fun current(): GalleryUiItem {
                    runCurrent()
                    return gallery.snapshot().items.single()
                }

                library.media.setImageLocations(mapOf(MediaEntryId(path) to StorageLocation(stage)))
                current().imageUrls shouldBe listOf(path, remote)
                library.engine.publishAttachments(photos)
                current().imageUrls shouldBe listOf(stage, remote)
                current().primaryImageGeometry?.aspectRatio shouldBe 0.5f

                library.media.setImageLocations(mapOf(MediaEntryId(path) to StorageLocation(published)))
                current().imageUrls shouldBe listOf(published, remote)
                current().primaryImageGeometry?.aspectRatio shouldBe 2f
                val reopened = openGallery()
                runCurrent()
                reopened.snapshot().items.single().imageUrls shouldBe listOf(published, remote)

                library.engine.publishAttachments(WorkspaceAttachmentDirectories())
                current().imageUrls shouldBe listOf(path, remote)
                current().primaryImageGeometry shouldBe null
            }
        }
    }
}
