package com.mirage.vpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mirage.vpn.MainActivity
import com.mirage.vpn.R
import com.mirage.vpn.core.HevConfigGenerator
import com.mirage.vpn.core.HevSession
import com.mirage.vpn.core.HevTunnelBridge
import com.mirage.vpn.core.Hysteria2Engine
import com.mirage.vpn.core.EnginePlan
import com.mirage.vpn.core.ProfileConfigException
import com.mirage.vpn.core.cleanupLegacyHy2Files
import com.mirage.vpn.core.Socks5Client
import com.mirage.vpn.core.planEngine
import com.mirage.vpn.core.isXrayConfigFailure
import com.mirage.vpn.core.withSocksPort
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.core.LatencyTester
import com.mirage.vpn.core.ProxyCoreEngine
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.stopChecked
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import com.mirage.vpn.data.MirageLogger
import com.mirage.vpn.data.MirageStorage
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.TrafficStatsFormatter
import com.mirage.vpn.data.TrafficStatsSnapshot
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.NetworkValidators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

class CoreVpnService : VpnService() {

    companion object {
        // HEV and Xray are process singletons, including across Service recreation.
        private val stateMutex = Mutex()
        private const val TAG = "VPN"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "nullspace_vpn_channel"
        private const val LEGACY_CHANNEL_ID = "mirage_vpn_channel"
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val DISCONNECT_TIMEOUT_MS = 8_000L
        private const val SHUTDOWN_ON_DESTROY_TIMEOUT_MS = 4_000L
        private const val ROAMING_RELOAD_DEBOUNCE_VALIDATED_MS = 350L
        private const val ROAMING_RELOAD_DEBOUNCE_UNVALIDATED_MS = 1_000L
        private const val HOT_RELOAD_TIMEOUT_MS = 6_000L
        private const val POST_RELOAD_VERIFY_DELAY_MS = 1_500L
        private const val POST_RELOAD_VERIFY_TIMEOUT_MS = 4_000
        private const val STALL_CHECK_INTERVAL_MS = 15_000L
        private const val STALL_TX_THRESHOLD_BYTES = 8L * 1024L
        private const val STALL_TUN_TX_THRESHOLD_BYTES = 4L * 1024L
        private const val STALL_RECOVERY_COOLDOWN_MS = 25_000L
        private const val FULL_RECONNECT_COOLDOWN_MS = 15_000L
        private const val MAX_CONSECUTIVE_FULL_RECONNECTS = 2
        private const val HEALTH_LOG_INTERVAL_MS = 30L * 60L * 1000L

        internal fun shouldTriggerHotReload(
            lastNonNullNetworkId: String?,
            previousTransport: String,
            newNetworkId: String?,
            isRunning: Boolean,
        ): Boolean {
            if (!isRunning || newNetworkId == null || lastNonNullNetworkId == null) return false
            return newNetworkId != lastNonNullNetworkId || previousTransport == "NONE"
        }

        internal fun shouldReloadOnLinkChange(
            prevSignature: String?,
            newSignature: String?,
            isRunning: Boolean,
        ): Boolean {
            if (!isRunning || prevSignature.isNullOrBlank() || newSignature.isNullOrBlank()) return false
            return prevSignature != newSignature
        }

        internal fun isStallSuspected(
            tunTxDelta: Long,
            tunRxDelta: Long,
            uidTxDelta: Long,
            uidRxDelta: Long,
        ): Boolean =
            (tunTxDelta > STALL_TUN_TX_THRESHOLD_BYTES && tunRxDelta == 0L) ||
                (uidTxDelta > STALL_TX_THRESHOLD_BYTES && uidRxDelta == 0L)

        internal fun canAttemptAutoRecovery(
            consecutiveAttempts: Int,
            lastAttemptMs: Long,
            nowMs: Long,
            maxAttempts: Int = MAX_CONSECUTIVE_FULL_RECONNECTS,
            cooldownMs: Long = FULL_RECONNECT_COOLDOWN_MS,
        ): Boolean =
            consecutiveAttempts < maxAttempts && (lastAttemptMs == 0L || nowMs - lastAttemptMs >= cooldownMs)
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = TunnelCommands(serviceScope)

    private val xrayEngine by lazy { XrayCoreEngine(applicationContext) }
    private val hysteriaEngine by lazy { Hysteria2Engine(applicationContext) }

    @Volatile
    private var currentState: VpnConnectionState = VpnConnectionState.STOPPED

    @Volatile
    private var currentSnapshot: VpnStatusSnapshot = VpnStatusSnapshot(
        state = VpnConnectionState.STOPPED,
        servicePid = Process.myPid(),
        updatedAtMs = System.currentTimeMillis(),
    )

    private var acceptedCommandId = 0L
    private var hevSession: HevSession? = null
    private var xrayConfigured = false

    private var engineLaunch: Any? = null
    private var activeEngine: ProxyCoreEngine? = null
    private var activeConfigToRun: String? = null
    private var activeSocksPort: Int = 0
    private var activeSocksAuth: SocksCredentials? = null
    private var activeBootstrapDns: String = NetworkValidators.DEFAULT_DNS_STRING
    private val tun = TunOwner<ParcelFileDescriptor>()
    private val tunInterface get() = tun.current
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkLock = Any()
    @Volatile
    private var networkRevision = 0L

    @Volatile
    private var currentUnderlyingNetwork: Network? = null

    @Volatile
    private var lastNonNullUnderlyingNetwork: Network? = null

    @Volatile
    private var currentUnderlyingTransport: String = "NONE"

    @Volatile
    private var currentUnderlyingValidated: Boolean = false

    @Volatile
    private var currentUnderlyingLinkSignature: String? = null

    @Volatile
    private var roamingReloadJob: Job? = null

    private val alerts by lazy { ConnectionAlerts(this) }
    private val outage = Outage()
    private val monitorWake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var stallSuspected = false
    @Volatile private var verifyReload = false

    private val recoveryLock = Any()
    private var lastFullReconnectMs: Long = 0L
    private var consecutiveFullReconnects: Int = 0
    private var lastRecoveryNetworkId: String? = null
    private var lastStallRecoveryMs: Long = 0L

    private fun resetRecoveryState(clearNetworkId: Boolean = true) {
        synchronized(recoveryLock) {
            consecutiveFullReconnects = 0
            lastFullReconnectMs = 0L
            lastStallRecoveryMs = 0L
            if (clearNetworkId) {
                lastRecoveryNetworkId = null
            }
        }
    }

    @Volatile
    private var statsJob: Job? = null

    @Volatile
    private var monitorJob: Job? = null

    @Volatile
    private var stallWatchdogJob: Job? = null

    @Volatile
    private var healthJob: Job? = null

    @Volatile
    private var activeSessionId: String? = null

    private fun generateSessionId(): String =
        "%06x".format(Locale.US, Random.nextInt(0x1000000))

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                VpnIpc.ACTION_MONITOR_CHANGED -> monitorWake.trySend(Unit)
                ConnectionAlerts.RECONNECT, ConnectionAlerts.SWITCH -> {
                    val snapshot = currentSnapshot
                    if (snapshot.state != VpnConnectionState.RUNNING || !snapshot.health.failed ||
                        intent.getStringExtra(ConnectionAlerts.SESSION) != activeSessionId
                    ) return
                    val profile = snapshot.profileId ?: return
                    val id = snapshot.operationId
                    if (intent.action == ConnectionAlerts.RECONNECT) {
                        requestStart(profile, expected = id, isInternalReconnect = true)
                    } else serviceScope.launch {
                        val profiles = MirageStorage.readProfiles(applicationContext)
                        commands.commit(id) {
                            if (!currentSnapshot.health.failed) return@commit
                            val next = FailoverSelector.pickNextFailoverCandidate(profiles, setOf(profile))
                            if (next != null) {
                                requestStart(next.id, expected = id, failoverTriedIds = setOf(profile))
                            } else confirmLoss(ConnectionHealth.EXHAUSTED, MirageStorage.readSettings(applicationContext))
                        }
                    }
                }
                VpnIpc.ACTION_REQUEST_STATE -> verifyLiveStateAndPublish()
                VpnIpc.ACTION_CMD_STOP -> {
                    val id = intent.getLongExtra(VpnIpc.EXTRA_COMMAND_ID, 0)
                    if (id == VpnIpc.pendingStop(applicationContext)) requestStop("IPC_CMD_STOP", commandId = id)
                }
            }
        }
    }

    private val dozeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED) return
            val idle = getSystemService(PowerManager::class.java)?.isDeviceIdleMode ?: false
            val params = LinkedHashMap<String, Any?>(2)
            params["idle"] = idle
            activeSessionId?.let { params["sid"] = it }
            MirageLogger.i(applicationContext, "SYS", "Смена режима Doze", params)
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            stateMutex.withLock {
                // Yield even if we acquired the process lock on the main thread.
                kotlinx.coroutines.yield()
                cleanupLegacyHy2Files(cacheDir)
                MirageStorage.saveActiveSocksAuth(applicationContext, null)
            }
        }
        ensureNotificationChannel()
        alerts.createChannel()
        VpnIpc.registerInternalReceiver(
            this,
            commandReceiver,
            VpnIpc.ACTION_REQUEST_STATE,
            VpnIpc.ACTION_CMD_STOP,
            VpnIpc.ACTION_MONITOR_CHANGED,
            ConnectionAlerts.RECONNECT,
            ConnectionAlerts.SWITCH,
        )
        runCatching {
            ContextCompat.registerReceiver(
                this,
                dozeReceiver,
                IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { err ->
            MirageLogger.w(applicationContext, "SYS", "Ошибка registerReceiver(dozeReceiver)", throwable = err)
        }
        MirageLogger.i(applicationContext, TAG, "CoreVpnService создан", mapOf("pid" to Process.myPid()))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: "null"
        MirageLogger.d(applicationContext, TAG, "onStartCommand", mapOf("action" to action, "startId" to startId, "state" to currentState.name))
        val commandId = intent?.getLongExtra(VpnIpc.EXTRA_COMMAND_ID, 0L) ?: 0L
        when (intent?.action) {
            VpnIpc.ACTION_STOP -> requestStop("ACTION_STOP", startId = startId, commandId = commandId.takeIf { it != 0L })
            VpnIpc.ACTION_START, VpnService.SERVICE_INTERFACE, null -> {
                val profileId = intent?.getStringExtra(VpnIpc.EXTRA_PROFILE_ID)
                val pendingStop = if (commandId != 0L) VpnIpc.pendingStop(applicationContext) else null
                if (pendingStop != null) {
                    promoteToForeground("Отключение...")
                    requestStop("STOP_BEFORE_START", startId = startId, commandId = pendingStop)
                } else {
                    // Always-on launches have no command ID. Carry the last UI command
                    // forward so it cannot be confused with a newly queued START.
                    val accepted = commandId.takeIf { it != 0L }
                        ?: runCatching { VpnIpc.lastStartId(applicationContext) }.getOrNull()
                    requestStart(profileId, startId = startId, commandId = accepted)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        MirageLogger.i(applicationContext, TAG, "Задача приложения смахнута (onTaskRemoved)", mapOf("state" to currentState.name))
        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        MirageLogger.w(applicationContext, TAG, "Система отозвала разрешение VPN (onRevoke)", mapOf("state" to currentState.name))
        requestStop(initiator = "ON_REVOKE")
    }

    override fun onDestroy() {
        MirageLogger.i(applicationContext, TAG, "CoreVpnService уничтожается (onDestroy)", mapOf("state" to currentState.name))
        runCatching { unregisterReceiver(commandReceiver) }.onFailure { err ->
            MirageLogger.w(applicationContext, TAG, "Ошибка unregisterReceiver(commandReceiver)", throwable = err)
        }
        runCatching { unregisterReceiver(dozeReceiver) }.onFailure { err ->
            MirageLogger.w(applicationContext, "SYS", "Ошибка unregisterReceiver(dozeReceiver)", throwable = err)
        }
        commands.close()
        alerts.clear()
        serviceScope.cancel()
        if (currentSnapshot.state != VpnConnectionState.STOPPED) {
            publishState(VpnStatusSnapshot(state = VpnConnectionState.STOPPED, operationId = currentSnapshot.operationId))
        }
        // Queue before returning to Android, but never perform JNI or wait on the main thread.
        CoroutineScope(Dispatchers.Main.immediate).launch(start = CoroutineStart.UNDISPATCHED) {
            stateMutex.withLock {
                withContext(Dispatchers.IO) {
                    runCatching {
                        deadline(SHUTDOWN_ON_DESTROY_TIMEOUT_MS) {
                            try {
                                stopInternalLocked()
                            } finally {
                                hysteriaEngine.release()
                            }
                        }
                    }.onFailure { err ->
                        MirageLogger.e(applicationContext, TAG, "Не завершена очистка VPN", throwable = err)
                        if (hevSession != null || activeEngine != null || hysteriaEngine.isRunning()) {
                            resetStalledVpnProcess()
                        }
                    }
                }
            }
        }
        super.onDestroy()
    }

    private fun resetStalledVpnProcess() {
        // Never terminate the UI process, even if the manifest changes.
        if (android.app.Application.getProcessName() != "$packageName:vpn") return
        android.util.Log.e(TAG, "Не удалось завершить нативную операцию. Остановка процесса VPN")
        runCatching { hysteriaEngine.terminateChildOnTimeout() }
        Process.killProcess(Process.myPid())
    }

    private suspend fun deadline(timeoutMs: Long, action: suspend () -> Unit) {
        withTunnelDeadline(timeoutMs, ::resetStalledVpnProcess, action = action)
            ?: error("Превышено время операции VPN (${timeoutMs / 1000} с)")
    }

    private fun verifyLiveStateAndPublish() {
        serviceScope.launch {
            if (!stateMutex.tryLock()) return@launch
            try {
                val snapshot = currentSnapshot
                val id = snapshot.operationId
                if (currentState == VpnConnectionState.RUNNING && snapshot.socksPort > 0) {
                    val alive = runCatching {
                        withTunnelDeadline(DISCONNECT_TIMEOUT_MS, ::resetStalledVpnProcess) {
                            nativeCall {
                                tunInterface?.fileDescriptor?.valid() == true &&
                                    HevTunnelBridge.isRunning() && activeEngine?.isRunning() == true
                            }
                        } == true
                    }.getOrDefault(false)
                    if (!alive) {
                        if (!scheduleFullReconnect("STATE_SYNC_BROKEN", id)) {
                            holdOrStop(id, "Туннель неожиданно прервался")
                        }
                        return@launch
                    }
                }
                commands.commit(id) { publishState(currentSnapshot) }
            } finally {
                stateMutex.unlock()
            }
        }
    }

    private fun transitionState(
        newState: VpnConnectionState,
        initiator: String,
        opId: Long,
        durationMs: Long? = null,
    ) {
        val oldState = currentState
        currentState = newState
        val params = LinkedHashMap<String, Any?>()
        params["transition"] = "${oldState.name}->${newState.name}"
        params["initiator"] = initiator
        params["opId"] = opId
        activeSessionId?.let { params["sid"] = it }
        if (durationMs != null) params["durationMs"] = durationMs
        MirageLogger.i(applicationContext, TAG, "Смена состояния VPN", params)
    }

    private fun cancelReloads() {
        roamingReloadJob?.cancel()
        monitorJob?.cancel()
        stallWatchdogJob?.cancel()
        verifyReload = false
        stallSuspected = false
    }

    private fun requestStart(
        profileId: String?,
        startId: Int? = null,
        expected: Long? = null,
        failoverTriedIds: Set<String> = emptySet(),
        isInternalReconnect: Boolean = false,
        retryFromHeldTun: Boolean = false,
        commandId: Long? = null,
    ): Boolean = commands.submit(startId, expected, onAccepted = {
        commandId?.let { acceptedCommandId = it }
        cancelReloads()
        if (startId != null) {
            alerts.clear()
            outage.recovered()
            promoteToForeground("Подключение...")
            resetRecoveryState()
        }
    }) { opId ->
        var selected: VpnProfile? = null
        var next: VpnProfile? = null
        val failedLink = currentUnderlyingNetwork?.takeIf { currentUnderlyingValidated }?.toString()
        var replacing = false
        try {
            // The budget includes queueing and teardown of the previous profile.
            deadline(CONNECT_TIMEOUT_MS) {
                stateMutex.withLock {
                    if (!commands.isCurrent(opId)) return@withLock
                    val started = SystemClock.elapsedRealtime()
                    val (_, profiles, settings) = MirageStorage.readLibrary(applicationContext)
                    val target = profileId ?: settings.selectedProfileId
                    val profile = if (target == null) {
                        profiles.firstOrNull() ?: error("Нет профиля для подключения")
                    } else {
                        profiles.firstOrNull { it.id == target } ?: error("Выбранный профиль больше недоступен")
                    }
                    selected = profile
                    val policy = TunPolicy.resolve(applicationContext, settings)
                    if (currentState != VpnConnectionState.STOPPED || hasResources()) {
                        replacing = true
                        commands.commit(opId) {
                            if (failoverTriedIds.isNotEmpty() && !isInternalReconnect) {
                                outage.confirm(ConnectionHealth.PATH_UNAVAILABLE)
                                alerts.show(ConnectionHealth.SWITCHING, activeSessionId, settings)
                            }
                            transitionState(VpnConnectionState.STARTING, "switch", opId)
                            publishState(VpnStatusSnapshot(
                                state = VpnConnectionState.STARTING, profileId = profile.id, operationId = opId,
                                profileName = profile.name, failoverActive = settings.autoFailoverEnabled,
                                health = when {
                                    isInternalReconnect -> ConnectionHealth.RECONNECTING
                                    failoverTriedIds.isNotEmpty() -> ConnectionHealth.SWITCHING
                                    else -> ConnectionHealth.CHECKING
                                },
                            ))
                        }
                        stopInternalLocked(keepTun = true)
                        replacing = false
                    }
                    if (settings.autoFailoverEnabled && !isInternalReconnect) {
                        next = Outage.next(profiles, profile.id, failoverTriedIds)
                    }
                    connectLocked(profile, settings, policy, opId, started, failoverTriedIds, isInternalReconnect)
                }
            }
        } catch (cancelled: CancellationException) {
            // The successor (including onDestroy) owns cleanup under stateMutex.
            throw cancelled
        } catch (err: Throwable) {
            val msg = err.message ?: err.javaClass.simpleName
            MirageLogger.e(applicationContext, TAG, "Сбой запуска туннеля: $msg", mapOf("opId" to opId), err)
            val backup = next
            val failed = selected
            val badProfile = err is ProfileConfigException || (err is Exception && isXrayConfigFailure(err))
            if (badProfile && backup != null && failed != null) {
                requestStart(backup.id, expected = opId, failoverTriedIds = failoverTriedIds + failed.id)
            } else {
                val temporary = isInternalReconnect && !retryFromHeldTun && !badProfile && failed != null &&
                    !replacing && err !is IllegalArgumentException
                holdOrStop(
                    opId, msg, failed?.id ?: profileId,
                    exhausted = badProfile && !isInternalReconnect && failed != null,
                    recovery = if (temporary) HeldTunRecovery(failedLink) else null,
                )
            }
        }
    }

    private suspend fun connectLocked(
        profile: VpnProfile,
        settings: AppSettings,
        policy: TunPolicy,
        opId: Long,
        connectStartMs: Long,
        failoverTriedIds: Set<String>,
        isInternalReconnect: Boolean,
    ) {
        val sid = generateSessionId()
        val effectiveMtu = policy.mtu
        val isHy2 = profile.protocol == ProfileProtocol.HYSTERIA2
        val initialEngineName = if (isHy2 && !settings.hy2ViaXray) hysteriaEngine.name else xrayEngine.name

        val accepted = commands.commit(opId) {
            activeSessionId = sid
            outage.switched(failoverTriedIds)
            if (isInternalReconnect && outage.failure != null) {
                alerts.show(ConnectionHealth.RECONNECTING, sid, settings)
            }
            if (failoverTriedIds.isNotEmpty() && !isInternalReconnect && outage.failure == null) {
                outage.confirm(ConnectionHealth.PATH_UNAVAILABLE)
                alerts.show(ConnectionHealth.SWITCHING, sid, settings)
            }
            transitionState(
                VpnConnectionState.STARTING,
                initiator = if (isInternalReconnect) "auto_reconnect" else "startTunnel",
                opId = opId,
            )
            publishState(
                VpnStatusSnapshot(
                    state = VpnConnectionState.STARTING,
                    profileId = profile.id,
                    profileName = profile.name,
                    engineName = initialEngineName,
                    health = when {
                        isInternalReconnect -> ConnectionHealth.RECONNECTING
                        failoverTriedIds.isNotEmpty() -> ConnectionHealth.SWITCHING
                        else -> ConnectionHealth.CHECKING
                    },
                    mtu = effectiveMtu,
                    operationId = opId,
                ),
            )
            promoteToForeground("Подключение: ${profile.name}")
        }
        if (!accepted) return
        val tEngine = SystemClock.elapsedRealtime()
        val (plan, socksAuth) = withSocksPort(rollback = { stopInternalLocked(keepTun = true) }) { auth ->
            var prepared = prepareEngineAndConfig(profile, auth, settings)
            try {
                startEngine(if (prepared.nativeHy2) hysteriaEngine else xrayEngine, prepared.config, auth.port, opId)
            } catch (e: Exception) {
                if (e is CancellationException || !isHy2 || prepared.nativeHy2 || !isXrayConfigFailure(e)) throw e
                stopInternalLocked(keepTun = true)
                prepared = prepareEngineAndConfig(profile, auth, settings.copy(hy2ViaXray = false))
                    .copy(fallbackReason = e.message)
                startEngine(hysteriaEngine, prepared.config, auth.port, opId)
            }
            waitForSocksPort(auth, checkNotNull(activeEngine), timeoutMs = 4_000)
            prepared to auth
        }
        val engineStartMs = SystemClock.elapsedRealtime() - tEngine
        val engine = checkNotNull(activeEngine)
        val displayEngineName = if (isHy2 && !plan.nativeHy2) "Xray-core (Hy2)" else engine.name
        val socksPort = socksAuth.port
        activeConfigToRun = plan.config
        activeSocksPort = socksPort
        activeSocksAuth = socksAuth
        activeBootstrapDns = settings.dnsServer
        MirageStorage.saveActiveSocksAuth(applicationContext, socksAuth)

        val tTun = SystemClock.elapsedRealtime()
        val pfd = tun.acquire(policy, { it.fileDescriptor.valid() }, ::establishTunInterface)
        val tunEstablishMs = SystemClock.elapsedRealtime() - tTun
        MirageLogger.i(
            applicationContext,
            TAG,
            "TUN-интерфейс открыт",
            mapOf(
                "sid" to sid,
                "fd" to pfd.fd,
                "mtu" to effectiveMtu,
                "ipv6" to settings.ipv6Enabled,
                "splitMode" to settings.splitTunnelMode.name,
            ),
        )

        val yaml = HevConfigGenerator.buildYaml(
            mtu = effectiveMtu,
            socksPort = socksPort,
            ipv6Enabled = settings.ipv6Enabled,
            socksUser = socksAuth.username,
            socksPassword = socksAuth.password,
        )
        hevSession = HevSession(File(cacheDir, "hev_tunnel.yml"), yaml)

        val tHev = SystemClock.elapsedRealtime()
        startBridge()
        val hevStartMs = SystemClock.elapsedRealtime() - tHev
        check(nativeCall { engine.isRunning() }) { "Ядро остановилось при запуске HEV" }
        registerUnderlyingNetworkCallback()

        val totalMs = SystemClock.elapsedRealtime() - connectStartMs
        commands.commit(opId) {
            transitionState(VpnConnectionState.RUNNING, initiator = "startTunnel", opId = opId, durationMs = totalMs)
            if (totalMs > 5_000L) {
                MirageLogger.w(applicationContext, TAG, "Медленное подключение VPN", mapOf("totalMs" to totalMs, "engineReadyMs" to engineStartMs, "tunMs" to tunEstablishMs, "hevMs" to hevStartMs))
            } else {
                MirageLogger.d(applicationContext, TAG, "Тайминги запуска", mapOf("totalMs" to totalMs, "engineReadyMs" to engineStartMs, "tunMs" to tunEstablishMs, "hevMs" to hevStartMs))
            }
            publishState(
                VpnStatusSnapshot(
                    state = VpnConnectionState.RUNNING,
                    profileId = profile.id,
                    profileName = profile.name,
                    engineName = displayEngineName,
                    health = if (settings.monitorEnabled || settings.autoFailoverEnabled || outage.failure != null)
                        ConnectionHealth.CHECKING else ConnectionHealth.HEALTHY,
                    networkNotice = plan.notice(),
                    failoverActive = settings.autoFailoverEnabled,
                    mtu = effectiveMtu,
                    socksPort = socksPort,
                    connectedSinceMs = System.currentTimeMillis(),
                    operationId = opId,
                ),
            )
            promoteToForeground("${profile.name} • MTU $effectiveMtu")
            startTrafficStatsLoop(profile.name)
            startSilentStallWatchdog()
            startHealthLoop(sid)
            startConnectionMonitor(profile.id, settings, opId)
            MirageLogger.i(applicationContext, TAG, "Туннель активен", mapOf("sid" to sid, "mtu" to effectiveMtu, "engine" to displayEngineName, "totalMs" to totalMs))
        }
        if (commands.isCurrent(opId)) MirageLogger.logHealthSnapshot(applicationContext, "start", sid)
    }

    private fun requestStop(
        initiator: String,
        errorMessage: String? = null,
        startId: Int? = null,
        expected: Long? = null,
        commandId: Long? = null,
    ) = commands.submit(startId, expected, onAccepted = {
        commandId?.let { acceptedCommandId = it }
        cancelReloads()
        alerts.clear()
        outage.recovered()
    }) { opId ->
        var failure = errorMessage
        try {
            deadline(DISCONNECT_TIMEOUT_MS) {
                stateMutex.withLock {
                    val current = commands.commit(opId) {
                        transitionState(VpnConnectionState.STOPPING, initiator, opId)
                        publishState(currentSnapshot.copy(state = VpnConnectionState.STOPPING, operationId = opId))
                    }
                    if (!current) return@withLock
                    stopInternalLocked()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            failure = "Не подтверждена остановка VPN: ${err.message}"
            MirageLogger.e(applicationContext, TAG, failure, throwable = err)
        }
        commands.commit(opId) { latestStartId ->
            transitionState(VpnConnectionState.STOPPED, initiator, opId)
            activeSessionId = null
            resetRecoveryState()
            publishState(VpnStatusSnapshot(
                state = VpnConnectionState.STOPPED, errorMessage = failure, operationId = opId,
            ))
            if (stopSelfResult(latestStartId)) stopForegroundCompat()
        }
    }

    private suspend fun prepareEngineAndConfig(
        profile: VpnProfile, auth: SocksCredentials, settings: AppSettings,
    ): EnginePlan {
        val plan = planEngine(profile, settings, auth) { config ->
            xrayConfigured = true
            nativeCall {
                xrayEngine.registerDialerController({ fd -> protect(fd) }, settings.dnsServer)
                xrayEngine.validateConfig(config)
            }
        }
        if (plan.nativeHy2) {
            if (xrayConfigured) {
                nativeCall { xrayEngine.registerDialerController(null) }
                xrayConfigured = false
            }
            hysteriaEngine.socksAuth = auth
            MirageLogger.w(applicationContext, TAG, plan.notice(), mapOf("reason" to plan.fallbackReason))
        }
        return plan
    }

    private fun hasResources() = hevSession != null || activeEngine != null || tunInterface != null || xrayConfigured

    private suspend fun startEngine(engine: ProxyCoreEngine, cfg: String, port: Int, id: Long) {
        check(activeEngine == null) { "Не подтверждена остановка предыдущего ядра" }
        // Even a partially completed start must be accounted for during rollback.
        activeEngine = engine
        val launch = Any()
        engineLaunch = launch
        if (engine === hysteriaEngine) {
            hysteriaEngine.onUnexpectedExit = { code ->
                // Never wait for stateMutex on the child's own mutex. A failed
                // start belongs to the connect/reload error handler.
                serviceScope.launch {
                    stateMutex.withLock {
                        if (engineLaunch === launch && activeEngine === engine &&
                            currentState == VpnConnectionState.RUNNING && currentSnapshot.state == VpnConnectionState.RUNNING
                        ) {
                            val message = "Ядро Hysteria 2 аварийно завершилось (код $code)"
                            if (!scheduleFullReconnect("HY2_CRASH", id)) {
                                holdOrStop(id, message)
                            }
                        }
                    }
                }
            }
        }
        if (engine === xrayEngine) {
            nativeCall { engine.start(cfg, port).getOrThrow() }
        } else {
            engine.start(cfg, port).getOrThrow()
        }
    }

    private suspend fun startBridge() {
        val pfd = checkNotNull(tunInterface) { "Отсутствует TUN" }
        check(pfd.fileDescriptor.valid()) { "Дескриптор TUN закрыт" }
        val session = checkNotNull(hevSession) { "Отсутствуют параметры HEV" }
        session.prepare()
        nativeCall { session.start(pfd.fd) }
    }

    private suspend fun stopInternalLocked(keepTun: Boolean = false) {
        statsJob?.cancel()
        statsJob = null
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
        healthJob?.cancel()
        healthJob = null
        monitorJob?.cancel()
        monitorJob = null
        roamingReloadJob?.cancel()
        roamingReloadJob = null
        verifyReload = false
        stallSuspected = false
        var failure: Throwable? = null
        suspend fun cleanup(action: suspend () -> Unit) {
            try {
                action()
            } catch (err: Throwable) {
                failure?.addSuppressed(err) ?: run { failure = err }
            }
        }

        cleanup { unregisterUnderlyingNetworkCallback() }
        cleanup { VpnIpc.notifyTrafficStats(applicationContext, TrafficStatsSnapshot()) }
        cleanup {
            hevSession?.let { session ->
                try {
                    nativeCall { session.stop() }
                } finally {
                    session.deleteConfig()
                }
                hevSession = null
            }
        }
        cleanup {
            engineLaunch = null
            activeEngine?.let { engine -> nativeCall { engine.stopChecked() } }
            activeEngine = null
        }
        if (!keepTun) cleanup { tun.close() }
        activeConfigToRun = null
        activeSocksPort = 0
        activeSocksAuth = null
        hysteriaEngine.socksAuth = null
        cleanup { MirageStorage.saveActiveSocksAuth(applicationContext, null) }
        if (xrayConfigured && activeEngine == null) {
            cleanup {
                nativeCall { xrayEngine.registerDialerController(null) }
                xrayConfigured = false
            }
        }
        failure?.let { throw it }
    }

    private fun establishTunInterface(policy: TunPolicy): ParcelFileDescriptor {
        val builder = Builder()
            .setSession("NullSpace VPN")
            .setMtu(policy.mtu)
            .setMetered(false)
            .setUnderlyingNetworks(null)
            .addAddress("198.18.0.1", 24)
        if (policy.ipv6) builder.addAddress("fc00::1", 128)
        for ((addr, prefix) in policy.routes()) builder.addRoute(addr, prefix)
        policy.dns.forEach { builder.addDnsServer(it) }

        if (!policy.includeOnly) builder.addDisallowedApplication(packageName)
        for ((pkg, uid) in policy.apps) {
            check(packageManager.getPackageUid(pkg, 0) == uid && uid != Process.myUid()) {
                "Изменился UID приложения $pkg, повторите подключение"
            }
            if (policy.includeOnly) builder.addAllowedApplication(pkg)
            else builder.addDisallowedApplication(pkg)
        }
        return checkNotNull(builder.establish()) { "Android не разрешил создать VPN-интерфейс" }
    }

    private fun startTrafficStatsLoop(profileName: String) {
        statsJob?.cancel()
        val id = currentSnapshot.operationId
        statsJob = serviceScope.launch {
            var baseTxBytes = 0L
            var baseRxBytes = 0L
            var prevRawTx = 0L
            var prevRawRx = 0L
            var prevTx = 0L
            var prevRx = 0L
            var prevTimeMs = SystemClock.elapsedRealtime()
            var initialized = false
            var tick = 0
            val nm = getSystemService(NotificationManager::class.java)

            while (isActive && currentState == VpnConnectionState.RUNNING) {
                delay(1_000L)
                if (!isActive || currentState != VpnConnectionState.RUNNING) break
                // Do not mistake a deliberate stop inside a reload for a bridge crash.
                if (!stateMutex.tryLock()) continue
                val raw = try {
                    if (!commands.isCurrent(id)) break
                    if (!HevTunnelBridge.isRunning()) {
                        if (!scheduleFullReconnect("HEV_EXIT", id)) {
                            holdOrStop(id, "HEV неожиданно завершился")
                        }
                        break
                    }
                    runCatching { HevTunnelBridge.stats() }.getOrNull()
                } finally {
                    stateMutex.unlock()
                }
                if (raw != null && raw.size >= 4) {
                    val nowMs = SystemClock.elapsedRealtime()
                    val rawTx = raw[1].coerceAtLeast(0L)
                    val rawRx = raw[3].coerceAtLeast(0L)
                    if (initialized && rawTx < prevRawTx) {
                        baseTxBytes += prevRawTx
                    }
                    if (initialized && rawRx < prevRawRx) {
                        baseRxBytes += prevRawRx
                    }
                    prevRawTx = rawTx
                    prevRawRx = rawRx
                    val txBytes = baseTxBytes + rawTx
                    val rxBytes = baseRxBytes + rawRx
                    val txBps = if (initialized) {
                        TrafficStatsFormatter.computeRateBytesPerSec(prevTx, txBytes, nowMs - prevTimeMs)
                    } else {
                        0L
                    }
                    val rxBps = if (initialized) {
                        TrafficStatsFormatter.computeRateBytesPerSec(prevRx, rxBytes, nowMs - prevTimeMs)
                    } else {
                        0L
                    }
                    prevTx = txBytes
                    prevRx = rxBytes
                    prevTimeMs = nowMs
                    initialized = true

                    VpnIpc.notifyTrafficStats(
                        applicationContext,
                        TrafficStatsSnapshot(
                            txBytes = txBytes,
                            rxBytes = rxBytes,
                            txBytesPerSec = txBps,
                            rxBytesPerSec = rxBps,
                        ),
                    )
                    tick++
                    if (tick % 3 == 0 && nm != null) {
                        val text = "$profileName • ↓ ${TrafficStatsFormatter.formatRate(rxBps)} ↑ ${TrafficStatsFormatter.formatRate(txBps)}"
                        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(text)) }
                    }
                }
            }
        }
    }

    private fun startSilentStallWatchdog() {
        stallWatchdogJob?.cancel()
        stallWatchdogJob = serviceScope.launch {
            val uid = Process.myUid()
            var prevUidTx = TrafficStats.getUidTxBytes(uid)
            var prevUidRx = TrafficStats.getUidRxBytes(uid)
            val initHev = runCatching { HevTunnelBridge.stats() }.getOrNull()
            var prevTunTx = if (initHev != null && initHev.size >= 4) initHev[1].coerceAtLeast(0L) else -1L
            var prevTunRx = if (initHev != null && initHev.size >= 4) initHev[3].coerceAtLeast(0L) else -1L

            while (isActive && currentState == VpnConnectionState.RUNNING) {
                delay(STALL_CHECK_INTERVAL_MS)
                if (!isActive || currentState != VpnConnectionState.RUNNING) break

                val curUidTx = TrafficStats.getUidTxBytes(uid)
                val curUidRx = TrafficStats.getUidRxBytes(uid)
                val curHev = runCatching { HevTunnelBridge.stats() }.getOrNull()
                val curTunTx = if (curHev != null && curHev.size >= 4) curHev[1].coerceAtLeast(0L) else -1L
                val curTunRx = if (curHev != null && curHev.size >= 4) curHev[3].coerceAtLeast(0L) else -1L

                if (currentUnderlyingNetwork == null ||
                    currentUnderlyingTransport == "NONE" ||
                    roamingReloadJob?.isActive == true
                ) {
                    prevUidTx = curUidTx
                    prevUidRx = curUidRx
                    prevTunTx = curTunTx
                    prevTunRx = curTunRx
                    continue
                }

                if ((curTunTx >= 0L && prevTunTx >= 0L && curTunTx < prevTunTx) ||
                    (curTunRx >= 0L && prevTunRx >= 0L && curTunRx < prevTunRx)
                ) {
                    prevUidTx = curUidTx
                    prevUidRx = curUidRx
                    prevTunTx = curTunTx
                    prevTunRx = curTunRx
                    continue
                }

                val tunTxDelta = if (prevTunTx >= 0L && curTunTx >= 0L) (curTunTx - prevTunTx).coerceAtLeast(0L) else 0L
                val tunRxDelta = if (prevTunRx >= 0L && curTunRx >= 0L) (curTunRx - prevTunRx).coerceAtLeast(0L) else 0L
                val uidTxDelta = if (prevUidTx >= 0L && curUidTx >= 0L) (curUidTx - prevUidTx).coerceAtLeast(0L) else 0L
                val uidRxDelta = if (prevUidRx >= 0L && curUidRx >= 0L) (curUidRx - prevUidRx).coerceAtLeast(0L) else 0L

                prevUidTx = curUidTx
                prevUidRx = curUidRx
                prevTunTx = curTunTx
                prevTunRx = curTunRx

                if (tunRxDelta > 0L) {
                    synchronized(recoveryLock) {
                        consecutiveFullReconnects = 0
                    }
                }

                if (isStallSuspected(tunTxDelta, tunRxDelta, uidTxDelta, uidRxDelta)) {
                    stallSuspected = true
                    monitorWake.trySend(Unit)
                }
            }
        }
    }

    private fun startHealthLoop(sessionId: String) {
        healthJob?.cancel()
        healthJob = serviceScope.launch {
            while (isActive && currentState == VpnConnectionState.RUNNING) {
                delay(HEALTH_LOG_INTERVAL_MS)
                if (!isActive || currentState != VpnConnectionState.RUNNING) break
                MirageLogger.logHealthSnapshot(applicationContext, "periodic", sessionId)
            }
        }
    }

    // Called under the command generation lock. One notification is updated in place.
    private fun confirmLoss(cause: ConnectionHealth, settings: AppSettings) {
        val changed = outage.confirm(cause)
        val health = outage.failure ?: return
        val rechecked = currentSnapshot.health == ConnectionHealth.CHECKING
        if (currentSnapshot.health != health) publishState(currentSnapshot.copy(health = health))
        if (changed || rechecked) {
            alerts.show(health, activeSessionId, settings)
            MirageLogger.w(applicationContext, TAG, health.title)
        }
    }

    // A failed internal start must not remove an established VPN route. Only an
    // explicit STOP (or Android revocation) releases this descriptor.
    private fun holdOrStop(
        id: Long,
        message: String,
        profileId: String? = currentSnapshot.profileId,
        exhausted: Boolean = false,
        recovery: HeldTunRecovery? = HeldTunRecovery(currentUnderlyingNetwork?.takeIf { currentUnderlyingValidated }?.toString()),
    ) {
        commands.submit(expected = id, onAccepted = ::cancelReloads) { op ->
            stateMutex.withLock {
                if (!commands.isCurrent(op)) return@withLock
                if (tunInterface?.fileDescriptor?.valid() != true) {
                    requestStop("connect_error", message, expected = op)
                    return@withLock
                }
                val stopped = runCatching {
                    deadline(DISCONNECT_TIMEOUT_MS) { stopInternalLocked(keepTun = true) }
                }.isSuccess
                coroutineContext.ensureActive()
                val settings = MirageStorage.readSettings(applicationContext)
                commands.commit(op) {
                    transitionState(VpnConnectionState.RUNNING, "blocked", op)
                    val health = if (settings.autoFailoverEnabled && exhausted) ConnectionHealth.EXHAUSTED else ConnectionHealth.LOCAL_ERROR
                    publishState(currentSnapshot.copy(
                        state = VpnConnectionState.RUNNING, health = health, operationId = op,
                        failoverActive = settings.autoFailoverEnabled,
                        profileId = profileId, socksPort = 0, errorMessage = "Трафик заблокирован. $message",
                    ))
                    outage.confirm(health)
                    alerts.show(health, activeSessionId, settings)
                    promoteToForeground("Трафик заблокирован • Переподключите VPN")
                }
                if (stopped && recovery != null && !exhausted && profileId != null && commands.isCurrent(op)) {
                    // Only observe the physical link. There is no live bridge to hot-reload.
                    runCatching {
                        registerUnderlyingNetworkCallback { network, validated ->
                            if (recovery.claim(network?.toString(), validated)) {
                                commands.commit(op) {
                                    requestStart(profileId, expected = op, failoverTriedIds = outage.tried,
                                        isInternalReconnect = true, retryFromHeldTun = true)
                                }
                            }
                        }
                    }.onFailure { error ->
                        MirageLogger.w(applicationContext, TAG, "Не удалось дождаться возврата сети", throwable = error)
                    }
                }
            }
        }
    }

    private suspend fun probeTunnel(id: Long): ActiveProbe {
        // A successful HTTP exchange bypasses HEV. Verify local resources independently.
        val auth = stateMutex.withLock {
            if (!commands.isCurrent(id)) throw CancellationException()
            val alive = try {
                withTunnelDeadline(DISCONNECT_TIMEOUT_MS, ::resetStalledVpnProcess) {
                    nativeCall {
                        tunInterface?.fileDescriptor?.valid() == true && HevTunnelBridge.isRunning() &&
                            activeEngine?.isRunning() == true
                    }
                } == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!alive) return ActiveProbe.failure(ProbeStage.LOCAL, IllegalStateException("Туннель не готов"))
            activeSocksAuth?.takeIf { it.port == activeSocksPort }
        }
        return LatencyTester.probeActive(auth, POST_RELOAD_VERIFY_TIMEOUT_MS)
    }

    private fun startConnectionMonitor(profileId: String, initial: AppSettings, id: Long) {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            val monitor = ConnectionMonitor()
            var wait = POST_RELOAD_VERIFY_DELAY_MS
            var attempted = false
            var stall = false
            var revision = networkRevision
            while (isActive && commands.isCurrent(id)) {
                val signal = withTimeoutOrNull(wait) { monitorWake.receive() } != null
                if (!commands.isCurrent(id)) break
                val settings = MirageStorage.readSettings(applicationContext)
                val regular = settings.monitorEnabled || initial.autoFailoverEnabled
                if (revision != networkRevision || roamingReloadJob?.isActive == true) {
                    revision = networkRevision
                    monitor.reset()
                    stall = false
                    wait = POST_RELOAD_VERIFY_DELAY_MS
                    continue
                }
                if (signal && verifyReload) {
                    wait = POST_RELOAD_VERIFY_DELAY_MS
                    continue
                }
                if (!settings.monitorEnabled || !settings.notifyLoss) commands.commit(id) { alerts.clear() }
                stall = stall || stallSuspected
                stallSuspected = false
                if (!regular && !stall && !verifyReload && outage.tried.isEmpty()) {
                    commands.commit(id) {
                        outage.recovered()
                        if (currentSnapshot.health != ConnectionHealth.HEALTHY) {
                            publishState(currentSnapshot.copy(health = ConnectionHealth.HEALTHY))
                        }
                    }
                    monitor.reset()
                    wait = Long.MAX_VALUE
                    continue
                }

                val validated = currentUnderlyingValidated && currentUnderlyingNetwork != null
                val started = SystemClock.elapsedRealtime()
                val probe = probeTunnel(id)
                if (probe.verdict != ProbeVerdict.SUCCESS && !currentSnapshot.health.failed) {
                    MirageLogger.d(applicationContext, TAG, "Проверка соединения не прошла", mapOf(
                        "transport" to currentUnderlyingTransport, "validated" to validated,
                        "stage" to probe.stage.name, "cause" to probe.verdict.name,
                    ))
                }
                ensureActive()
                val interval = settings.checkIntervalSec * 1000L
                wait = (interval - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(1_000L)
                synchronized(networkLock) {
                    if (revision != networkRevision || roamingReloadJob?.isActive == true) {
                        monitor.reset()
                        wait = POST_RELOAD_VERIFY_DELAY_MS
                        return@synchronized
                    }
                    val result = monitor.sample(revision, networkRevision, validated, probe.verdict) ?: return@synchronized
                    commands.commit(id) {
                        if (currentState != VpnConnectionState.RUNNING) return@commit
                        when (result) {
                            ConnectionHealth.CHECKING -> {
                                if (outage.failure == null && currentSnapshot.health != result) {
                                    publishState(currentSnapshot.copy(health = result))
                                }
                                wait = 3_000L
                            }
                            ConnectionHealth.HEALTHY -> {
                                if (outage.tried.isNotEmpty() && initial.selectedProfileId != profileId) {
                                    MirageStorage.updateSettings(applicationContext) {
                                        if (it.selectedProfileId == initial.selectedProfileId) it.copy(selectedProfileId = profileId) else it
                                    }
                                    VpnIpc.notifyLibraryUpdated(applicationContext)
                                }
                                val restored = outage.recovered()
                                val health = if (restored) ConnectionHealth.RESTORED else result
                                if (currentSnapshot.health != health) publishState(currentSnapshot.copy(health = health))
                                if (restored) alerts.show(health, activeSessionId, settings)
                                synchronized(recoveryLock) { consecutiveFullReconnects = 0 }
                                attempted = false
                                stall = false
                                verifyReload = false
                            }
                            ConnectionHealth.LOCAL_ERROR -> {
                                confirmLoss(result, settings)
                                stall = false
                                verifyReload = false
                                if (outage.claimLocalRepair() && !scheduleFullReconnect("LOCAL_PROBE", id)) {
                                    holdOrStop(id, "Не удалось восстановить локальный туннель")
                                }
                            }
                            ConnectionHealth.PROBE_ERROR, ConnectionHealth.OFFLINE -> {
                                if (regular) confirmLoss(result, settings)
                                // A disconnected device cannot confirm that any backup has failed.
                                stall = false
                                verifyReload = false
                            }
                            ConnectionHealth.PATH_UNAVAILABLE -> {
                                if (!outage.canTryAlternative()) attempted = true
                                if (regular && (!initial.autoFailoverEnabled || attempted)) {
                                    confirmLoss(result, settings)
                                }
                                if (initial.autoFailoverEnabled && !attempted) {
                                    attempted = true
                                    val profiles = MirageStorage.readProfiles(applicationContext)
                                    val next = Outage.next(profiles, profileId, outage.tried)
                                    if (next == null) confirmLoss(ConnectionHealth.EXHAUSTED, settings)
                                    else {
                                        outage.confirm(result)
                                        requestStart(next.id, expected = id, failoverTriedIds = outage.tried + profileId)
                                    }
                                } else if (verifyReload && !initial.autoFailoverEnabled) {
                                    verifyReload = false
                                    scheduleFullReconnect("reload_verification", id)
                                } else if (stall && !initial.autoFailoverEnabled) {
                                    stall = false
                                    val now = SystemClock.elapsedRealtime()
                                    if ((lastStallRecoveryMs == 0L || now - lastStallRecoveryMs >= STALL_RECOVERY_COOLDOWN_MS) &&
                                        outage.claimStallRepair()
                                    ) {
                                        lastStallRecoveryMs = now
                                        scheduleEngineHotReload(currentUnderlyingTransport, true, "stall_watchdog")
                                    }
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }
    }

    private fun registerUnderlyingNetworkCallback(onHeldNetwork: ((Network?, Boolean) -> Unit)? = null) {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        unregisterUnderlyingNetworkCallback()
        // Track the best physical network without requesting it or binding traffic.
        // On some devices the default callback reflects the VPN itself even for its owner.
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var selected: Network? = null
            private var caps: NetworkCapabilities? = null
            private var signature: String? = null

            override fun onAvailable(network: Network) {
                selected = network
                caps = null
                signature = null
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (selected != network) return
                caps = capabilities
                refresh()
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (selected != network) return
                signature = buildLinkSignature(properties)
                refresh()
            }

            override fun onLost(network: Network) {
                if (selected != network) return
                selected = null
                caps = null
                signature = null
                refresh()
            }

            private fun refresh() = synchronized(networkLock) {
                if (networkCallback !== this) return@synchronized
                val c = caps
                if (selected != null && c == null) return@synchronized
                val usable = c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
                val transport = when {
                    !usable -> "NONE"
                    c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                    c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
                    c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
                    else -> "OTHER"
                }
                val link = selected.takeIf { usable }
                val validated = usable && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (onHeldNetwork != null) onHeldNetwork(link, validated)
                else updateUnderlyingNetwork(link, transport, validated, signature)
            }
        }
        synchronized(networkLock) { networkCallback = cb }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val request = android.net.NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerBestMatchingNetworkCallback(request, cb, android.os.Handler(mainLooper))
        } else {
            cm.registerDefaultNetworkCallback(cb)
        }
    }

    private fun buildLinkSignature(lp: LinkProperties?): String? {
        if (lp == null) return null
        val addrs = lp.linkAddresses.mapNotNull { it.address?.hostAddress }.sorted()
        if (lp.interfaceName.isNullOrBlank() && addrs.isEmpty()) return null
        return "${lp.interfaceName.orEmpty()}|${addrs.joinToString(",")}"
    }

    private fun updateUnderlyingNetwork(
        best: Network?, bestTransport: String, bestValidated: Boolean, bestLinkSig: String?,
    ) {
        val linkChanged = shouldReloadOnLinkChange(currentUnderlyingLinkSignature, bestLinkSig, true)
        val changed = best != currentUnderlyingNetwork || bestTransport != currentUnderlyingTransport
        if (changed || linkChanged || currentUnderlyingValidated != bestValidated) {
            networkRevision++
            monitorWake.trySend(Unit)
        }
        // Builder.setUnderlyingNetworks(null) follows the system even across
        // losses. Do not pin or leave a reused TUN with an empty network list.
        if (best == null || bestTransport == "NONE") {
            roamingReloadJob?.cancel()
            roamingReloadJob = null
            verifyReload = false
            if (currentUnderlyingNetwork != null || currentUnderlyingTransport != "NONE") {
                val prevTransport = currentUnderlyingTransport
                currentUnderlyingNetwork = null
                currentUnderlyingTransport = "NONE"
                currentUnderlyingValidated = false
                currentUnderlyingLinkSignature = null
                val netParams = LinkedHashMap<String, Any?>(4).apply {
                    activeSessionId?.let { put("sid", it) }
                    put("from", prevTransport)
                    put("transport", "NONE")
                    put("net", "none")
                }
                MirageLogger.i(applicationContext, "NET", "Смена базовой сети туннеля", netParams)
            }
            return
        }

        if (changed) {
            val prevNonNullNetwork = lastNonNullUnderlyingNetwork
            val prevTransport = currentUnderlyingTransport
            currentUnderlyingNetwork = best
            currentUnderlyingTransport = bestTransport
            currentUnderlyingValidated = bestValidated
            currentUnderlyingLinkSignature = bestLinkSig
            lastNonNullUnderlyingNetwork = best
            synchronized(recoveryLock) {
                if (lastRecoveryNetworkId != best.toString()) {
                    consecutiveFullReconnects = 0
                    lastFullReconnectMs = 0L
                    lastRecoveryNetworkId = best.toString()
                }
            }
            val netParams = LinkedHashMap<String, Any?>(5).apply {
                activeSessionId?.let { put("sid", it) }
                put("from", prevTransport)
                put("transport", bestTransport)
                put("net", best.toString())
                put("validated", bestValidated)
            }
            MirageLogger.i(
                applicationContext,
                "NET",
                "Смена базовой сети туннеля",
                netParams,
            )
            val transportChanged = prevNonNullNetwork == best && prevTransport != bestTransport
            if ((transportChanged && currentState == VpnConnectionState.RUNNING) || shouldTriggerHotReload(
                    lastNonNullNetworkId = prevNonNullNetwork?.toString(),
                    previousTransport = prevTransport,
                    newNetworkId = best.toString(),
                    isRunning = currentState == VpnConnectionState.RUNNING,
                )
            ) {
                scheduleEngineHotReload(
                    transport = bestTransport,
                    networkValidated = bestValidated,
                    reason = "network_change",
                )
            }
        } else {
            val wasValidated = currentUnderlyingValidated
            currentUnderlyingValidated = bestValidated
            val prevLinkSig = currentUnderlyingLinkSignature
            if (bestLinkSig != null) {
                currentUnderlyingLinkSignature = bestLinkSig
            }
            if (shouldReloadOnLinkChange(prevLinkSig, bestLinkSig, currentState == VpnConnectionState.RUNNING)) {
                val linkParams = LinkedHashMap<String, Any?>(4).apply {
                    activeSessionId?.let { put("sid", it) }
                    put("transport", bestTransport)
                    put("net", best.toString())
                    put("validated", bestValidated)
                }
                MirageLogger.i(applicationContext, "NET", "Смена IP/интерфейса базовой сети", linkParams)
                scheduleEngineHotReload(
                    transport = bestTransport,
                    networkValidated = bestValidated,
                    reason = "link_changed",
                )
            } else if (!wasValidated && bestValidated && currentState == VpnConnectionState.RUNNING) {
                val valParams = LinkedHashMap<String, Any?>(3).apply {
                    activeSessionId?.let { put("sid", it) }
                    put("transport", bestTransport)
                    put("net", best.toString())
                }
                MirageLogger.i(applicationContext, "NET", "Базовая сеть подтверждена (VALIDATED)", valParams)
                monitorWake.trySend(Unit)
            }
        }
    }

    private fun scheduleEngineHotReload(
        transport: String,
        networkValidated: Boolean,
        reason: String,
    ) {
        roamingReloadJob?.cancel()
        verifyReload = false
        val id = currentSnapshot.operationId
        roamingReloadJob = serviceScope.launch {
            delay(
                if (networkValidated) ROAMING_RELOAD_DEBOUNCE_VALIDATED_MS
                else ROAMING_RELOAD_DEBOUNCE_UNVALIDATED_MS,
            )
            if (currentUnderlyingNetwork == null || currentUnderlyingTransport == "NONE") return@launch
            stateMutex.withLock {
                if (!commands.isCurrent(id) || currentState != VpnConnectionState.RUNNING ||
                    currentUnderlyingNetwork == null || currentUnderlyingTransport == "NONE"
                ) return@withLock
                val previous = currentSnapshot
                // Once the bridge has been stopped, cancellation must not skip repair.
                withContext(NonCancellable) {
                    try {
                        commands.commit(id) {
                            publishState(previous.copy(state = VpnConnectionState.STARTING, health = ConnectionHealth.RECONNECTING))
                        }
                        deadline(HOT_RELOAD_TIMEOUT_MS) {
                            val engine = checkNotNull(activeEngine) { "Отсутствует активное ядро" }
                            val cfg = checkNotNull(activeConfigToRun) { "Нет конфигурации ядра" }
                            val port = activeSocksPort
                            check(port > 0) { "Нет порта SOCKS5" }
                            MirageLogger.d(applicationContext, "NET", "Перезапуск туннеля", mapOf("transport" to transport, "reason" to reason))
                            nativeCall { checkNotNull(hevSession) { "Отсутствует сессия HEV" }.stop() }
                            nativeCall { engine.stopChecked() }
                            activeEngine = null
                            if (!commands.isCurrent(id)) return@deadline
                            if (engine === xrayEngine) {
                                nativeCall { xrayEngine.registerDialerController({ fd -> protect(fd) }, activeBootstrapDns) }
                            }
                            startEngine(engine, cfg, port, id)
                            waitForSocksPort(checkNotNull(activeSocksAuth), engine, timeoutMs = 3_000L)
                            if (!commands.isCurrent(id)) return@deadline
                            startBridge()
                            check(nativeCall { engine.isRunning() }) { "Ядро остановилось при перезапуске HEV" }
                        }
                        commands.commit(id) {
                            publishState(previous.copy(state = VpnConnectionState.RUNNING, health = ConnectionHealth.CHECKING))
                            verifyReload = true
                            monitorWake.trySend(Unit)
                        }
                    } catch (err: Throwable) {
                        MirageLogger.e(applicationContext, "NET", "Сбой перезапуска туннеля", throwable = err)
                        if (!scheduleFullReconnect("hot_reload_failed", id)) {
                            holdOrStop(id, "Не удалось восстановить туннель: ${err.message}")
                        }
                    }
                }
            }
        }
    }

    private fun scheduleFullReconnect(initiator: String, id: Long): Boolean {
        if (!commands.isCurrent(id)) return false
        if (currentState != VpnConnectionState.RUNNING ||
            currentUnderlyingNetwork == null ||
            currentUnderlyingTransport == "NONE"
        ) {
            return false
        }
        val attempt: Int
        synchronized(recoveryLock) {
            val nowMs = SystemClock.elapsedRealtime()
            if (!canAttemptAutoRecovery(consecutiveFullReconnects, lastFullReconnectMs, nowMs)) {
                val skipParams = LinkedHashMap<String, Any?>(4).apply {
                    activeSessionId?.let { put("sid", it) }
                    put("initiator", initiator)
                    put("attempts", consecutiveFullReconnects)
                    put("transport", currentUnderlyingTransport)
                }
                MirageLogger.w(applicationContext, "NET", "Автопереподъём пропущен (лимит/cooldown)", skipParams)
                return false
            }
            consecutiveFullReconnects++
            attempt = consecutiveFullReconnects
            lastFullReconnectMs = nowMs
            lastRecoveryNetworkId = currentUnderlyingNetwork?.toString()
        }
        val reconnParams = LinkedHashMap<String, Any?>(4).apply {
            activeSessionId?.let { put("sid", it) }
            put("initiator", initiator)
            put("attempt", attempt)
            put("transport", currentUnderlyingTransport)
        }
        MirageLogger.w(applicationContext, "NET", "Полный переподъём туннеля для восстановления связи", reconnParams)
        val profileId = currentSnapshot.profileId
        return requestStart(profileId, expected = id, failoverTriedIds = outage.tried, isInternalReconnect = true)
    }

    private fun unregisterUnderlyingNetworkCallback() {
        val cb = synchronized(networkLock) {
            val old = networkCallback ?: return
            networkCallback = null
            networkRevision++
            old
        }
        currentUnderlyingNetwork = null
        lastNonNullUnderlyingNetwork = null
        currentUnderlyingTransport = "NONE"
        currentUnderlyingValidated = false
        currentUnderlyingLinkSignature = null
        verifyReload = false
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }.onFailure { err ->
            MirageLogger.w(applicationContext, "NET", "Ошибка unregisterNetworkCallback", throwable = err)
        }
    }

    private suspend fun waitForSocksPort(auth: SocksCredentials, engine: ProxyCoreEngine, timeoutMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!nativeCall { engine.isRunning() }) {
                if (engine === hysteriaEngine) error(hysteriaEngine.startupFailure())
                error("Ядро ${engine.name} остановилось во время запуска")
            }
            if (runCatching { Socks5Client.checkReady(auth) }.isSuccess) return
            delay(100)
        }
        error("SOCKS5 не подтвердил авторизацию за ${timeoutMs} мс")
    }

    private fun publishState(snapshot: VpnStatusSnapshot) {
        val normalized = snapshot.copy(
            commandId = acceptedCommandId,
            alwaysOn = runCatching { isAlwaysOn }.getOrDefault(false),
            lockdown = runCatching { isLockdownEnabled }.getOrDefault(false),
            socksPort = if (snapshot.state == VpnConnectionState.RUNNING) snapshot.socksPort else 0,
            servicePid = Process.myPid(),
            updatedAtMs = System.currentTimeMillis(),
        )
        currentSnapshot = normalized
        runCatching { MirageStorage.saveVpnState(applicationContext, normalized) }
            .onFailure { MirageLogger.w(applicationContext, TAG, "Не удалось записать состояние VPN", throwable = it) }
        VpnIpc.notifyStateChanged(applicationContext, normalized)
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
            val channel = NotificationChannel(
                CHANNEL_ID,
                "NullSpace VPN",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CoreVpnService::class.java).setAction(VpnIpc.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .setContentTitle("NullSpace VPN")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Отключить", stopIntent)
            .build()
    }

    private fun promoteToForeground(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }
}
