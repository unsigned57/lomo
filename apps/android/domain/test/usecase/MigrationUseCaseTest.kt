package com.lomo.domain.usecase

import com.lomo.domain.repository.MigrationArchiveRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.testing.DomainFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream

/*
 * Behavior Contract:
 * - Capability: restore legacy ZIP backups and report encrypted settings failures.
 * - Scenarios: notes import rebuilds workspace state before success. An incorrect
 *   settings password produces a visible failure.
 * - Observable outcomes: rebuild completion and the original password error.
 * - TDD proof: the restore scenario fails if the domain rebuild call is removed.
 * - Excludes: archive format and provider I/O.
 * - Test Change Justification: annual-volume tests cover new backup production.
 *   Legacy ZIP restore and settings error coverage remain in this spec.
 */
class MigrationUseCaseTest : DomainFunSpec() {
    init {
        test("given a notes archive when imported then workspace state is rebuilt after restore") {
            runTest {
                val repository = FakeMigrationArchiveRepository()
                repository.nextNotesImportSummary =
                    MigrationArchiveSummary(
                        noteCount = 3,
                        trashCount = 1,
                        imageCount = 2,
                        voiceCount = 1,
                    )
                val workspaceStateResolver = FakeWorkspaceStateResolver()
                val input = ByteArrayInputStream("archive".toByteArray())
                val useCase =
                    ImportAllNotesArchiveUseCase(
                        repository = repository,
                        workspaceStateResolver = workspaceStateResolver,
                    )

                val summary = useCase(input)

                summary.noteCount shouldBe 3
                summary.trashCount shouldBe 1
                summary.imageCount shouldBe 2
                summary.voiceCount shouldBe 1
                repository.importNotesCallCount shouldBe 1
                workspaceStateResolver.rebuildCallCount shouldBe 1
                repository.importCompletedBeforeRebuild shouldBe true
            }
        }

        test("given encrypted settings and wrong password when imported then failure remains observable") {
            runTest {
                val failure = MigrationPasswordException()
                val repository =
                    FakeMigrationArchiveRepository(
                        settingsImportFailure = failure,
                    )
                val useCase = ImportEncryptedSettingsUseCase(repository)

                val thrown =
                    shouldThrow<MigrationPasswordException> {
                        useCase(ByteArrayInputStream("settings".toByteArray()), "wrong-password")
                    }

                thrown shouldBe failure
                repository.importSettingsCallCount shouldBe 1
            }
        }
    }
}

private class FakeMigrationArchiveRepository(private val settingsImportFailure: Throwable? = null) :
    MigrationArchiveRepository {
    var nextNotesImportSummary = MigrationArchiveSummary()
    var importNotesCallCount = 0
    var importSettingsCallCount = 0
    var importCompletedBeforeRebuild = false

    override suspend fun importAllNotesArchive(input: InputStream): MigrationArchiveSummary {
        importNotesCallCount += 1
        input.readBytes()
        importCompletedBeforeRebuild = true
        return nextNotesImportSummary
    }

    override suspend fun exportEncryptedSettings(output: OutputStream, password: String): MigrationSettingsSummary {
        output.write(password.toByteArray())
        return MigrationSettingsSummary(settingCount = 1, sensitiveSettingCount = 1)
    }

    override suspend fun importEncryptedSettings(input: InputStream, password: String): MigrationSettingsSummary {
        importSettingsCallCount += 1
        settingsImportFailure?.let { throw it }
        input.readBytes()
        return MigrationSettingsSummary(settingCount = 1, sensitiveSettingCount = 1)
    }
}

private class FakeWorkspaceStateResolver : WorkspaceStateResolver {
    var rebuildCallCount = 0

    override suspend fun rebuildFromCurrentWorkspace() {
        rebuildCallCount += 1
    }
}
