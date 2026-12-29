package com.lomo.data.worker

import androidx.datastore.preferences.core.Preferences
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.lomo.data.engine.media.WorkspaceFilesystemRoot
import com.lomo.data.engine.sync.SecretMaterialSource
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.local.datastore.StoredSettings
import com.lomo.data.sync.RustSyncWorkPolicyPlanner
import com.lomo.data.sync.remoteSyncTarget
import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.GitMediaSyncProvider
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.identityField
import com.lomo.domain.model.secretField
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.withContext
import timber.log.Timber

/** WorkManager receives a destination and field names. Only the worker can acquire a secret lease. */
class RustSyncScheduler(
    workManager: Lazy<WorkManager>,
    private val dataStore: LomoDataStore,
    private val workspaceRoot: WorkspaceFilesystemRoot,
    private val policyPlanner: RustSyncWorkPolicyPlanner = RustSyncWorkPolicyPlanner(),
    private val identityMaterial: SecretMaterialSource,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) {
    private val workManager by workManager

    suspend fun reschedule() = withContext(dispatcherProvider.io) {
        val stored = dataStore.syncPreferences() ?: return@withContext
        val plan = resolveAutoSchedulePlan(stored) ?: return@withContext
        workManager.enqueueSyncScheduledWork<RustSyncWorker>(
            policyPlanner.planAutoSchedule(plan.interval),
            plan.cycleInput,
        )
        val audit = plan.backend != SyncBackendType.GIT ||
            GitMediaSyncProvider.valueOf(StoredSettings.gitMediaSyncProvider.read(stored)).usesObjectStorage
        if (audit) {
            val input = Data.Builder().putAll(plan.cycleInput)
                .putBoolean(RustSyncWorkRequest.INPUT_COLD_AUDIT, true)
                .build()
            workManager.enqueueSyncScheduledWork<RustSyncWorker>(policyPlanner.planColdAudit(), input)
        } else {
            workManager.cancelUniqueWork(RustSyncWorker.COLD_AUDIT_WORK_NAME)
        }
        Timber.d("Rust remote sync scheduled backend=%s interval=%s", plan.backend, plan.interval)
    }

    private fun resolveAutoSchedulePlan(stored: Preferences): AutoSchedulePlan? {
        val backend = SyncBackendType.fromStorageValue(StoredSettings.syncBackendType.read(stored))
        return when (backend) {
            SyncBackendType.NONE,
            SyncBackendType.INBOX,
            -> {
                cancelNow()
                null
            }

            SyncBackendType.UNKNOWN -> {
                // Unparseable selection: neither schedule nor destroy existing work.
                Timber.w("RustSyncScheduler skip reschedule: unrecognized stored backend")
                null
            }

            else -> remoteSchedulePlan(backend, stored)
        }
    }

    private fun remoteSchedulePlan(backend: SyncBackendType, stored: Preferences): AutoSchedulePlan? {
        val autoSync =
            when (backend) {
                SyncBackendType.GIT ->
                    StoredSettings.gitAutoSyncEnabled.read(stored) to StoredSettings.gitAutoSyncInterval.read(stored)

                SyncBackendType.WEBDAV ->
                    StoredSettings.webDavAutoSyncEnabled.read(
                        stored,
                    ) to StoredSettings.webDavAutoSyncInterval.read(stored)

                SyncBackendType.S3 ->
                    StoredSettings.s3AutoSyncEnabled.read(stored) to StoredSettings.s3AutoSyncInterval.read(stored)

                SyncBackendType.NONE,
                SyncBackendType.INBOX,
                SyncBackendType.UNKNOWN,
                -> error("unreachable")
            }
        val autoEnabled = autoSync.first
        val interval = autoSync.second
        if (!autoEnabled) {
            cancelNow()
            return null
        }

        val root = workspaceRoot.absolutePathOrNull().orEmpty()
        if (root.isBlank()) {
            Timber.w("RustSyncScheduler skip schedule: no Direct workspace root")
            cancelNow()
            return null
        }

        val cycleInput = cycleInput(stored, backend, root)
        if (cycleInput == null) {
            Timber.w("RustSyncScheduler skip schedule: incomplete backend config backend=%s", backend)
            cancelNow()
            return null
        }
        return AutoSchedulePlan(backend = backend, interval = interval, cycleInput = cycleInput)
    }

    private fun cycleInput(stored: Preferences, backend: SyncBackendType, root: String): Data? {
        val provider = CredentialProvider.entries.firstOrNull { it.backend == backend } ?: return null
        val target = stored.remoteSyncTarget(provider, root) ?: return null
        val identity = provider.identityField().name.takeIf { identityMaterial.hasMaterial(it) }
        if (identity == null && provider != CredentialProvider.GIT) return null
        return RustSyncWorker.inputData(
            workspaceRoot = target.workspaceRoot,
            backendKind = target.backendKind,
            endpointUrl = target.endpointUrl,
            remoteDatasetId = target.remoteDatasetId,
            s3Bucket = target.s3Bucket,
            s3Prefix = target.s3Prefix,
            s3Region = target.s3Region,
            gitBranch = target.gitBranch,
            gitAuthorName = target.gitAuthorName,
            gitAuthorEmail = target.gitAuthorEmail,
            identityFieldKey = identity,
            secretFieldKey = provider.secretField().name,
        )
    }

    private data class AutoSchedulePlan(val backend: SyncBackendType, val interval: String, val cycleInput: Data)

    suspend fun cancel() = withContext(dispatcherProvider.io) {
        cancelNow()
    }

    private fun cancelNow() {
        RustSyncWorker.cancelTargets().forEach(workManager::cancelUniqueWork)
        Timber.d("Rust remote sync cancelled")
    }

    /**
     * Enqueues a one-shot Rust sync cycle.
     *
     * The returned outcome only proves WorkManager **acceptance** — completion is owned by the
     * durable cycle record (`cycle_state.rec`), read via
     * [com.lomo.data.engine.sync.RustSyncCycleStatusStore]. Rejections carry the real skip
     * reason instead of silently returning.
     */
    internal suspend fun enqueueOneShot(provider: CredentialProvider): SyncAdmission =
        withContext(dispatcherProvider.io) {
            val root = workspaceRoot.absolutePathOrNull().orEmpty()
            if (root.isBlank()) {
                Timber.w("RustSyncScheduler one-shot skipped: no Direct workspace root")
                return@withContext SyncAdmission.NO_DIRECT_ROOT
            }
            val stored = dataStore.syncPreferences() ?: return@withContext SyncAdmission.NOT_CONFIGURED
            val backend = SyncBackendType.fromStorageValue(StoredSettings.syncBackendType.read(stored))
            if (backend != provider.backend) {
                Timber.w("RustSyncScheduler one-shot skipped: requested backend is not active")
                return@withContext SyncAdmission.NOT_CONFIGURED
            }
            val cycleInput =
                cycleInput(stored, backend, root) ?: run {
                    Timber.w("RustSyncScheduler one-shot skipped: incomplete backend config")
                    return@withContext SyncAdmission.NOT_CONFIGURED
                }
            workManager.enqueueSync(RustSyncWorker.ONESHOT_WORK_NAME, cycleInput)
            SyncAdmission.ACCEPTED
        }
}

internal fun WorkManager.enqueueSync(name: String, input: Data) {
    val request = OneTimeWorkRequestBuilder<RustSyncWorker>().setInputData(input).build()
    enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request)
}

internal enum class SyncAdmission {
    ACCEPTED,
    NO_DIRECT_ROOT,
    NOT_CONFIGURED,
}
