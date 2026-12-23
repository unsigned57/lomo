package com.lomo.data.source

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.lomo.data.repository.DirectorySettingsRepositoryImpl
import com.lomo.data.testing.documentProviderApi
import com.lomo.data.testing.testLomoDataStore
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class SelectedDirectoryDisplayNameTest :
    FunSpec({
        documentProviderApi(Uri::class, DocumentFile::class, DocumentsContract::class)
        for ((type, name) in listOf(StorageArea.IMAGE to "images", StorageArea.VOICE to "voice")) {
            test("given selected $name child when its display name is observed then its grant parent is not shown") {
                runTest {
                    val store = testLomoDataStore(backgroundScope)
                    with(DirectoryDisplayNameFixture(name)) {
                        val directories = DirectorySettingsRepositoryImpl(context, store, DispatcherProvider.Default)
                        store.updateLocation(StorageAreaUpdate(type, StorageLocation(childRaw)))
                        directories.observeDisplayName(type).first() shouldBe name
                        store.updateLocation(StorageAreaUpdate(type, StorageLocation(treeRaw)))
                        directories.observeDisplayName(type).first() shouldBe "library"
                    }
                }
            }
        }
    })

private class DirectoryDisplayNameFixture(name: String) {
    val context = mockk<Context>()
    val treeRaw = "content://provider/tree/library"
    val childRaw = "$treeRaw/document/library%2F$name"

    init {
        val treeUri = mockk<Uri>()
        val childUri = mockk<Uri>()
        val tree = mockk<DocumentFile>()
        val child = mockk<DocumentFile>()
        every { Uri.parse(treeRaw) } returns treeUri
        every { Uri.parse(childRaw) } returns childUri
        every { DocumentsContract.isDocumentUri(context, childUri) } returns true
        every { DocumentsContract.isDocumentUri(context, treeUri) } returns false
        every { DocumentFile.fromTreeUri(context, any()) } returns tree
        every { DocumentFile.fromSingleUri(context, childUri) } returns child
        every { tree.name } returns "library"
        every { child.name } returns name
    }
}
