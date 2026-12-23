package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeEngineDiagnosticsRecorder
import com.lomo.domain.model.SealedBackup
import com.lomo.domain.repository.MigrationArchiveRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.repository.WorkspaceVolumeArchiveRepository
import com.lomo.domain.usecase.MigrationArchiveSummary
import com.lomo.domain.usecase.MigrationPasswordException
import com.lomo.domain.usecase.MigrationSettingsSummary
import com.lomo.domain.usecase.MigrationUseCase
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsMigrationActionsTest : AppFunSpec() {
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
): SettingsMigrationActions = SettingsMigrationActions(
    scope = scope,
    migration = MigrationUseCase(
        repository = repository,
        workspaceStateResolver = workspaceStateResolver,
        archives = repository,
    ),
    errorMapper = SettingsOperationErrorMapper(FakeEngineDiagnosticsRecorder()),
)

internal class FakeMigrationArchiveRepository(private val settingsImportFailure: Throwable? = null) :
    MigrationArchiveRepository,
    WorkspaceVolumeArchiveRepository {
    override suspend fun backupToFolder(
        treeUri: String,
        sealed: SealedBackup?,
        compressText: Boolean,
    ): MigrationArchiveSummary = error("unexpected folder backup")

    override suspend fun restoreFromFolder(treeUri: String): MigrationArchiveSummary =
        error("unexpected folder restore")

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

internal class FakeWorkspaceStateResolver : WorkspaceStateResolver {
    var rebuildCallCount = 0

    override suspend fun refreshMemos() {
        rebuildCallCount += 1
    }
}
