package com.lomo.data.repository

import android.content.ContentResolver
import android.content.Context
import android.os.Build
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.lomo.data.engine.WorkspaceLayoutBridge
import com.lomo.data.engine.selectedSafDocumentId
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceLayoutHealth
import com.lomo.domain.model.WorkspaceLayoutMigrationPhase
import com.lomo.domain.model.WorkspaceLayoutMigrationProgress
import com.lomo.domain.repository.WorkspaceLayoutRepository
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.withContext
import timber.log.Timber

internal class WorkspaceLayoutRepositoryImpl(
    private val context: Context,
    private val engine: WorkspaceLayoutBridge,
    private val dispatchers: DispatcherProvider,
) : WorkspaceLayoutRepository {
    override suspend fun inspect(): WorkspaceLayoutHealth = withContext(dispatchers.io) { currentLayout() }

    override suspend fun chooseInitial(sharded: Boolean) = withContext(dispatchers.io) {
        engine.chooseInitialLayout(sharded)
    }

    override suspend fun migrate(): WorkspaceLayoutHealth = withContext(dispatchers.io) {
        engine.migrateWorkspaceLayout(::safAvailableBytes)
        currentLayout()
    }

    override suspend fun migrationProgress(): WorkspaceLayoutMigrationProgress = withContext(dispatchers.io) {
        val dto = engine.workspaceLayoutMigrationProgress() ?: return@withContext WorkspaceLayoutMigrationProgress()
        WorkspaceLayoutMigrationProgress(
            phase = WorkspaceLayoutMigrationPhase.fromCode(dto.phase.toInt()),
            completed = dto.completed.toLong(),
            total = dto.total.toLong(),
        )
    }

    private fun currentLayout(): WorkspaceLayoutHealth = engine.workspacePhysicalLayout().let { layout ->
        WorkspaceLayoutHealth(
            layout.canChoose,
            layout.sharded,
            layout.rootJournals.toLong(),
            layout.flatImages.toLong(),
            layout.shouldMigrate,
        )
    }

    private fun safAvailableBytes(location: StorageLocation): ULong? {
        val uri = location.raw.toUri()
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        val authority = checkNotNull(uri.authority) { "SAF tree requires a provider authority" }
        val provider = authority.substringAfter('@')
        val selected = selectedSafDocumentId(location.raw, uri)
        val volumeId = selected.substringBefore(':')
        if (provider == EXTERNAL_STORAGE_PROVIDER && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val storage = context.getSystemService(StorageManager::class.java)
            val volume = storage.storageVolumes.find {
                if (it.isPrimary) volumeId == "primary" else it.uuid.equals(volumeId, ignoreCase = true)
            }
            volume?.directory?.let { directory ->
                try {
                    return StatFs(directory.path).availableBytes.toULong()
                } catch (unavailable: IllegalArgumentException) {
                    Timber.d(unavailable, "Workspace volume capacity is unavailable")
                }
            }
        }
        return readProviderCapacity(authority, selected, volumeId.takeIf { provider == EXTERNAL_STORAGE_PROVIDER })
    }

    private fun readProviderCapacity(authority: String, selected: String, localVolumeId: String?): ULong? {
        val root = DocumentsContract.Root.COLUMN_ROOT_ID
        val document = DocumentsContract.Root.COLUMN_DOCUMENT_ID
        val capacity = DocumentsContract.Root.COLUMN_AVAILABLE_BYTES
        return context.contentResolver.query(
            DocumentsContract.buildRootsUri(authority),
            arrayOf(root, document, capacity),
            null,
            null,
            null,
        )?.use { cursor ->
            val capacityIndex = cursor.getColumnIndex(capacity)
            if (capacityIndex == -1) return@use null
            val rootIndex = cursor.getColumnIndexOrThrow(root)
            val documentIndex = cursor.getColumnIndexOrThrow(document)
            while (cursor.moveToNext()) {
                if (cursor.getString(documentIndex) == selected ||
                    (localVolumeId != null && cursor.getString(rootIndex).equals(localVolumeId, ignoreCase = true))
                ) {
                    return@use if (cursor.isNull(capacityIndex)) {
                        null
                    } else {
                        cursor.getLong(capacityIndex).takeIf { it >= 0 }?.toULong()
                    }
                }
            }
            null
        }
    }

    private companion object {
        const val EXTERNAL_STORAGE_PROVIDER = "com.android.externalstorage.documents"
    }
}
