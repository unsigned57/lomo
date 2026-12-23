package com.lomo.app.testing.fakes

import com.lomo.domain.model.DerivedIndexRebuildSummary
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.RecoveryDiagnosticReport
import com.lomo.domain.model.RecoveryWorkspaceKind
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceAttachmentDirectories
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.model.canRebuildDerivedIndex
import com.lomo.domain.model.toDiagnosticReport
import com.lomo.domain.repository.EngineReadinessRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class FakeEngineReadinessRepository(initial: EngineReadiness = EngineReadiness.Ready) : EngineReadinessRepository {
    private val _readiness = MutableStateFlow(initial)
    private val _activeWorkspaceLocation = MutableStateFlow<StorageLocation?>(null)
    private val _workspaceAuthority =
        MutableStateFlow<WorkspaceAuthority?>(
            WorkspaceAuthority(workspaceId = "fake-workspace", generation = 0, projectionRevision = 0uL),
        )
    private val _projectionFreshness =
        MutableStateFlow<ProjectionFreshness>(ProjectionFreshness.Verified(0uL))
    private val _mount =
        MutableStateFlow(
            WorkspaceMount(
                readiness = initial,
                location = null,
                authority = _workspaceAuthority.value,
                freshness = _projectionFreshness.value,
            ),
        )
    override val readiness: StateFlow<EngineReadiness> = _readiness.asStateFlow()
    override val mount: StateFlow<WorkspaceMount> = _mount.asStateFlow()
    override val activeWorkspaceLocation: StateFlow<StorageLocation?> =
        _activeWorkspaceLocation.asStateFlow()
    override val workspaceAuthority: StateFlow<WorkspaceAuthority?> =
        _workspaceAuthority.asStateFlow()
    override val projectionFreshness: StateFlow<ProjectionFreshness> =
        _projectionFreshness.asStateFlow()
    var activateCount: Int = 0
        private set
    var clearCount: Int = 0
        private set
    var diagnosticExportCount: Int = 0
        private set
    var derivedIndexRebuildCount: Int = 0
        private set
    var lastActivated: StorageLocation? = null
        private set
    var engineStartRequests: Int = 0
        private set

    fun publish(value: EngineReadiness) {
        _readiness.value = value
        republishMount()
    }

    fun publishAttachments(directories: WorkspaceAttachmentDirectories) {
        _mount.value = _mount.value.copy(attachments = directories)
    }

    fun publishProjectionFreshness(value: ProjectionFreshness) {
        _projectionFreshness.value = value
        republishMount()
    }

    fun clearAuthority() {
        _workspaceAuthority.value = null
        republishMount()
    }

    private fun republishMount() {
        _mount.value =
            WorkspaceMount(
                readiness = _readiness.value,
                location = _activeWorkspaceLocation.value,
                authority = _workspaceAuthority.value,
                freshness = _projectionFreshness.value,
            )
    }

    override suspend fun resnapshot() = Unit

    override suspend fun requestEngineStart(): EngineReadiness {
        engineStartRequests += 1
        return readiness.value
    }

    override suspend fun createRecoveryDiagnosticReport(): RecoveryDiagnosticReport {
        diagnosticExportCount += 1
        val recovery = readiness.value as? EngineReadiness.ReadOnlyRecovery
            ?: error("fake is not in recovery")
        return recovery.toDiagnosticReport(workspaceKind())
    }

    override suspend fun rebuildDerivedIndex(): DerivedIndexRebuildSummary {
        derivedIndexRebuildCount += 1
        val recovery = readiness.value as? EngineReadiness.ReadOnlyRecovery
            ?: error("fake is not in recovery")
        require(recovery.canRebuildDerivedIndex())
        _readiness.value = EngineReadiness.Ready
        republishMount()
        return DerivedIndexRebuildSummary(0uL, 0uL, 0uL, 0uL, 1uL)
    }

    private fun workspaceKind(): RecoveryWorkspaceKind = when (val location = activeWorkspaceLocation.value?.raw) {
        null -> RecoveryWorkspaceKind.NONE
        else -> if (location.startsWith("content://")) RecoveryWorkspaceKind.SAF else RecoveryWorkspaceKind.DIRECT
    }

    override suspend fun activateWorkspace(
        location: StorageLocation,
        mediaChange: com.lomo.domain.model.MediaDirectoryChange?,
    ) {
        activateCount += 1
        lastActivated = location
        _activeWorkspaceLocation.value = location
        _workspaceAuthority.value =
            WorkspaceAuthority(
                workspaceId = location.raw,
                generation = activateCount.toLong(),
                projectionRevision = activateCount.toULong(),
            )
        _projectionFreshness.value = ProjectionFreshness.Verified(activateCount.toULong())
        _readiness.value = EngineReadiness.Ready
        republishMount()
    }

    override suspend fun clearWorkspace() {
        clearCount += 1
        lastActivated = null
        _activeWorkspaceLocation.value = null
        _workspaceAuthority.value = null
        _projectionFreshness.value = ProjectionFreshness.Unavailable
        _readiness.value = EngineReadiness.AwaitingWorkspaceSelection
        republishMount()
    }
}
