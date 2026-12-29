package com.mirage.vpn.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

class SubscriptionAutoUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val result = try {
            SubscriptionAutoUpdater.runAutoUpdate(
                applicationContext, trigger = "workmanager", allowRetry = runAttemptCount < 2,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
        return if (result.retry) Result.retry() else Result.success()
    }
}
