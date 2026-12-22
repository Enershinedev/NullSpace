package com.mirage.vpn.vpn

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mirage.vpn.MainActivity
import com.mirage.vpn.R
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot

internal fun ConnectionHealth.allowsAlertAction(action: String?): Boolean = when (action) {
    ConnectionAlerts.RECONNECT -> failed && this != ConnectionHealth.OFFLINE
    ConnectionAlerts.SWITCH -> this == ConnectionHealth.PATH_UNAVAILABLE ||
        this == ConnectionHealth.SERVER_DOWN || this == ConnectionHealth.EXHAUSTED
    else -> false
}

internal fun VpnStatusSnapshot.acceptsAlertAction(action: String?, session: String?, active: String?): Boolean {
    if (state != VpnConnectionState.RUNNING || session == null || session != active) return false
    if (trafficHeld && action == ConnectionAlerts.RECONNECT) return true
    return health.allowsAlertAction(action)
}

internal fun shouldShowConnectionAlert(health: ConnectionHealth, settings: AppSettings): Boolean {
    val restored = health == ConnectionHealth.RESTORED
    return settings.monitorEnabled && if (restored) settings.notifyRecovery else settings.notifyLoss
}

internal class ConnectionAlerts(private val context: Context) {
    companion object {
        const val RECONNECT = "com.mirage.vpn.action.RECONNECT"
        const val SWITCH = "com.mirage.vpn.action.SWITCH"
        private const val CHANNEL = "nullspace_connection"
        private const val ID = 1002
    }

    private val manager = context.getSystemService(NotificationManager::class.java)
    private var showingLoss = false

    fun createChannel() {
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL, "Контроль соединения", NotificationManager.IMPORTANCE_HIGH),
        )
        clear()
    }

    fun clear() {
        manager?.cancel(ID)
        showingLoss = false
    }

    fun show(health: ConnectionHealth, session: String?, settings: AppSettings) {
        val restored = health == ConnectionHealth.RESTORED
        if (!settings.monitorEnabled || !(if (restored) settings.notifyRecovery else settings.notifyLoss)) {
            clear()
            return
        }
        if (manager?.areNotificationsEnabled() != true ||
            (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED)
        ) return

        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags,
        )
        fun command(action: String) = PendingIntent.getBroadcast(
            // Extras are ignored when Android matches a PendingIntent for UPDATE_CURRENT.
            context, 0, Intent(action).setPackage(context.packageName).setIdentifier(session), flags,
        )
        if (restored || !showingLoss) clear()
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .setContentTitle(health.title)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!restored)
            .setSilent(showingLoss)
        if (health.allowsAlertAction(RECONNECT)) {
            builder.addAction(0, "Переподключиться", command(RECONNECT))
            if (health.allowsAlertAction(SWITCH)) {
                builder.addAction(0, "Сменить сервер", command(SWITCH))
            }
        }
        builder.addAction(0, "Открыть приложение", open)
        if (restored) builder.setTimeoutAfter(8_000L)
        runCatching { manager.notify(ID, builder.build()) }
        showingLoss = !restored
    }
}
