package com.mirage.vpn.data

import java.util.Locale

object TrafficStatsFormatter {

    fun computeRateBytesPerSec(
        prevBytes: Long,
        currentBytes: Long,
        elapsedMs: Long,
    ): Long {
        if (elapsedMs <= 0L) return 0L
        val delta = currentBytes - prevBytes
        if (delta <= 0L) return 0L
        return (delta * 1000L) / elapsedMs
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe Б"
            safe < 1024L * 1024L -> "${safe / 1024L} КБ"
            safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f МБ", safe / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f ГБ", safe / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun formatRate(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/с"

    fun formatDuration(elapsedMs: Long): String {
        val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
