package com.mirage.vpn.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.AutoUpdateMode
import com.mirage.vpn.data.AutoUpdateScheduleCalc
import com.mirage.vpn.data.MirageLogger
import java.util.Locale
import java.util.concurrent.TimeUnit

object SubscriptionAutoUpdateScheduler {

    private const val TAG = "AutoUpdate"
    private const val WORK_PERIODIC = "nullspace_sub_auto_periodic"
    private const val WORK_DAILY = "nullspace_sub_auto_daily"

    fun syncSchedule(
        context: Context,
        settings: AppSettings,
        forceReschedule: Boolean = true,
        appendDaily: Boolean = false,
    ): AppSettings {
        val appCtx = context.applicationContext
        val wm = WorkManager.getInstance(appCtx)

        if (!settings.autoUpdateEnabled) {
            wm.cancelUniqueWork(WORK_PERIODIC)
            wm.cancelUniqueWork(WORK_DAILY)
            if (forceReschedule) {
                MirageLogger.i(appCtx, TAG, "Расписание автообновления отключено")
            }
            return settings.copy(nextAutoUpdateMs = 0L)
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val nowMs = System.currentTimeMillis()
        val nextMs = AutoUpdateScheduleCalc.computeNextRunMs(settings, nowMs)

        when (settings.autoUpdateMode) {
            AutoUpdateMode.INTERVAL -> {
                wm.cancelUniqueWork(WORK_DAILY)
                val intervalMin = AutoUpdateScheduleCalc.clampIntervalMinutes(settings.autoUpdateIntervalMinutes)
                val request = PeriodicWorkRequestBuilder<SubscriptionAutoUpdateWorker>(
                    intervalMin.toLong(),
                    TimeUnit.MINUTES,
                )
                    .setConstraints(constraints)
                    .build()
                val policy = if (forceReschedule) {
                    ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE
                } else {
                    ExistingPeriodicWorkPolicy.KEEP
                }
                wm.enqueueUniquePeriodicWork(WORK_PERIODIC, policy, request)
                if (forceReschedule) {
                    MirageLogger.i(
                        appCtx,
                        TAG,
                        "Запланировано периодическое автообновление",
                        mapOf("intervalMin" to intervalMin),
                    )
                }
            }

            AutoUpdateMode.DAILY_TIME -> {
                wm.cancelUniqueWork(WORK_PERIODIC)
                val delayMs = (nextMs - nowMs).coerceAtLeast(60_000L)
                val request = OneTimeWorkRequestBuilder<SubscriptionAutoUpdateWorker>()
                    .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    .setConstraints(constraints)
                    .build()
                val policy = if (appendDaily) {
                    ExistingWorkPolicy.APPEND_OR_REPLACE
                } else if (forceReschedule) {
                    ExistingWorkPolicy.REPLACE
                } else {
                    ExistingWorkPolicy.KEEP
                }
                wm.enqueueUniqueWork(WORK_DAILY, policy, request)
                if (forceReschedule) {
                    MirageLogger.i(
                        appCtx,
                        TAG,
                        "Запланировано ежедневное автообновление",
                        mapOf(
                            "time" to String.format(
                                Locale.US,
                                "%02d:%02d",
                                settings.autoUpdateDailyHour.coerceIn(0, 23),
                                settings.autoUpdateDailyMinute.coerceIn(0, 59),
                            ),
                        ),
                    )
                }
            }
        }

        return settings.copy(nextAutoUpdateMs = nextMs)
    }
}
