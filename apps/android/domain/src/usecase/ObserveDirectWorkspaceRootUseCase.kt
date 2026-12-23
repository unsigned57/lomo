package com.lomo.domain.usecase

import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.repository.EngineReadinessRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File

/**
 * Observes the mounted Direct filesystem workspace root path for writable Rust-backed sync surfaces.
 *
 * Non-writable mounts (Opening, ReadOnlyRecovery, Retained/Revalidating) and SAF / content roots
 * map to null so remote sync polls stay idle until the Direct workspace is verified ready.
 */
class ObserveDirectWorkspaceRootUseCase(private val engineReadinessRepository: EngineReadinessRepository) {
    fun current(): String? = currentSession()?.root

    fun observe(): Flow<String?> = sessions().map { it?.root }.distinctUntilChanged()

    internal fun currentSession(): DirectWorkspace? = directWorkspaceOf(engineReadinessRepository.mount.value)

    internal fun sessions(): Flow<DirectWorkspace?> = engineReadinessRepository.mount
        .map(::directWorkspaceOf)
        .distinctUntilChanged()

    private fun directWorkspaceOf(mount: WorkspaceMount): DirectWorkspace? {
        val raw = mount.location?.takeIf { mount.admitsProjectionWrites }?.raw
        return when {
            raw.isNullOrBlank() -> null
            raw.startsWith("content:", ignoreCase = true) -> null
            else -> DirectWorkspace(File(raw).absolutePath, checkNotNull(mount.authority).generation)
        }
    }
}

internal data class DirectWorkspace(val root: String, val generation: Long)
