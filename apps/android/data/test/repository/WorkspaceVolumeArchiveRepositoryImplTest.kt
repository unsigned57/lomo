package com.lomo.data.repository

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.lomo.data.engine.CapabilityRegistry
import com.lomo.data.engine.CapabilityRegistryException
import com.lomo.data.engine.ManagedEngineSession
import com.lomo.data.engine.SafCapabilityGrant
import com.lomo.data.testing.documentProviderApi
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest

class WorkspaceVolumeArchiveRepositoryImplTest : FunSpec() {
    init {
        documentProviderApi(Uri::class, DocumentFile::class)

        test("given independent media roots when backed up then file count survives grant revocation") {
            runTest {
                val archive = volumeArchiveFixture()
                var tokens = emptyList<String>()
                every { archive.engine.exportArchiveFolder(any(), any(), emptyList(), false) } answers {
                    tokens = secondArg()
                    tokens.map {
                        archive.registry.resolve(
                            it,
                        ).shouldBeInstanceOf<SafCapabilityGrant>().treeUri
                    } shouldBe
                        MEDIA_ROOTS
                    3uL
                }

                archive.repository.backupToFolder(BACKUP_TREE, null, false).fileCount shouldBe 3L
                tokens.size shouldBe MEDIA_ROOTS.size
                tokens.forEach { token -> shouldThrow<CapabilityRegistryException> { archive.registry.resolve(token) } }
            }
        }

        test("given a native backup failure when unwound then grants are revoked and failure is preserved") {
            runTest {
                val archive = volumeArchiveFixture()
                var tokens = emptyList<String>()
                val failure = IllegalStateException("media changed during backup")
                every { archive.engine.exportArchiveFolder(any(), any(), emptyList(), false) } answers {
                    tokens = secondArg()
                    throw failure
                }
                every { archive.directory.delete() } returns true

                shouldThrow<IllegalStateException> {
                    archive.repository.backupToFolder(BACKUP_TREE, null, false)
                } shouldBe failure
                tokens.size shouldBe MEDIA_ROOTS.size
                tokens.forEach { token -> shouldThrow<CapabilityRegistryException> { archive.registry.resolve(token) } }
            }
        }
    }
}

private data class VolumeArchiveFixture(
    val repository: WorkspaceVolumeArchiveRepositoryImpl,
    val engine: ManagedEngineSession,
    val registry: CapabilityRegistry,
    val directory: DocumentFile,
)

private fun volumeArchiveFixture(): VolumeArchiveFixture {
    val context = mockk<Context>()
    every { context.contentResolver } returns mockk()
    val parent = mockk<DocumentFile>()
    val directory = mockk<DocumentFile>()
    val selected = mockk<Uri>()
    every { Uri.parse(BACKUP_TREE) } returns selected
    every { DocumentFile.fromTreeUri(context, selected) } returns parent
    every { parent.isDirectory } returns true
    every { parent.createDirectory(any()) } returns directory
    val registry = CapabilityRegistry()
    val engine = mockk<ManagedEngineSession>()
    every { engine.mount } returns kotlinx.coroutines.flow.MutableStateFlow(
        com.lomo.domain.model.WorkspaceMount.Opening.copy(
            attachments = com.lomo.domain.model.WorkspaceAttachmentDirectories(
                com.lomo.domain.model.StorageLocation(MEDIA_ROOTS.first()),
                com.lomo.domain.model.StorageLocation(MEDIA_ROOTS.last()),
            ),
        ),
    )
    val repository = WorkspaceVolumeArchiveRepositoryImpl(
        context,
        engine,
        registry,
        DispatcherProvider(Dispatchers.Unconfined),
    )
    return VolumeArchiveFixture(repository, engine, registry, directory)
}

private const val BACKUP_TREE = "content://test.provider/tree/backup"
private val MEDIA_ROOTS = listOf("content://test.provider/tree/images", "content://test.provider/tree/voice")
