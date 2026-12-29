package com.mirage.vpn.vpn

import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

internal class VpnStatePersistence {
    private var persisted: VpnStatusSnapshot? = null

    fun saveIfChanged(snapshot: VpnStatusSnapshot, save: (VpnStatusSnapshot) -> Unit) {
        saveIfChangedChecked(snapshot) {
            save(it)
            true
        }
    }

    fun saveIfChangedChecked(snapshot: VpnStatusSnapshot, save: (VpnStatusSnapshot) -> Boolean): Boolean {
        val state = snapshot.copy(updatedAtMs = 0)
        if (state == persisted) return false
        if (!save(snapshot)) return false
        persisted = state
        return true
    }
}

/**
 * Процессный арбитр поколений для публикации и дисковой записи `vpn_state.json`.
 * При пересоздании [CoreVpnService] в одном процессе `:vpn` мгновенно переводит
 * поколение службы вперёд, отбрасывая любые отложенные записи и broadcast-ы старого экземпляра.
 */
internal class VpnStateWriteGate {
    private val activeServiceGeneration = AtomicLong(0L)
    private val lastUpdatedAtMs = AtomicLong(0L)

    fun acquireServiceGeneration(): Long = activeServiceGeneration.incrementAndGet()

    fun isServiceCurrent(serviceGeneration: Long): Boolean =
        activeServiceGeneration.get() == serviceGeneration

    fun nextMonotonicUpdatedAtMs(nowMs: Long): Long {
        while (true) {
            val prev = lastUpdatedAtMs.get()
            val next = maxOf(nowMs, prev + 1L)
            if (lastUpdatedAtMs.compareAndSet(prev, next)) return next
        }
    }
}

/**
 * Экземплярный публикатор состояния VPN:
 * - Не выполняет Binder IPC и дисковый I/O на вызывающем потоке (в т.ч. под `networkLock` / `TunnelCommands`).
 * - Ограждает дисковую запись и broadcast-уведомления поколением службы и номером публикации.
 * - Закрывает обе очереди в [shutdown] при `onDestroy`, не допуская утечки потоков и поздних записей.
 */
internal class VpnStatePublisher(
    private val gate: VpnStateWriteGate,
    private val notifyStateChanged: (VpnStatusSnapshot) -> Unit,
    private val saveState: (snapshot: VpnStatusSnapshot, canWrite: () -> Boolean) -> Boolean,
    private val readAlwaysOnLockdown: (() -> Pair<Boolean, Boolean>)? = null,
    private val onDiskWriteFailure: (Throwable) -> Unit = {},
    private val onNotifyFailure: (Throwable) -> Unit = {},
    private val diskExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ns-vpn-state-disk").apply { isDaemon = true }
    },
    private val notifyExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ns-vpn-state-notify").apply { isDaemon = true }
    },
) {
    val serviceGeneration: Long = gate.acquireServiceGeneration()
    private val publishSequence = AtomicLong(0L)
    private val persistence = VpnStatePersistence()

    @Volatile
    private var closed = false

    @Volatile
    private var cachedAlwaysOn = false

    @Volatile
    private var cachedLockdown = false

    fun refreshAlwaysOnLockdownAsync() {
        val reader = readAlwaysOnLockdown ?: return
        if (closed) return
        runCatching {
            notifyExecutor.execute {
                if (!gate.isServiceCurrent(serviceGeneration)) return@execute
                runCatching { reader() }.onSuccess { (alwaysOn, lockdown) ->
                    cachedAlwaysOn = alwaysOn
                    cachedLockdown = lockdown
                }
            }
        }
    }

    fun normalizeForMemory(
        snapshot: VpnStatusSnapshot,
        commandId: Long,
        servicePid: Int,
        nowMs: Long,
        previousUpdatedAtMs: Long,
    ): VpnStatusSnapshot = snapshot.copy(
        commandId = commandId,
        alwaysOn = cachedAlwaysOn,
        lockdown = cachedLockdown,
        socksPort = if (snapshot.state == VpnConnectionState.RUNNING) snapshot.socksPort else 0,
        servicePid = servicePid,
        updatedAtMs = gate.nextMonotonicUpdatedAtMs(maxOf(nowMs, previousUpdatedAtMs + 1L)),
    )

    fun enqueue(normalized: VpnStatusSnapshot): Long? {
        if (closed || !gate.isServiceCurrent(serviceGeneration)) return null
        val seq = publishSequence.incrementAndGet()
        val isCurrent: () -> Boolean = {
            gate.isServiceCurrent(serviceGeneration) && publishSequence.get() == seq
        }
        runCatching {
            notifyExecutor.execute {
                if (!isCurrent()) return@execute
                val effective = readAlwaysOnLockdown?.let { reader ->
                    runCatching { reader() }.getOrNull()?.let { (alwaysOn, lockdown) ->
                        cachedAlwaysOn = alwaysOn
                        cachedLockdown = lockdown
                        normalized.copy(alwaysOn = alwaysOn, lockdown = lockdown)
                    }
                } ?: normalized
                if (!isCurrent()) return@execute
                runCatching { notifyStateChanged(effective) }.onFailure(onNotifyFailure)
            }
        }
        runCatching {
            diskExecutor.execute {
                if (!isCurrent()) return@execute
                val effective = normalized.copy(
                    alwaysOn = cachedAlwaysOn,
                    lockdown = cachedLockdown,
                )
                runCatching {
                    persistence.saveIfChangedChecked(effective) { snap ->
                        saveState(snap, isCurrent)
                    }
                }.onFailure(onDiskWriteFailure)
            }
        }
        return seq
    }

    fun shutdown() {
        closed = true
        diskExecutor.shutdown()
        notifyExecutor.shutdown()
    }

    internal fun isShutdown(): Boolean =
        diskExecutor.isShutdown && notifyExecutor.isShutdown
}

