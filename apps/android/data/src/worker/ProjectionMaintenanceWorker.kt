package com.lomo.data.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.lomo.data.engine.ManagedEngineSession
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import timber.log.Timber

internal class ProjectionMaintenanceWorker(
    context: Context,
    workerParameters: WorkerParameters,
    private val session: ManagedEngineSession,
    private val dispatchers: DispatcherProvider,
) : CoroutineWorker(context, workerParameters) {
    override suspend fun doWork(): Result = withContext(dispatchers.io) {
        if (session.requestEngineStart() != EngineReadiness.Ready) return@withContext Result.success()
        try {
            session.sessionCheckProjectionIntegrityIfDue()
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.e(error, "Projection integrity check failed")
            Result.failure()
        }
    }

    companion object {
        const val WORK_NAME = "com.lomo.data.worker.ProjectionMaintenanceWorker"
    }
}
