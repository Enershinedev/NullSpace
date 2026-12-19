package com.mirage.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficStatsFormatterTest {

    @Test
    fun computeRateBytesPerSec_handlesNormalAndEdgeCases() {
        assertEquals(1000L, TrafficStatsFormatter.computeRateBytesPerSec(1000L, 2000L, 1000L))
        assertEquals(2048L, TrafficStatsFormatter.computeRateBytesPerSec(0L, 1024L, 500L))
        assertEquals(0L, TrafficStatsFormatter.computeRateBytesPerSec(5000L, 2000L, 1000L))
        assertEquals(0L, TrafficStatsFormatter.computeRateBytesPerSec(100L, 200L, 0L))
    }

    @Test
    fun formatBytes_andRate_formatsRussianUnits() {
        assertEquals("0 Б", TrafficStatsFormatter.formatBytes(-10L))
        assertEquals("512 Б", TrafficStatsFormatter.formatBytes(512L))
        assertEquals("2 КБ", TrafficStatsFormatter.formatBytes(2048L))
        assertEquals("1.5 МБ", TrafficStatsFormatter.formatBytes((1.5 * 1024 * 1024).toLong()))
        assertEquals("2 КБ/с", TrafficStatsFormatter.formatRate(2048L))
    }

    @Test
    fun formatDuration_formatsMinutesAndHours() {
        assertEquals("00:00", TrafficStatsFormatter.formatDuration(0L))
        assertEquals("01:05", TrafficStatsFormatter.formatDuration(65_000L))
        assertEquals("1:01:05", TrafficStatsFormatter.formatDuration(3665_000L))
    }
}
