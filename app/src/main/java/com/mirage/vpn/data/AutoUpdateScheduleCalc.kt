package com.mirage.vpn.data

import java.util.Calendar
import java.util.TimeZone

object AutoUpdateScheduleCalc {

    const val MIN_INTERVAL_MINUTES = 15
    const val MAX_INTERVAL_MINUTES = 7 * 24 * 60

    fun clampIntervalMinutes(minutes: Int): Int =
        minutes.coerceIn(MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES)

    fun computeNextRunMs(
        settings: AppSettings,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        if (!settings.autoUpdateEnabled) return 0L
        return when (settings.autoUpdateMode) {
            AutoUpdateMode.INTERVAL -> {
                val intervalMs = clampIntervalMinutes(settings.autoUpdateIntervalMinutes) * 60_000L
                if (settings.lastAutoUpdateMs > 0L && settings.lastAutoUpdateMs + intervalMs > nowMs) {
                    settings.lastAutoUpdateMs + intervalMs
                } else {
                    nowMs + intervalMs
                }
            }

            AutoUpdateMode.DAILY_TIME -> {
                val cal = Calendar.getInstance(timeZone).apply {
                    timeInMillis = nowMs
                    set(Calendar.HOUR_OF_DAY, settings.autoUpdateDailyHour.coerceIn(0, 23))
                    set(Calendar.MINUTE, settings.autoUpdateDailyMinute.coerceIn(0, 59))
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (cal.timeInMillis <= nowMs + 30_000L) {
                    cal.add(Calendar.DAY_OF_MONTH, 1)
                }
                cal.timeInMillis
            }
        }
    }

    fun isOverdue(
        settings: AppSettings,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!settings.autoUpdateEnabled) return false
        if (settings.nextAutoUpdateMs > 0L && nowMs >= settings.nextAutoUpdateMs) {
            return true
        }
        if (settings.autoUpdateMode == AutoUpdateMode.INTERVAL && settings.lastAutoUpdateMs > 0L) {
            val intervalMs = clampIntervalMinutes(settings.autoUpdateIntervalMinutes) * 60_000L
            return nowMs - settings.lastAutoUpdateMs >= intervalMs
        }
        return false
    }
}
