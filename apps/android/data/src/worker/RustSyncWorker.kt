package com.lomo.data.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.lomo.data.engine.sync.RemoteSyncBoundaryFailure
import com.lomo.data.engine.sync.RemoteSyncRetryDisposition
import com.lomo.data.engine.sync.RustSyncSecretSupplier
import com.lomo.data.engine.sync.releaseLease
import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.CredentialReadAuthorization
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.identityField
import com.lomo.domain.model.secretField
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.SecuritySessionPolicy
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.withContext
import timber.log.Timber

/** Resolves credentials only after authorization and engine startup, for the lifetime of this work. */
class RustSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val secretSupplier: RustSyncSecretSupplier,
    private val workExecutor: RustSyncWorkExecutor,
    private val securitySessionPolicy: SecuritySessionPolicy,
    private val engineReadiness: EngineReadinessRepository,
    private val deferredLockStore: DeferredLockWorkStore,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result = withContext(dispatcherProvider.io) {
        Timber.d("%s started", WORKER_NAME)
        val request = resolveWorkRequest(inputData)
        val invalid = validateInputs(request)
        if (invalid != null) {
            return@withContext invalid
        }
        when (val authorization = securitySessionPolicy.authorizeCredentialRead()) {
            is CredentialReadAuthorization.Denied -> {
                Timber.i(
                    "%s deferred for security session reason=%s",
                    WORKER_NAME,
                    authorization.reason,
                )
                if (!request.coldAudit) deferredLockStore.save(inputData)
                return@withContext Result.success()
            }

            CredentialReadAuthorization.Authorized -> Unit
        }

        val settled = engineReadiness.requestEngineStart()
        if (settled !is EngineReadiness.Ready) {
            Timber.i("%s deferred: engine settled at %s", WORKER_NAME, settled::class.simpleName)
            return@withContext resultFor(RemoteSyncRetryDisposition.Transient)
        }

        try {
            runLeasedWork(request)
        } catch (failure: RemoteSyncBoundaryFailure) {
            Timber.e(
                "%s boundary failure category=%s code=%s disposition=%s",
                WORKER_NAME,
                failure.category,
                failure.code,
                failure.retryDisposition,
            )
            resultFor(RemoteSyncRetryDisposition.fromWire(failure.retryDisposition))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.e(error, "%s unexpected host failure", WORKER_NAME)
            resultFor(RemoteSyncRetryDisposition.Transient)
        }
    }

    private suspend fun runLeasedWork(request: RustSyncWorkRequest): Result {
        if (isStopped) return Result.success()
        val leased = issueLeaseIfNeeded(request) ?: return Result.failure()
        return try {
            if (isStopped) return Result.success()
            val disposition = workExecutor.run(leased)
            if (isStopped) Result.success() else resultFor(disposition)
        } finally {
            leased.secretLeaseId?.let(secretSupplier::releaseLease)
        }
    }

    private fun validateInputs(request: RustSyncWorkRequest): Result? {
        if (request.workspaceRoot.isBlank()) {
            Timber.e("%s missing workspace root", WORKER_NAME)
            return Result.failure()
        }
        val provider = CredentialProvider.entries.firstOrNull { it.backend.storageValue() == request.backendKind }
        if (provider == null ||
            request.identityFieldKey?.let { it != provider.identityField().name } == true ||
            request.secretFieldKey?.let { it != provider.secretField().name } == true
        ) {
            Timber.e("%s invalid remote backend or credential binding", WORKER_NAME)
            return Result.failure()
        }
        return null
    }

    private fun issueLeaseIfNeeded(request: RustSyncWorkRequest): RustSyncWorkRequest? {
        if (request.coldAudit && request.backendKind == "git") return request
        var next = request
        val identityFieldKey = request.identityFieldKey
        if (!identityFieldKey.isNullOrBlank()) {
            val identity = secretSupplier.identityUtf8(identityFieldKey)
            if (identity.isNullOrEmpty()) {
                Timber.e("%s missing identity material for field", WORKER_NAME)
                return null
            }
            next = next.copy(identity = identity)
        }
        val secretFieldKey = next.secretFieldKey
        if (secretFieldKey.isNullOrBlank()) {
            return next
        }
        val lease =
            secretSupplier.issueLease(
                fieldKey = secretFieldKey,
                ttlMillis = next.leaseTtlMillis,
            )
        if (lease == null) {
            Timber.e("%s missing secret lease for field", WORKER_NAME)
            return null
        }
        return next.copy(secretLeaseId = lease.leaseId)
    }

    private fun resultFor(disposition: RemoteSyncRetryDisposition): Result = when (disposition) {
        RemoteSyncRetryDisposition.Never -> Result.failure()

        RemoteSyncRetryDisposition.AfterUserAction -> Result.success()

        RemoteSyncRetryDisposition.Transient -> {
            val maxAttempts = inputData.getInt(SYNC_WORK_MAX_RETRY_ATTEMPTS_INPUT_KEY, 0)
            if (runAttemptCount < maxAttempts) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val WORKER_NAME: String = "RustSyncWorker"
        const val WORK_NAME: String = "com.lomo.data.worker.RustSyncWorker"
        const val ONESHOT_WORK_NAME: String = "$WORK_NAME:oneshot"
        const val DEFERRED_WORK_NAME: String = "$WORK_NAME:deferred"
        const val COLD_AUDIT_WORK_NAME: String = "$WORK_NAME:cold-audit"

        fun cancelTargets(): List<String> = listOf(
            WORK_NAME,
            ONESHOT_WORK_NAME,
            DEFERRED_WORK_NAME,
            COLD_AUDIT_WORK_NAME,
        )

        fun inputData(
            workspaceRoot: String,
            backendKind: String,
            endpointUrl: String = "",
            s3Bucket: String = "",
            s3Prefix: String = "",
            s3Region: String = "",
            gitBranch: String = "",
            gitAuthorName: String = "",
            gitAuthorEmail: String = "",
            remoteDatasetId: String = "",
            identityFieldKey: String? = null,
            secretFieldKey: String? = null,
            leaseTtlMillis: Long = RustSyncWorkRequest.DEFAULT_LEASE_TTL_MILLIS,
            applyRemote: Boolean = true,
        ): Data {
            val builder =
                Data
                    .Builder()
                    .putString(RustSyncWorkRequest.INPUT_WORKSPACE_ROOT, workspaceRoot)
                    .putString(RustSyncWorkRequest.INPUT_BACKEND_KIND, backendKind)
                    .putString(RustSyncWorkRequest.INPUT_ENDPOINT_URL, endpointUrl)
                    .putString(RustSyncWorkRequest.INPUT_S3_BUCKET, s3Bucket)
                    .putString(RustSyncWorkRequest.INPUT_S3_PREFIX, s3Prefix)
                    .putString(RustSyncWorkRequest.INPUT_S3_REGION, s3Region)
                    .putString(RustSyncWorkRequest.INPUT_GIT_BRANCH, gitBranch)
                    .putString(RustSyncWorkRequest.INPUT_GIT_AUTHOR_NAME, gitAuthorName)
                    .putString(RustSyncWorkRequest.INPUT_GIT_AUTHOR_EMAIL, gitAuthorEmail)
                    .putString(RustSyncWorkRequest.INPUT_REMOTE_DATASET_ID, remoteDatasetId)
                    .putLong(RustSyncWorkRequest.INPUT_LEASE_TTL_MILLIS, leaseTtlMillis)
                    .putBoolean(RustSyncWorkRequest.INPUT_APPLY_REMOTE, applyRemote)
                    .putInt(
                        SYNC_WORK_MAX_RETRY_ATTEMPTS_INPUT_KEY,
                        com.lomo.data.sync.REMOTE_AUTO_SYNC_RETRY_POLICY.maxAttempts,
                    )
            if (!identityFieldKey.isNullOrBlank()) {
                builder.putString(RustSyncWorkRequest.INPUT_IDENTITY_FIELD_KEY, identityFieldKey)
            }
            if (!secretFieldKey.isNullOrBlank()) {
                builder.putString(RustSyncWorkRequest.INPUT_SECRET_FIELD_KEY, secretFieldKey)
            }
            return builder.build()
        }

        fun resolveWorkRequest(inputData: Data): RustSyncWorkRequest {
            val workspaceRoot =
                inputData.getString(RustSyncWorkRequest.INPUT_WORKSPACE_ROOT).orEmpty()
            val backendKind =
                inputData.getString(RustSyncWorkRequest.INPUT_BACKEND_KIND).orEmpty()
            val endpointUrl =
                inputData.getString(RustSyncWorkRequest.INPUT_ENDPOINT_URL).orEmpty()
            val s3Bucket = inputData.getString(RustSyncWorkRequest.INPUT_S3_BUCKET).orEmpty()
            val s3Prefix = inputData.getString(RustSyncWorkRequest.INPUT_S3_PREFIX).orEmpty()
            val s3Region = inputData.getString(RustSyncWorkRequest.INPUT_S3_REGION).orEmpty()
            val gitBranch = inputData.getString(RustSyncWorkRequest.INPUT_GIT_BRANCH).orEmpty()
            val gitAuthorName =
                inputData.getString(RustSyncWorkRequest.INPUT_GIT_AUTHOR_NAME).orEmpty()
            val gitAuthorEmail =
                inputData.getString(RustSyncWorkRequest.INPUT_GIT_AUTHOR_EMAIL).orEmpty()
            val remoteDatasetId =
                inputData.getString(RustSyncWorkRequest.INPUT_REMOTE_DATASET_ID).orEmpty()
            val identityFieldKey =
                inputData
                    .getString(RustSyncWorkRequest.INPUT_IDENTITY_FIELD_KEY)
                    ?.takeIf { it.isNotBlank() }
            val secretFieldKey =
                inputData
                    .getString(RustSyncWorkRequest.INPUT_SECRET_FIELD_KEY)
                    ?.takeIf { it.isNotBlank() }
            val leaseTtlMillis =
                inputData
                    .getLong(
                        RustSyncWorkRequest.INPUT_LEASE_TTL_MILLIS,
                        RustSyncWorkRequest.DEFAULT_LEASE_TTL_MILLIS,
                    ).takeIf { it > 0 } ?: RustSyncWorkRequest.DEFAULT_LEASE_TTL_MILLIS
            val applyRemote =
                inputData.getBoolean(RustSyncWorkRequest.INPUT_APPLY_REMOTE, true)
            return RustSyncWorkRequest(
                workspaceRoot = workspaceRoot,
                backendKind = backendKind,
                endpointUrl = endpointUrl,
                s3Bucket = s3Bucket,
                s3Prefix = s3Prefix,
                s3Region = s3Region,
                gitBranch = gitBranch,
                gitAuthorName = gitAuthorName,
                gitAuthorEmail = gitAuthorEmail,
                remoteDatasetId = remoteDatasetId,
                identityFieldKey = identityFieldKey,
                secretFieldKey = secretFieldKey,
                leaseTtlMillis = leaseTtlMillis,
                applyRemote = applyRemote,
                coldAudit = inputData.getBoolean(RustSyncWorkRequest.INPUT_COLD_AUDIT, false),
            )
        }
    }
}
