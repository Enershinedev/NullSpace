package com.mirage.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class AutoUpdateScheduleCalcTest {

    @Test
    fun clampInterval_enforcesMinimum15Minutes() {
        assertEquals(15, AutoUpdateScheduleCalc.clampIntervalMinutes(1))
        assertEquals(15, AutoUpdateScheduleCalc.clampIntervalMinutes(15))
        assertEquals(90, AutoUpdateScheduleCalc.clampIntervalMinutes(90))
    }

    @Test
    fun intervalMode_computesNextRunAndOverdue() {
        val now = 1_700_000_000_000L
        val settings = AppSettings(
            autoUpdateEnabled = true,
            autoUpdateMode = AutoUpdateMode.INTERVAL,
            autoUpdateIntervalMinutes = 60,
            lastAutoUpdateMs = now - 30 * 60_000L,
        )
        val next = AutoUpdateScheduleCalc.computeNextRunMs(settings, nowMs = now)
        assertEquals(now + 30 * 60_000L, next)
        assertFalse(AutoUpdateScheduleCalc.isOverdue(settings.copy(nextAutoUpdateMs = next), nowMs = now))
        assertTrue(AutoUpdateScheduleCalc.isOverdue(settings.copy(nextAutoUpdateMs = next), nowMs = next + 1_000L))
    }

    @Test
    fun dailyTimeMode_rollsToNextDayIfTimeAlreadyPassed() {
        val tz = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 17, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val now = cal.timeInMillis

        val laterToday = AppSettings(
            autoUpdateEnabled = true,
            autoUpdateMode = AutoUpdateMode.DAILY_TIME,
            autoUpdateDailyHour = 14,
            autoUpdateDailyMinute = 30,
        )
        val nextToday = AutoUpdateScheduleCalc.computeNextRunMs(laterToday, nowMs = now, timeZone = tz)
        val checkToday = Calendar.getInstance(tz).apply { timeInMillis = nextToday }
        assertEquals(17, checkToday.get(Calendar.DAY_OF_MONTH))
        assertEquals(14, checkToday.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, checkToday.get(Calendar.MINUTE))

        val earlierToday = laterToday.copy(autoUpdateDailyHour = 8, autoUpdateDailyMinute = 15)
        val nextTomorrow = AutoUpdateScheduleCalc.computeNextRunMs(earlierToday, nowMs = now, timeZone = tz)
        val checkTomorrow = Calendar.getInstance(tz).apply { timeInMillis = nextTomorrow }
        assertEquals(18, checkTomorrow.get(Calendar.DAY_OF_MONTH))
        assertEquals(8, checkTomorrow.get(Calendar.HOUR_OF_DAY))
        assertEquals(15, checkTomorrow.get(Calendar.MINUTE))
    }
}