/** Renewable subscription. Expiry also handles a UI process that dies without a pause event. */
internal class TrafficObservation {
    private var requestNs = 0L
    private var activeSinceNs: Long? = null

    @Synchronized
    fun update(atNs: Long, active: Boolean, nowNs: Long) {
        if (atNs <= requestNs || atNs > nowNs) return
        activeSinceNs = if (active && nowNs - atNs < LEASE_NS) tokenAt(nowNs) ?: atNs else null
        requestNs = atNs
    }

    @Synchronized
    fun tokenAt(nowNs: Long): Long? =
        activeSinceNs?.takeIf { nowNs - requestNs in 0L until LEASE_NS }

    private companion object {
        const val LEASE_NS = 20_000_000_000L
    }
}

internal class TrafficNotificationUpdates {
    private var checkedAtMs: Long? = null
    private var lastText: String? = null
    private var lastIdle = false
    private var lastStaticShown = false

    fun next(nowMs: Long, observing: Boolean, dozing: Boolean, idle: Boolean, text: () -> String): String? =
        next(nowMs, observing, dozing, idle, interactive = true, staticText = null, text = text)

    fun next(
        nowMs: Long,
        observing: Boolean,
        dozing: Boolean,
        idle: Boolean,
        interactive: Boolean,
        staticText: (() -> String)?,
        text: () -> String,
    ): String? {
        if ((!interactive || dozing) && staticText != null) {
            if (lastStaticShown) return null
            lastStaticShown = true
            checkedAtMs = nowMs
            lastIdle = idle
            val next = staticText()
            if (lastText == next) return null
            lastText = next
            return next
        }
        val returningFromStatic = lastStaticShown
        if (returningFromStatic) {
            lastStaticShown = false
            checkedAtMs = null
        }
        val intervalMs = when {
            dozing -> 30_000L
            observing -> 3_000L
            else -> 15_000L
        }
        // Each instance belongs to one profile and its zero-rate text is constant.
        if (!returningFromStatic && idle && lastIdle) return null
        val lastCheck = checkedAtMs
        val becameIdleInForeground = observing && !dozing && idle && !lastIdle
        if (lastCheck != null && nowMs - lastCheck < intervalMs && !becameIdleInForeground) return null
        checkedAtMs = nowMs
        lastIdle = idle
        val next = text()
        if (lastText == next) return null
        lastText = next
        return next
    }
}
