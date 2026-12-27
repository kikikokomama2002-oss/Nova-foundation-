package com.example.scheduler

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.app.NovaApplication

/**
 * WorkManager worker for executing persisted NOVA scheduled tasks safely in the background.
 */
class ScheduledTaskWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getString(KEY_SCHEDULED_TASK_ID)
            ?: return Result.failure()

        val coordinator = coordinatorOverride
            ?: (applicationContext as? NovaApplication)?.container?.backgroundExecutionCoordinator
            ?: return Result.failure()

        return when (val outcome = coordinator.executeScheduledTask(taskId, triggeredByWorker = true)) {
            is BackgroundExecutionOutcome.Succeeded,
            is BackgroundExecutionOutcome.AwaitingApproval,
            is BackgroundExecutionOutcome.Paused -> Result.success()
            is BackgroundExecutionOutcome.StillRunning -> Result.retry()
            is BackgroundExecutionOutcome.Skipped ->
                if (outcome.retryLater) Result.retry() else Result.success()
            is BackgroundExecutionOutcome.Failed ->
                if (outcome.retryLater) Result.retry() else Result.failure()
        }
    }

    companion object {
        const val KEY_SCHEDULED_TASK_ID = "scheduled_task_id"

        @Volatile
        internal var coordinatorOverride: BackgroundExecutionCoordinator? = null
    }
}
