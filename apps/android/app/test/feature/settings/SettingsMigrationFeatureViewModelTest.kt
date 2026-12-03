package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeEngineDiagnosticsRecorder
import com.lomo.domain.repository.MigrationArchiveRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.usecase.ExportEncryptedSettingsUseCase
import com.lomo.domain.usecase.ImportAllNotesArchiveUseCase
import com.lomo.domain.usecase.ImportEncryptedSettingsUseCase
import com.lomo.domain.usecase.MigrationArchiveSummary
import com.lomo.domain.usecase.MigrationPasswordException
import com.lomo.domain.usecase.MigrationSettingsSummary
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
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
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsMigrationFeatureViewModelTest : AppFunSpec() {
    init {
        test("given input stream when notes import succeeds then success state follows rebuild") {
            runTest {
                val repository = FakeMigrationArchiveRepository()
                repository.notesImportSummary =
                    MigrationArchiveSummary(
                        noteCount = 3,
                        trashCount = 1,
                        imageCount = 2,
                        voiceCount = 1,
                    )
                val workspaceStateResolver = FakeWorkspaceStateResolver()
                val feature =
                    createFeature(
                        repository = repository,
                        workspaceStateResolver = workspaceStateResolver,
                        scope = this,
                    )

                feature.importNotesArchive { ByteArrayInputStream("zip".toByteArray()) }
                advanceUntilIdle()

                repository.importNotesCallCount shouldBe 1
                workspaceStateResolver.rebuildCallCount shouldBe 1
                val success = feature.operationState.value.shouldBeInstanceOf<SettingsMigrationOperationState.Success>()
                success.kind shouldBe SettingsMigrationOperationKind.IMPORT_NOTES
                success.summary.noteCount shouldBe 3
            }
        }

        test("given wrong settings password when import fails then operation state is error") {
            runTest {
                val repository =
                    FakeMigrationArchiveRepository(
                        settingsImportFailure = MigrationPasswordException(),
                    )
                val feature = createFeature(repository = repository, scope = this)

                feature.importEncryptedSettings(
                    password = "wrong-password",
                    openInput = { ByteArrayInputStream("settings".toByteArray()) },
                )
                advanceUntilIdle()

                repository.importSettingsCallCount shouldBe 1
                val error = feature.operationState.value.shouldBeInstanceOf<SettingsMigrationOperationState.Error>()
                error.kind shouldBe SettingsMigrationOperationKind.IMPORT_SETTINGS
                error.code shouldBe "migration_password_invalid"
            }
        }
    }
}

private fun createFeature(
    repository: FakeMigrationArchiveRepository,
    workspaceStateResolver: WorkspaceStateResolver = FakeWorkspaceStateResolver(),
    scope: kotlinx.coroutines.CoroutineScope,
): SettingsMigrationFeatureViewModel = SettingsMigrationFeatureViewModel(
    scope = scope,
    importAllNotesArchiveUseCase =
    ImportAllNotesArchiveUseCase(
        repository = repository,
        workspaceStateResolver = workspaceStateResolver,
    ),
    exportEncryptedSettingsUseCase = ExportEncryptedSettingsUseCase(repository),
    importEncryptedSettingsUseCase = ImportEncryptedSettingsUseCase(repository),
    errorMapper = SettingsOperationErrorMapper(FakeEngineDiagnosticsRecorder()),
)

private class FakeMigrationArchiveRepository(private val settingsImportFailure: Throwable? = null) :
    MigrationArchiveRepository {
    var notesImportSummary = MigrationArchiveSummary()
    var importNotesCallCount = 0
    var importSettingsCallCount = 0

    override suspend fun importAllNotesArchive(input: InputStream): MigrationArchiveSummary {
        importNotesCallCount += 1
        input.readBytes()
        return notesImportSummary
    }

    override suspend fun exportEncryptedSettings(output: OutputStream, password: String): MigrationSettingsSummary {
        output.write(password.toByteArray())
        return MigrationSettingsSummary(settingCount = 2, sensitiveSettingCount = 1)
    }

    override suspend fun importEncryptedSettings(input: InputStream, password: String): MigrationSettingsSummary {
        importSettingsCallCount += 1
        settingsImportFailure?.let { throw it }
        input.readBytes()
        return MigrationSettingsSummary(settingCount = 2, sensitiveSettingCount = 1)
    }
}

private class FakeWorkspaceStateResolver : WorkspaceStateResolver {
    var rebuildCallCount = 0

    override suspend fun rebuildFromCurrentWorkspace() {
        rebuildCallCount += 1
    }
}
