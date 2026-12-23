package com.lomo.domain.usecase

import com.lomo.domain.repository.MigrationArchiveRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.repository.WorkspaceVolumeArchiveRepository
import java.io.InputStream

data class MigrationArchiveSummary(
    val noteCount: Int = 0,
    val trashCount: Int = 0,
    val imageCount: Int = 0,
    val voiceCount: Int = 0,
    val fileCount: Long? = null,
)

data class MigrationSettingsSummary(val settingCount: Int = 0, val sensitiveSettingCount: Int = 0)

class MigrationPasswordException(
    message: String = "Unable to decrypt migration settings with the supplied password",
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * The encrypted settings envelope is malformed, oversized, or written by an envelope
 * version/KDF/cipher this build does not produce — a file-format failure that is deliberately
 * distinct from [MigrationPasswordException] so callers can tell "bad file" from "bad password".
 */
class MigrationEnvelopeException(message: String, cause: Throwable? = null) : Exception(message, cause)

class MigrationUseCase(
    private val repository: MigrationArchiveRepository,
    private val workspaceStateResolver: WorkspaceStateResolver,
    archives: WorkspaceVolumeArchiveRepository,
) : MigrationArchiveRepository by repository,
    WorkspaceVolumeArchiveRepository by archives {
    override suspend fun importAllNotesArchive(input: InputStream): MigrationArchiveSummary {
        val summary = repository.importAllNotesArchive(input)
        workspaceStateResolver.refreshMemos()
        return summary
    }
}
