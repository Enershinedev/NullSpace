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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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

/**
 * Неблокирующая однопоточная очередь системных уведомлений с поколением.
 * Исключает Binder IPC из критических секций (`networkLock` / `TunnelCommands`)
 * и отбрасывает устаревшие уведомления до и после обращения к NotificationManager.
 */
internal class ConnectionAlertQueue(
    private val createChannelAction: () -> Unit,
    private val clearAction: () -> Unit,
    private val canNotifyAction: () -> Boolean,
    private val notifyAction: (
        health: ConnectionHealth,
        session: String?,
        showingLoss: Boolean,
        isStillCurrent: () -> Boolean,
    ) -> Boolean,
    private val isServiceCurrent: () -> Boolean = { true },
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ns-vpn-alerts").apply { isDaemon = true }
    },
) {
    private enum class AlertKind {
        NONE,
        LOSS,
        RECOVERY,
    }

    private val stateLock = Any()

    @Volatile
    private var generation = 0L

    private var latestKind = AlertKind.NONE

    @Volatile
    private var closed = false

    @Volatile
    private var showingLoss = false

    fun createChannel() {
        val token = synchronized(stateLock) {
            if (closed) return
            latestKind = AlertKind.NONE
            ++generation
        }
        runCatching {
            executor.execute {
                if (!isServiceCurrent()) return@execute
                runCatching { createChannelAction() }
                if (isServiceCurrent() && generation == token) {
                    runCatching { clearAction() }
                    showingLoss = false
                }
            }
        }
    }

    fun clear() {
        synchronized(stateLock) {
            latestKind = AlertKind.NONE
            ++generation
            if (closed) return
        }
        runCatching {
            executor.execute {
                if (!isServiceCurrent()) return@execute
                runCatching { clearAction() }
                showingLoss = false
            }
        }
    }

    fun syncSettings(settings: AppSettings) {
        val allowLoss = settings.monitorEnabled && settings.notifyLoss
        val allowRecovery = settings.monitorEnabled && settings.notifyRecovery
        val shouldClear = synchronized(stateLock) {
            if (closed) return
            val drop = when {
                !allowLoss && !allowRecovery -> true
                !allowLoss -> latestKind == AlertKind.LOSS
                !allowRecovery -> latestKind == AlertKind.RECOVERY
                else -> false
            }
            if (!drop) return
            latestKind = AlertKind.NONE
            ++generation
            true
        }
        if (shouldClear) {
            runCatching {
                executor.execute {
                    if (!isServiceCurrent()) return@execute
                    runCatching { clearAction() }
                    showingLoss = false
                }
            }
        }
    }

    fun show(
        health: ConnectionHealth,
        session: String?,
        settings: AppSettings,
        isStillValid: () -> Boolean = { true },
    ) {
        val restored = health == ConnectionHealth.RESTORED
        val allowedBySettings = shouldShowConnectionAlert(health, settings)
        val token = synchronized(stateLock) {
            if (closed) return
            latestKind = when {
                !allowedBySettings -> AlertKind.NONE
                restored -> AlertKind.RECOVERY
                else -> AlertKind.LOSS
            }
            ++generation
        }
        if (!allowedBySettings) {
            runCatching {
                executor.execute {
                    if (!isServiceCurrent() || generation != token) return@execute
                    runCatching { clearAction() }
                    showingLoss = false
                }
            }
            return
        }
        runCatching {
            executor.execute {
                val isCurrent: () -> Boolean = {
                    !closed && isServiceCurrent() && generation == token && isStillValid()
                }
                if (!isCurrent()) return@execute
                val allowed = runCatching { canNotifyAction() }.getOrDefault(false)
                if (!allowed || !isCurrent()) return@execute
                if (restored || !showingLoss) {
                    runCatching { clearAction() }
                    showingLoss = false
                }
                if (!isCurrent()) return@execute
                val posted = runCatching {
                    notifyAction(health, session, showingLoss, isCurrent)
                }.getOrDefault(false)
                if (posted) {
                    if (!isCurrent()) {
                        if (isServiceCurrent()) {
                            runCatching { clearAction() }
                        }
                        showingLoss = false
                    } else {
                        showingLoss = !restored
                    }
                }
            }
        }
    }

    fun close() {
        val finalToken = synchronized(stateLock) {
            if (closed) return
            latestKind = AlertKind.NONE
            val token = ++generation
            closed = true
            token
        }
        runCatching {
            executor.execute {
                if (isServiceCurrent() && generation == finalToken) {
                    runCatching { clearAction() }
                    showingLoss = false
                }
            }
        }
        executor.shutdown()
    }

    internal fun isShutdown(): Boolean = executor.isShutdown
}

internal class ConnectionAlerts(
    private val context: Context,
    private val isServiceCurrent: () -> Boolean = { true },
) {
    companion object {
        const val RECONNECT = "com.mirage.vpn.action.RECONNECT"
        const val SWITCH = "com.mirage.vpn.action.SWITCH"
        private const val CHANNEL = "nullspace_connection"
        private const val ID = 1002
    }

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val queue = ConnectionAlertQueue(
        createChannelAction = {
            manager?.createNotificationChannel(
                NotificationChannel(CHANNEL, "Контроль соединения", NotificationManager.IMPORTANCE_HIGH),
            )
        },
        clearAction = {
            manager?.cancel(ID)
        },
        canNotifyAction = {
            manager?.areNotificationsEnabled() == true &&
                (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED)
        },
        notifyAction = { health, session, showingLoss, isStillCurrent ->
            val restored = health == ConnectionHealth.RESTORED
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags,
            )
            fun command(action: String) = PendingIntent.getBroadcast(
                // Extras are ignored when Android matches a PendingIntent for UPDATE_CURRENT.
                context, 0, Intent(action).setPackage(context.packageName).setIdentifier(session), flags,
            )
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
            if (!isStillCurrent()) {
                false
            } else {
                manager?.notify(ID, builder.build())
                manager != null
            }
        },
        isServiceCurrent = isServiceCurrent,
    )

    fun createChannel() {
        queue.createChannel()
    }

    fun clear() {
        queue.clear()
    }

    fun syncSettings(settings: AppSettings) {
        queue.syncSettings(settings)
    }

    fun show(
        health: ConnectionHealth,
        session: String?,
        settings: AppSettings,
        isStillValid: () -> Boolean = { true },
    ) {
        queue.show(health, session, settings, isStillValid)
    }

    fun close() {
        queue.close()
    }
}
