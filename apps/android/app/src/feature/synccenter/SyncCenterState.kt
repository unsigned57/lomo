package com.lomo.app.feature.synccenter

import com.lomo.domain.model.RemoteSyncBinaryConflictFacts
import com.lomo.domain.model.RemoteSyncConflictPage
import com.lomo.domain.model.RemoteSyncConflictPath
import com.lomo.domain.model.RemoteSyncMarkdownConflictFacts
import com.lomo.domain.model.RemoteSyncOverview
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf

enum class SyncCenterPane { Overview, Conflicts, ConflictDetail, Recovery }

sealed interface SyncCenterLoadState {
    data object Idle : SyncCenterLoadState
    data object Loading : SyncCenterLoadState
    data class Failed(val message: String) : SyncCenterLoadState

    data class Ready(
        val overview: RemoteSyncOverview,
        val conflictPage: RemoteSyncConflictPage,
        val selectedPath: String? = null,
        val perPathResolutionKind: PersistentMap<String, String> = persistentMapOf(),
        val mergedDrafts: PersistentMap<String, String> = persistentMapOf(),
        val markdownDetailByPath: PersistentMap<String, RemoteSyncMarkdownConflictFacts> = persistentMapOf(),
        val binaryDetailByPath: PersistentMap<String, RemoteSyncBinaryConflictFacts> = persistentMapOf(),
        val isLoadingDetail: Boolean = false,
        val isResolving: Boolean = false,
        val lastError: String? = null,
    ) : SyncCenterLoadState {
        val selected: RemoteSyncConflictPath? get() = conflictPage.items.firstOrNull { it.path == selectedPath }
    }
}

data class SyncCenterUiState(
    internal val workspaceGeneration: Long? = null,
    val pane: SyncCenterPane = SyncCenterPane.Overview,
    val isListDetail: Boolean = false,
    val load: SyncCenterLoadState = SyncCenterLoadState.Idle,
)

sealed interface SyncCenterIntent {
    data object Refresh : SyncCenterIntent
    data object LoadMoreConflicts : SyncCenterIntent
    data class SelectConflict(val path: String) : SyncCenterIntent
    data object ClearSelection : SyncCenterIntent
    data class SetResolutionKind(val path: String, val kind: String) : SyncCenterIntent
    data class SetMergedDraft(val path: String, val draft: String) : SyncCenterIntent
    data object ApplyResolutions : SyncCenterIntent
    data object NavigateOverview : SyncCenterIntent
    data object NavigateConflicts : SyncCenterIntent
    data object NavigateRecovery : SyncCenterIntent
    data class SetListDetail(val isListDetail: Boolean) : SyncCenterIntent
    data object CancelSession : SyncCenterIntent
}
