package com.mirage.vpn.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.mirage.vpn.data.SubscriptionGroup
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale

internal class SubscriptionUsage(group: SubscriptionGroup) {
    val sent = group.uploadBytes?.takeIf { it >= 0 }
    val received = group.downloadBytes?.takeIf { it >= 0 }
    val complete = sent != null && received != null
    private val up = sent ?: 0L
    private val down = received ?: 0L
    val used = up + down.coerceAtMost(Long.MAX_VALUE - up)
    val usedLabel = if (!complete) "" else if (down > Long.MAX_VALUE - up) "более ${bytes(used)}" else bytes(used)
    val limit = group.totalBytes.takeIf { it > 0 }
    val remaining = limit?.takeIf { complete }?.let { (it - used).coerceAtLeast(0) }
    val fraction = limit?.takeIf { complete }?.let { (used.toDouble() / it).coerceAtMost(1.0).toFloat() }
    val expires = group.expireEpochSec.takeIf { it in 1..253402300799L }?.let(Instant::ofEpochSecond)
    val updated = group.lastUpdatedMs.takeIf { it in 1..253402300799999L }?.let(Instant::ofEpochMilli)
}

private val units = listOf("Б", "КБ", "МБ", "ГБ", "ТБ", "ПБ", "ЭБ")

internal fun bytes(value: Long): String {
    var size = value.coerceAtLeast(0).toDouble()
    var unit = 0
    while (size >= 1024 && unit < units.lastIndex) {
        size /= 1024
        unit++
    }
    val number = String.format(Locale.US, "%.2f", size).trimEnd('0').trimEnd('.').replace('.', ',')
    return "$number ${units[unit]}"
}

internal fun expiryLabel(expires: Instant, now: ZonedDateTime): String {
    if (!expires.isAfter(now.toInstant())) return "Подписка истекла"
    val days = ChronoUnit.DAYS.between(now.toLocalDate(), expires.atZone(now.zone).toLocalDate())
    if (days == 0L) return "Истекает сегодня"
    return when {
        days % 100 in 11L..14L -> "Осталось $days дней"
        days % 10 == 1L -> "Остался $days день"
        days % 10 in 2L..4L -> "Осталось $days дня"
        else -> "Осталось $days дней"
    }
}

// Sleep until the next visible change. No polling, work in the background or fixed 24-hour days.
@Composable
internal fun subscriptionTime(expires: Instant): ZonedDateTime {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    return produceState(ZonedDateTime.now(), expires, lifecycle, context) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val changed = Channel<Unit>(Channel.CONFLATED)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    changed.trySend(Unit)
                }
            }
            val filter = IntentFilter(Intent.ACTION_TIME_CHANGED).apply { addAction(Intent.ACTION_TIMEZONE_CHANGED) }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            try {
                while (true) {
                    val now = ZonedDateTime.now(ZoneId.systemDefault())
                    value = now
                    if (expires.isAfter(now.toInstant())) {
                        val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone).toInstant()
                        val wait = Duration.between(now.toInstant(), minOf(expires, midnight)).toMillis()
                        withTimeoutOrNull(wait + 1) { changed.receive() }
                    } else changed.receive()
                }
            } finally {
                context.unregisterReceiver(receiver)
            }
        }
    }.value
}
