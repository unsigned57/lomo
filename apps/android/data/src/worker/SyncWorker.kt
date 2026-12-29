package com.lomo.data.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.lomo.data.util.runNonFatalCatching
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.withContext
import timber.log.Timber

class SyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val workspace: WorkspaceStateResolver,
    private val engineReadiness: EngineReadinessRepository,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result = withContext(dispatcherProvider.io) {
        Timber.d("%s started", WORKER_NAME)
        when (val readiness = engineReadiness.requestEngineStart()) {
            EngineReadiness.Ready -> Unit

            EngineReadiness.Opening -> return@withContext retryOrFailure(MAX_START_ATTEMPTS)

            is EngineReadiness.ReadOnlyRecovery -> {
                return@withContext if (readiness.retryDisposition == EngineRetryDisposition.TRANSIENT) {
                    retryOrFailure(MAX_START_ATTEMPTS)
                } else {
                    skipWorkResult(WORKER_NAME, readiness.code)
                }
            }

            EngineReadiness.AwaitingWorkspaceSelection,
            EngineReadiness.ShuttingDown,
            -> return@withContext skipWorkResult(WORKER_NAME, readiness::class.simpleName)
        }
        runNonFatalCatching<Result> {
            workspace.refreshMemos()
            successWorkResult(WORKER_NAME)
        }.getOrElse { error ->
            errorWorkResult(
                workerName = WORKER_NAME,
                message = "memo refresh failed",
                throwable = error,
            )
        }
    }

    companion object {
        private const val MAX_START_ATTEMPTS = 3
        private const val WORKER_NAME = "SyncWorker"
        const val WORK_NAME = "com.lomo.data.worker.SyncWorker"
    }
}
