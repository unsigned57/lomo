package com.lomo.domain.usecase

import com.lomo.domain.model.SealedBackup
import com.lomo.domain.repository.MigrationArchiveRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.repository.WorkspaceVolumeArchiveRepository
import com.lomo.domain.testing.DomainFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class MigrationUseCaseTest : DomainFunSpec() {
    private val archive = TestArchive()
    private var visible = "last verified"
    private val workspace = object : WorkspaceStateResolver {
        override suspend fun refreshMemos() {
            visible = archive.contents
        }
    }
    private val migration = MigrationUseCase(archive, workspace, archive)

    init {
        test("import exposes the restored workspace and returns the archive totals") {
            migration.importAllNotesArchive("restored".byteInputStream()) shouldBe
                MigrationArchiveSummary(noteCount = 3, trashCount = 1, imageCount = 2, voiceCount = 1)
            visible shouldBe "restored"
        }

        test("an interrupted restore leaves the verified workspace visible") {
            archive.interrupted = true
            shouldThrow<IOException> { migration.importAllNotesArchive("incomplete".byteInputStream()) }
            visible shouldBe "last verified"
        }

        test("a settings password error stays distinguishable from a corrupt archive") {
            shouldThrow<MigrationPasswordException> {
                migration.importEncryptedSettings("settings".byteInputStream(), "wrong")
            }
        }
    }

    private class TestArchive :
        MigrationArchiveRepository,
        WorkspaceVolumeArchiveRepository {
        var contents = "on disk"
        var interrupted = false

        override suspend fun importAllNotesArchive(input: InputStream): MigrationArchiveSummary {
            contents = input.reader().readText()
            if (interrupted) throw IOException("interrupted restore")
            return MigrationArchiveSummary(noteCount = 3, trashCount = 1, imageCount = 2, voiceCount = 1)
        }

        override suspend fun importEncryptedSettings(input: InputStream, password: String): MigrationSettingsSummary =
            throw MigrationPasswordException()

        override suspend fun exportEncryptedSettings(output: OutputStream, password: String) = error(
            "unexpected export",
        )
        override suspend fun backupToFolder(treeUri: String, sealed: SealedBackup?, compressText: Boolean) =
            error("unexpected folder backup")
        override suspend fun restoreFromFolder(treeUri: String) = error("unexpected folder restore")
    }
}
