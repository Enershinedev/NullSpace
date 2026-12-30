package com.mirage.vpn.vpn

import android.app.ActivityManager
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
import com.mirage.vpn.core.cleanupStaleHy2VpnFiles
import com.mirage.vpn.core.sweepStaleHy2ProbeFiles
import com.mirage.vpn.core.Socks5Client
import com.mirage.vpn.core.awaitAuthenticatedSocks
import com.mirage.vpn.core.planEngine
import com.mirage.vpn.core.isXrayConfigFailure
import com.mirage.vpn.core.withSocksPort
import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.AdaptiveRouteStaleException
import com.mirage.vpn.core.NativeCandidateProbe
import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.core.ProbeAttemptEvent
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.core.LatencyTester
import com.mirage.vpn.core.currentPingNetworkType
import com.mirage.vpn.core.ProxyCoreEngine
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.stopChecked
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveLibraryStamp
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.vpn.adaptive.AdaptiveAdmission
import com.mirage.vpn.vpn.adaptive.AdaptiveAdoptResult
import com.mirage.vpn.vpn.adaptive.AdaptiveCommitCheckInput
import com.mirage.vpn.vpn.adaptive.AdaptiveDecision
import com.mirage.vpn.vpn.adaptive.AdaptiveEnvironmentSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkEligibility
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkTracker
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkPropertiesSnapshot
import com.mirage.vpn.vpn.adaptive.PhysicalRouteObservation
import com.mirage.vpn.vpn.adaptive.AdaptiveNativeTrialPlanHelper
import com.mirage.vpn.vpn.adaptive.AdaptiveNetworkCheckInput
import com.mirage.vpn.vpn.adaptive.AdaptivePostAdoptInput
import com.mirage.vpn.vpn.adaptive.AdaptivePreAdoptInput
import com.mirage.vpn.vpn.adaptive.AdaptivePreAdoptPlanResult
import com.mirage.vpn.vpn.adaptive.AdaptivePreAdoptResult
import com.mirage.vpn.vpn.adaptive.AdaptiveProbeService0
import com.mirage.vpn.vpn.adaptive.AdaptiveProbeService1
import com.mirage.vpn.vpn.adaptive.AdaptiveProfilePromoter
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.AdaptiveSwitchRejection
import com.mirage.vpn.vpn.adaptive.AndroidCarrierHintSource
import com.mirage.vpn.vpn.adaptive.AttemptToken
import com.mirage.vpn.vpn.adaptive.CandidateProbePool
import com.mirage.vpn.vpn.adaptive.CoordinatorIdentity
import com.mirage.vpn.vpn.adaptive.HeldReason
import com.mirage.vpn.vpn.adaptive.HeldSearch
import com.mirage.vpn.vpn.adaptive.MemoryPressure
import com.mirage.vpn.vpn.adaptive.MessengerProbeSlotBackend
import com.mirage.vpn.vpn.adaptive.NativeTrialPlanResult
import com.mirage.vpn.vpn.adaptive.NetworkHint
import com.mirage.vpn.vpn.adaptive.PrimaryNativeFallbackPolicy
import com.mirage.vpn.vpn.adaptive.ProbeCleanupState
import com.mirage.vpn.vpn.adaptive.ProbeDigest
import com.mirage.vpn.vpn.adaptive.ProbePoolHolder
import com.mirage.vpn.vpn.adaptive.ProbeProtocol
import com.mirage.vpn.vpn.adaptive.ProbeRunRequest
import com.mirage.vpn.vpn.adaptive.RecoveryOwnerGate
import com.mirage.vpn.vpn.adaptive.RecoveryOwnerKind
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import com.mirage.vpn.vpn.adaptive.StableConfirmationTracker
import com.mirage.vpn.vpn.adaptive.StablePathToken
import com.mirage.vpn.vpn.adaptive.StrategyHistoryStore
import com.mirage.vpn.vpn.adaptive.StrategyHistoryWriter
import com.mirage.vpn.vpn.adaptive.TrialExecutionResult
import com.mirage.vpn.data.ConnectionHealth
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingNetworkType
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

class CoreVpnService : VpnService() {

    companion object {
        // HEV and Xray are process singletons, including across Service recreation.
        private val stateMutex = Mutex()
        // Shared across Service recreation in `:vpn` so late writes/broadcasts from a destroyed
        // instance can never overwrite a recreated instance's snapshot.
        private val stateWriteGate = VpnStateWriteGate()
        // Probe pool generations, single native Hy2 runner, and late unconfirmed-cleanup state survive Service recreation in `:vpn`.
        private val probePoolLock = Any()
        private val sharedNativeProbe = NativeCandidateProbe(ownerPrefix = "adaptive")
        @Volatile
        private var sharedProbePoolHolder: ProbePoolHolder? = null
        @Volatile
        private var activeProbePoolService: CoreVpnService? = null

        private fun obtainProbePoolHolder(appContext: Context): ProbePoolHolder {
            sharedProbePoolHolder?.let { return it }
            return synchronized(probePoolLock) {
                sharedProbePoolHolder?.let { return@synchronized it }
                val ctx = appContext.applicationContext
                ProbePoolHolder {
                    val xrayBackends = buildList {
                        add(MessengerProbeSlotBackend(ctx, AdaptiveProbeService0::class.java))
                        if (BuildConfig.DEBUG || AdaptiveRuntimeFeatures.MAX_PROBE_SLOTS >= 2) {
                            add(MessengerProbeSlotBackend(ctx, AdaptiveProbeService1::class.java))
                        }
                    }
                    CandidateProbePool(
                        admission = ProbeAdmission.forContext(ctx),
                        xrayBackends = xrayBackends,
                        nativeProbe = sharedNativeProbe,
                        nativeHy2Allowed = {
                            AdaptiveRuntimeFeatures.automaticNativeHy2Enabled &&
                                activeProbePoolService?.adaptiveSession?.policy?.autoNativeHy2Consent == true
                        },
                        maxConcurrentSlots = {
                            activeProbePoolService?.effectiveMaxProbeSlots()
                                ?: AdaptiveRuntimeFeatures.maxProbeSlots.coerceIn(1, 2)
                        },
                    )
                }.also { holder ->
                    holder.addOnStateChangedListener {
                        activeProbePoolService?.let { svc ->
                            svc.activeAdaptiveRuntime?.onProbePoolStateChanged()
                            svc.monitorWake.trySend(Unit)
                        }
                    }
                    sharedProbePoolHolder = holder
                }
            }
        }

        private const val TAG = "VPN"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "nullspace_vpn_channel"
        private const val LEGACY_CHANNEL_ID = "mirage_vpn_channel"
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val DISCONNECT_TIMEOUT_MS = 8_000L
        private const val SHUTDOWN_ON_DESTROY_TIMEOUT_MS = 4_000L
        private const val HOT_RELOAD_TIMEOUT_MS = 6_000L
        private const val POST_RELOAD_VERIFY_DELAY_MS = 1_500L
        private const val POST_RELOAD_VERIFY_TIMEOUT_MS = 4_000
        private const val STALL_CHECK_INTERVAL_MS = 15_000L
        private const val HEALTH_LOG_INTERVAL_MS = 30L * 60L * 1000L
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serverQuality by lazy { ServerQualityStore(noBackupFilesDir) }
    private val qualityHistory by lazy { QualityHistoryWriter(noBackupFilesDir, serviceScope) }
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
    @Volatile
    private var sessionBaselineStopId = 0L
    @Volatile
    private var isForegroundService = false
    private val statePublisher by lazy {
        VpnStatePublisher(
            gate = stateWriteGate,
            notifyStateChanged = { snap -> VpnIpc.notifyStateChanged(applicationContext, snap) },
            saveState = { snap, canWrite -> NullSpaceStorage.saveVpnState(applicationContext, snap, canWrite) },
            readAlwaysOnLockdown = {
                val alwaysOn = runCatching { isAlwaysOn }.getOrDefault(false)
                val lockdown = runCatching { isLockdownEnabled }.getOrDefault(false)
                alwaysOn to lockdown
            },
            onDiskWriteFailure = { err ->
                NullSpaceLogger.w(applicationContext, TAG, "Не удалось записать состояние VPN", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
            },
        )
    }
    private val trafficObservation = TrafficObservation()
    @Volatile private var deviceIdle = false
    private var hevSession: HevSession? = null
    @Volatile private var bridgeGeneration = 0L
    private var xrayConfigured = false

    private var engineLaunch: Any? = null
    private var activeEngine: ProxyCoreEngine? = null
    private var activeConfigToRun: String? = null
    private var activeSocksPort: Int = 0
    private var activeSocksAuth: SocksCredentials? = null
    private var activeBootstrapDns: String = NetworkValidators.DEFAULT_DNS_STRING
    private val tun = TunOwner<ParcelFileDescriptor>()
    private val tunInterface get() = tun.current
    @Volatile private var tunEstablishCount: Long = 0L
    private val tunRetirementHandler by lazy { android.os.Handler(mainLooper) }
    private val tunRetirement by lazy {
        TunRetirementCoordinator<ParcelFileDescriptor>(
            scheduleFallback = { delayMs, task ->
                tunRetirementHandler.postDelayed(task, delayMs)
                val cancel: () -> Unit = { tunRetirementHandler.removeCallbacks(task) }
                cancel
            },
            registerHandoverObserver = { expectedIface, onObserved ->
                val cm = getSystemService(ConnectivityManager::class.java)
                if (cm == null) {
                    null
                } else {
                    val req = android.net.NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build()
                    val cb = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            val iface = runCatching { cm.getLinkProperties(network)?.interfaceName }.getOrNull()
                            if (iface == expectedIface) onObserved()
                        }

                        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                            if (linkProperties.interfaceName == expectedIface) onObserved()
                        }
                    }
                    runCatching<() -> Unit> {
                        cm.registerNetworkCallback(req, cb, tunRetirementHandler)
                        val unregister: () -> Unit = { runCatching { cm.unregisterNetworkCallback(cb) } }
                        unregister
                    }.getOrNull()
                }
            },
        )
    }
    private val adaptiveTrialStarts = java.util.concurrent.atomic.AtomicLong(0L)
    private var isolatedObserveReceiverRegistered = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var observedPhysicalNetwork: Network? = null
    private val networkLock = Any()
    @Volatile private var recovery = RecoveryCoordinator(SystemClock::elapsedRealtime)
    private var budget = RecoveryBudget(SystemClock::elapsedRealtime, maxHeldAttempts = 3)
    private var activeProbe: Job? = null

    private val alerts by lazy {
        ConnectionAlerts(this) { stateWriteGate.isServiceCurrent(statePublisher.serviceGeneration) }
    }
    private val outage = Outage()
    @Volatile private var sessionReserve: SessionReserve? = null

    private fun nextBackup(
        profiles: List<VpnProfile>, active: String, tried: Set<String>,
        context: FailoverPingContext, settings: AppSettings,
    ): VpnProfile? {
        val reserve = sessionReserve
        if (reserve != null) return reserve.next(profiles, active, tried, context) {
            if (settings.qualityDiagnosticsEnabled) serverQuality.load() else null
        }
        return Outage.next(
            FailoverSelector.inSelectedGroup(profiles, active), active, tried, context,
            if (settings.qualityDiagnosticsEnabled) serverQuality.load() else null,
        )
    }
    private val partialDetector = PartialConnectivityDetector()
    @Volatile private var lastDiagnosticState = ConnectionDiagnosticState.UNKNOWN
    private var heldRetryJob: Job? = null
    @Volatile private var activeHeldTunRecovery: HeldTunRecovery? = null
    private val monitorWake = Channel<Unit>(Channel.CONFLATED)
    private val adaptiveSession = AdaptiveSession()
    private val recoveryOwner = RecoveryOwnerGate(adaptiveSession)
    @Volatile private var adaptiveSessionSourceFingerprint: String = ""
    private val strategyHistoryStore by lazy { StrategyHistoryStore(noBackupFilesDir) }
    private val carrierHintSource by lazy { AndroidCarrierHintSource(applicationContext) }
    private val strategyHistoryWriter by lazy {
        StrategyHistoryWriter(
            store = strategyHistoryStore,
            scope = serviceScope,
            readLatestResetGeneration = {
                runCatching { NullSpaceStorage.readSettings(applicationContext).adaptiveResetGeneration }
                    .getOrNull()
            },
            readRememberEnabled = {
                runCatching {
                    val s = NullSpaceStorage.readSettings(applicationContext)
                    adaptiveSession.narrowPolicy(s)
                    s.adaptiveRecovery && s.adaptiveRemember
                }.getOrDefault(false)
            },
        )
    }
    @Volatile private var activeAdaptiveRuntime: AdaptiveRuntime? = null
    @Volatile private var adaptiveLinkTracker: AdaptiveLinkTracker? = null
    private val adaptiveProbePoolHolder: ProbePoolHolder
        get() = obtainProbePoolHolder(applicationContext)
    @Volatile private var stallSignal: HevTrafficSample? = null
    @Volatile private var trafficEvidence: HevActivityEvidence? = null
    @Volatile private var adaptiveMonitorOperation: Long? = null
    @Volatile private var dozeExits = 0L
    @Volatile private var screenInteractive = true
    @Volatile private var powerSaveMode = false
    @Volatile private var screenOnCount = 0L
    @Volatile private var lastLiveVerifyElapsedMs = 0L
    private val statsWake = Channel<Unit>(Channel.CONFLATED)

    private data class CachedSettingsEntry(
        val lastModified: Long,
        val length: Long,
        val settings: AppSettings,
    )
    private val settingsCacheLock = Any()
    private val settingsCacheGen = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var cachedSettings: CachedSettingsEntry? = null
    @Volatile private var settingsCacheDirty = true

    private fun invalidateSettingsCache() {
        settingsCacheGen.incrementAndGet()
        settingsCacheDirty = true
    }

    private fun readSettingsCached(): AppSettings {
        val file = File(filesDir, "settings.json")
        val commitFile = File(filesDir, ".library.commit")
        if (!settingsCacheDirty && !commitFile.exists()) {
            val cached = cachedSettings
            if (cached != null && file.exists() &&
                file.lastModified() == cached.lastModified &&
                file.length() == cached.length
            ) {
                return cached.settings
            }
        }
        // Snapshot generation and file metadata BEFORE reading so a concurrent cross-process write
        // during readSettings() can never stamp fresh metadata onto stale settings (REV-06).
        val genBefore = settingsCacheGen.get()
        val commitBefore = commitFile.exists()
        val existsBefore = file.exists()
        val mtimeBefore = if (existsBefore) file.lastModified() else -1L
        val lenBefore = if (existsBefore) file.length() else -1L
        val fresh = NullSpaceStorage.readSettings(applicationContext)
        synchronized(settingsCacheLock) {
            if (!commitBefore && !commitFile.exists() && existsBefore && file.exists() &&
                settingsCacheGen.get() == genBefore &&
                file.lastModified() == mtimeBefore &&
                file.length() == lenBefore
            ) {
                cachedSettings = CachedSettingsEntry(mtimeBefore, lenBefore, fresh)
                settingsCacheDirty = false
            } else {
                cachedSettings = null
                settingsCacheDirty = true
            }
        }
        return fresh
    }

    private val openNotificationIntent: PendingIntent by lazy {
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private val stopNotificationIntent: PendingIntent by lazy {
        PendingIntent.getBroadcast(
            this,
            1,
            Intent(this, VpnStopReceiver::class.java).setAction(VpnIpc.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun signalLocalFailure(id: Long) = synchronized(networkLock) {
        if (commands.isCurrent(id) && recovery.localSignal()) {
            VpnTiming.mark(id, TimingStage.LOCAL_FAULT, recovery.revision)
            activeProbe?.cancel()
            activeAdaptiveRuntime?.invalidateAndWake()
            monitorWake.trySend(Unit)
        }
    }

    @Volatile
    private var statsJob: Job? = null

    @Volatile
    private var monitorJob: Job? = null

    @Volatile
    private var heldSearchJob: Job? = null

    @Volatile
    private var healthJob: Job? = null

    @Volatile
    private var activeSessionId: String? = null

    private fun generateSessionId(): String =
        "%06x".format(Locale.US, Random.nextInt(0x1000000))

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                VpnIpc.ACTION_MONITOR_CHANGED -> {
                    invalidateSettingsCache()
                    serviceScope.launch(Dispatchers.IO) {
                        runCatching { NullSpaceStorage.readSettings(applicationContext) }
                            .getOrNull()
                            ?.let { adaptiveSession.narrowPolicy(it) }
                    }
                    monitorWake.trySend(Unit)
                }
                VpnIpc.ACTION_LIBRARY_UPDATED -> {
                    invalidateSettingsCache()
                    if (adaptiveSession.isSessionAdaptive) {
                        monitorWake.trySend(Unit)
                    }
                }
                ConnectionAlerts.RECONNECT -> alertAdmission.onAlertReconnect(intent.identifier)
                ConnectionAlerts.SWITCH -> alertAdmission.onAlertSwitch(intent.identifier)
                VpnIpc.ACTION_REQUEST_STATE -> {
                    val hasLogsExtra = intent.hasExtra(VpnIpc.EXTRA_LOGS_OBSERVER)
                    if (hasLogsExtra) {
                        NullSpaceLogger.setUiLogBroadcastEnabled(
                            intent.getBooleanExtra(VpnIpc.EXTRA_LOGS_OBSERVER, false),
                        )
                    }
                    if (intent.hasExtra(VpnIpc.EXTRA_TRAFFIC_OBSERVER)) {
                        val active = intent.getBooleanExtra(VpnIpc.EXTRA_TRAFFIC_OBSERVER, false)
                        trafficObservation.update(
                            intent.getLongExtra(VpnIpc.EXTRA_OBSERVER_TIME_NS, 0L),
                            active, SystemClock.elapsedRealtimeNanos(),
                        )
                        if (!hasLogsExtra && !active) {
                            NullSpaceLogger.setUiLogBroadcastEnabled(false)
                        }
                        if (active) statsWake.trySend(Unit)
                        if (!active) return
                        // Lease renewal still publishes a fresh updatedAtMs snapshot so UI never flashes
                        // CHECKING after LIVE_STATE_FRESH_MS (15s), while skipping redundant localFault IPC (<25s) (REV-01).
                        verifyLiveStateAndPublish(forceVerify = false)
                        return
                    }
                    verifyLiveStateAndPublish(forceVerify = true)
                }
                VpnIpc.ACTION_CMD_STOP -> {
                    val id = intent.getLongExtra(VpnIpc.EXTRA_COMMAND_ID, 0)
                    commandAdmission.onCmdStop(id)
                }
                VpnIpc.ACTION_STOP_SESSION -> {
                    val result = commandAdmission.onStopSession(
                        profileId = intent.getStringExtra(VpnIpc.EXTRA_PROFILE_ID),
                        servicePid = intent.getIntExtra(VpnIpc.EXTRA_SERVICE_PID, 0),
                        operationId = intent.getLongExtra(VpnIpc.EXTRA_OPERATION_ID, 0L),
                        commandId = intent.getLongExtra(VpnIpc.EXTRA_COMMAND_ID, 0L),
                    )
                    if (isOrderedBroadcast) {
                        resultCode = VpnIpc.encodeStopSessionAck(result)
                    }
                }
            }
        }
    }

    private val isolatedObserveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!BuildConfig.DEBUG ||
                applicationContext.packageName != com.mirage.vpn.data.TestIsolationGuard.ISOLATED_TEST_PACKAGE ||
                intent?.action != VpnIpc.ACTION_ISOLATED_OBSERVE_TUN
            ) {
                return
            }
            val pending = goAsync()
            serviceScope.launch(Dispatchers.IO) {
                try {
                    val snap = currentSnapshot
                    val pfd = tunInterface
                    val fd = runCatching {
                        if (pfd != null && pfd.fileDescriptor.valid()) pfd.fd else -1
                    }.getOrDefault(-1)
                    val targetPath = if (fd >= 0) {
                        runCatching { android.system.Os.readlink("/proc/self/fd/$fd") }.getOrDefault("")
                    } else {
                        ""
                    }
                    val isCharDevice = if (pfd != null && fd >= 0) {
                        runCatching {
                            android.system.OsConstants.S_ISCHR(
                                android.system.Os.fstat(pfd.fileDescriptor).st_mode,
                            )
                        }.getOrDefault(false)
                    } else {
                        false
                    }
                    val iffName = if (fd >= 0) {
                        runCatching {
                            com.mirage.vpn.data.StandCheckContract.parseTunInterfaceFromFdInfo(
                                File("/proc/self/fdinfo/$fd").readText(),
                            )
                        }.getOrDefault("")
                    } else {
                        ""
                    }
                    val bridgeRunning = hevSession != null &&
                        runCatching { HevTunnelBridge.isRunning() }.getOrDefault(false)
                    val bundle = android.os.Bundle().apply {
                        putInt(VpnIpc.EXTRA_OBS_SERVICE_PID, Process.myPid())
                        putLong(VpnIpc.EXTRA_OBS_OPERATION_ID, snap.operationId)
                        putString(VpnIpc.EXTRA_OBS_STATE, snap.state.name)
                        putString(VpnIpc.EXTRA_OBS_ENGINE_NAME, snap.engineName)
                        putInt(VpnIpc.EXTRA_OBS_SOCKS_PORT, snap.socksPort)
                        putBoolean(VpnIpc.EXTRA_OBS_TRAFFIC_HELD, snap.trafficHeld)
                        putString(VpnIpc.EXTRA_OBS_HEALTH, snap.health.name)
                        putBoolean(VpnIpc.EXTRA_OBS_ADAPTIVE_ACTIVE, snap.adaptiveActive)
                        putString(VpnIpc.EXTRA_OBS_ADAPTIVE_PHASE, snap.adaptivePhase.name)
                        putLong(VpnIpc.EXTRA_OBS_ADAPTIVE_TRIAL_STARTS, adaptiveTrialStarts.get())
                        putInt(VpnIpc.EXTRA_OBS_TUN_FD, fd)
                        putString(VpnIpc.EXTRA_OBS_TUN_TARGET_PATH, targetPath)
                        putBoolean(VpnIpc.EXTRA_OBS_TUN_IS_CHAR_DEVICE, isCharDevice)
                        putString(VpnIpc.EXTRA_OBS_TUN_IFACE_NAME, iffName)
                        putLong(VpnIpc.EXTRA_OBS_TUN_ESTABLISH_GEN, tunEstablishCount)
                        putBoolean(VpnIpc.EXTRA_OBS_BRIDGE_RUNNING, bridgeRunning)
                    }
                    pending.setResult(android.app.Activity.RESULT_OK, null, bundle)
                } finally {
                    pending.finish()
                }
            }
        }
    }

    private val dozeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED) return
            val idle = getSystemService(PowerManager::class.java)?.isDeviceIdleMode ?: false
            deviceIdle = idle
            statsWake.trySend(Unit)
            if (!idle) {
                dozeExits++
                monitorWake.trySend(Unit)
            } else if (adaptiveSession.isSessionAdaptive) {
                activeAdaptiveRuntime?.invalidateAndWake(doze = true)
            }
            val params = LinkedHashMap<String, Any?>(2)
            params["idle"] = idle
            activeSessionId?.let { params["sid"] = it }
            NullSpaceLogger.i(applicationContext, "SYS", "Смена режима Doze", params)
        }
    }

    private val screenPowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenInteractive = false
                    statsWake.trySend(Unit)
                    if (adaptiveSession.isSessionAdaptive) {
                        monitorWake.trySend(Unit)
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenInteractive = true
                    screenOnCount++
                    statsWake.trySend(Unit)
                    monitorWake.trySend(Unit)
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    powerSaveMode = getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
                    if (adaptiveSession.isSessionAdaptive) {
                        monitorWake.trySend(Unit)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        NullSpaceLogger.setUiLogBroadcastEnabled(false)
        statePublisher.refreshAlwaysOnLockdownAsync()
        synchronized(probePoolLock) {
            activeProbePoolService = this
        }
        val pm = getSystemService(PowerManager::class.java)
        deviceIdle = pm?.isDeviceIdleMode == true
        screenInteractive = pm?.isInteractive != false
        powerSaveMode = pm?.isPowerSaveMode == true
        serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            stateMutex.withLock {
                // Yield even if we acquired the process lock on the main thread.
                kotlinx.coroutines.yield()
                cleanupLegacyHy2Files(cacheDir)
                if (!hysteriaEngine.isRunning()) cleanupStaleHy2VpnFiles(cacheDir)
                sweepStaleHy2ProbeFiles(cacheDir)
                NullSpaceStorage.saveActiveSocksAuth(applicationContext, null)
            }
        }
        serviceScope.launch { serveStateSyncRequests() }
        ensureNotificationChannel()
        alerts.createChannel()
        VpnIpc.registerInternalReceiver(
            this,
            commandReceiver,
            VpnIpc.ACTION_REQUEST_STATE,
            VpnIpc.ACTION_CMD_STOP,
            VpnIpc.ACTION_STOP_SESSION,
            VpnIpc.ACTION_MONITOR_CHANGED,
            VpnIpc.ACTION_LIBRARY_UPDATED,
            ConnectionAlerts.RECONNECT,
            ConnectionAlerts.SWITCH,
        )
        if (BuildConfig.DEBUG && applicationContext.packageName == com.mirage.vpn.data.TestIsolationGuard.ISOLATED_TEST_PACKAGE) {
            VpnIpc.registerInternalReceiver(
                this,
                isolatedObserveReceiver,
                VpnIpc.ACTION_ISOLATED_OBSERVE_TUN,
            )
            isolatedObserveReceiverRegistered = true
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                dozeReceiver,
                IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { err ->
            NullSpaceLogger.w(applicationContext, "SYS", "Ошибка registerReceiver(dozeReceiver)", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }
        runCatching {
            val powerFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            }
            ContextCompat.registerReceiver(
                this,
                screenPowerReceiver,
                powerFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { err ->
            NullSpaceLogger.w(applicationContext, "SYS", "Ошибка registerReceiver(screenPowerReceiver)", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }
        NullSpaceLogger.i(applicationContext, TAG, "CoreVpnService создан", mapOf("pid" to Process.myPid()))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val receivedNs = VpnTiming.now()
        val action = intent?.action ?: "null"
        NullSpaceLogger.d(applicationContext, TAG, "onStartCommand", mapOf("action" to action, "startId" to startId, "state" to currentState.name))
        val commandId = intent?.getLongExtra(VpnIpc.EXTRA_COMMAND_ID, 0L) ?: 0L
        when (intent?.action) {
            VpnIpc.ACTION_STOP -> commandAdmission.onStopIntent(startId = startId, commandId = commandId)
            VpnIpc.ACTION_START, VpnService.SERVICE_INTERFACE, null -> {
                val profileId = intent?.getStringExtra(VpnIpc.EXTRA_PROFILE_ID)
                val expectedConfigDigest = intent?.getStringExtra(VpnIpc.EXTRA_EXPECTED_CONFIG_DIGEST)?.ifBlank { null }
                val automaticExpectation = VpnIpc.parseAutomaticExpectation(intent)
                val allowTunReplacement = intent?.getBooleanExtra(VpnIpc.EXTRA_ALLOW_TUN_REPLACEMENT, true) ?: true
                commandAdmission.onStartIntent(
                    profileId = profileId,
                    expectedConfigDigest = expectedConfigDigest,
                    startId = startId,
                    commandId = commandId,
                    receivedNs = receivedNs,
                    automaticExpectation = automaticExpectation,
                    allowTunReplacement = allowTunReplacement,
                )
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        NullSpaceLogger.i(applicationContext, TAG, "Задача приложения смахнута (onTaskRemoved)", mapOf("state" to currentState.name))
        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        NullSpaceLogger.w(applicationContext, TAG, "Система отозвала разрешение VPN (onRevoke)", mapOf("state" to currentState.name))
        tunRetirement.closeAllNow()
        commandAdmission.onRevoke()
    }

    override fun onDestroy() {
        NullSpaceLogger.i(applicationContext, TAG, "CoreVpnService уничтожается (onDestroy)", mapOf("state" to currentState.name))
        runCatching { unregisterReceiver(commandReceiver) }.onFailure { err ->
            NullSpaceLogger.w(applicationContext, TAG, "Ошибка unregisterReceiver(commandReceiver)", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }
        if (isolatedObserveReceiverRegistered) {
            runCatching { unregisterReceiver(isolatedObserveReceiver) }
            isolatedObserveReceiverRegistered = false
        }
        runCatching { unregisterReceiver(dozeReceiver) }.onFailure { err ->
            NullSpaceLogger.w(applicationContext, "SYS", "Ошибка unregisterReceiver(dozeReceiver)", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }
        runCatching { unregisterReceiver(screenPowerReceiver) }.onFailure { err ->
            NullSpaceLogger.w(applicationContext, "SYS", "Ошибка unregisterReceiver(screenPowerReceiver)", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }
        recoveryOwner.release()
        heldSearchJob?.cancel()
        heldSearchJob = null
        activeAdaptiveRuntime?.stopSession()
        activeAdaptiveRuntime = null
        adaptiveSession.terminate()
        unregisterAdaptiveLinkTracker()
        val shouldCloseProbePool = synchronized(probePoolLock) {
            val owned = activeProbePoolService === this || activeProbePoolService == null
            if (activeProbePoolService === this) {
                activeProbePoolService = null
            }
            owned
        }
        if (shouldCloseProbePool) {
            sharedProbePoolHolder?.closeAndClear()
        }
        cancelReloads()
        activeHeldTunRecovery?.cancelByManualStop()
        activeHeldTunRecovery = null
        commands.close()
        alerts.close()
        tunRetirement.closeAllNow()
        serviceScope.cancel()
        if (currentSnapshot.state != VpnConnectionState.STOPPED) {
            publishState(VpnStatusSnapshot(state = VpnConnectionState.STOPPED, operationId = currentSnapshot.operationId))
        }
        statePublisher.shutdown()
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
                        NullSpaceLogger.e(applicationContext, TAG, "Не завершена очистка VPN", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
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

    private val stateSyncRequests = Channel<Unit>(Channel.CONFLATED)
    private val pendingForceLiveVerify = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun verifyLiveStateAndPublish(forceVerify: Boolean = true) {
        if (forceVerify) pendingForceLiveVerify.set(true)
        stateSyncRequests.trySend(Unit)
    }

    private suspend fun serveStateSyncRequests() {
        for (request in stateSyncRequests) {
            val forceVerify = pendingForceLiveVerify.getAndSet(false)
            stateMutex.withLock {
                val snapshot = currentSnapshot
                val id = snapshot.operationId
                if (currentState == VpnConnectionState.RUNNING && snapshot.socksPort > 0) {
                    val elapsedSinceVerify = SystemClock.elapsedRealtime() - lastLiveVerifyElapsedMs
                    if (forceVerify || elapsedSinceVerify >= 25_000L) {
                        val alive = runCatching {
                            withTunnelDeadline(DISCONNECT_TIMEOUT_MS, ::resetStalledVpnProcess) {
                                nativeCall { localFault(checkSocks = false) == null }
                            } == true
                        }.getOrDefault(false)
                        if (!alive) {
                            signalLocalFailure(id)
                            return@withLock
                        }
                        lastLiveVerifyElapsedMs = SystemClock.elapsedRealtime()
                    }
                }
                commands.commit(id) { publishState(currentSnapshot) }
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
        NullSpaceLogger.i(applicationContext, TAG, "Смена состояния VPN", params)
    }

    private fun cancelReloads() {
        heldRetryJob?.cancel()
        heldRetryJob = null
        recoveryOwner.release()
        activeAdaptiveRuntime?.closeOwner()
        activeAdaptiveRuntime = null
        monitorJob?.cancel()
        monitorJob = null
        heldSearchJob?.cancel()
        heldSearchJob = null
        statsJob?.cancel()
        statsJob = null
        stallSignal = null
        adaptiveMonitorOperation = null
    }

    private val alertAdmission: AlertCommandAdmission by lazy {
        AlertCommandAdmission(
            commands = commands,
            scope = serviceScope,
            ioDispatcher = Dispatchers.IO,
            myPid = { Process.myPid() },
            currentSnapshot = { currentSnapshot },
            activeSessionId = { activeSessionId },
            readLatestCommand = { runCatching { VpnIpc.readLatestCommand(applicationContext) } },
            readLibraryWithStamp = { runCatching { NullSpaceStorage.readLibraryWithStamp(applicationContext) } },
            readLibraryStamp = { runCatching { NullSpaceStorage.readLibraryStamp(applicationContext) } },
            resolveTunPolicy = { settings ->
                tun.activePolicyIfValid { it.fileDescriptor.valid() }
                    ?: TunPolicy.resolve(applicationContext, settings)
            },
            currentPingNetworkType = { recovery.link.pingNetworkType },
            withTunnelLock = { block -> stateMutex.withLock { block() } },
            onAlertStartAccepted = { onStartCommandAccepted(commandId = null, resetExternalSession = true) },
            runAlertStart = { opId, previousOpId, target, failoverTriedIds ->
                startRequestedProfile(
                    expected = opId,
                    profileId = target.profile.id,
                    triedIds = failoverTriedIds,
                    isInternalReconnect = false,
                    retryFromHeldTun = false,
                    origin = StartOrigin.USER_MANUAL,
                    previousOp = previousOpId,
                    queuedNs = VpnTiming.now(),
                    verifiedTarget = target,
                    lockHeld = true,
                    allowTunReplacement = false,
                )
            },
            onSwitchExhausted = { settings -> confirmLoss(ConnectionHealth.EXHAUSTED, settings) },
            onLibraryReadError = { action, err ->
                NullSpaceLogger.w(
                    applicationContext,
                    TAG,
                    "Команда из уведомления отклонена: ошибка чтения библиотеки",
                    mapOf("action" to action, "code" to LogSanitizer.classifyFailureCode(err)),
                )
            },
            onCommandReadError = { action, err ->
                NullSpaceLogger.w(
                    applicationContext,
                    TAG,
                    "Команда из уведомления отклонена: ошибка чтения очереди команд",
                    mapOf("action" to action, "code" to LogSanitizer.classifyFailureCode(err)),
                )
            },
            onEmptyLibrary = {
                NullSpaceLogger.w(
                    applicationContext,
                    TAG,
                    "Переподключение из уведомления пропущено: список серверов пуст",
                )
            },
            onTargetRejected = { action, outcome ->
                val code = when (outcome) {
                    is ServiceStartVerificationOutcome.InvalidConfig -> LogSanitizer.classifyFailureCode(outcome.error)
                    is ServiceStartVerificationOutcome.InvalidTunPolicy -> LogSanitizer.classifyFailureCode(outcome.error)
                    is ServiceStartVerificationOutcome.ReadFailure -> LogSanitizer.classifyFailureCode(outcome.error)
                    is ServiceStartVerificationOutcome.RejectedAutomatic -> outcome.reason.name
                    is ServiceStartVerificationOutcome.MissingTarget -> "MISSING_TARGET"
                    is ServiceStartVerificationOutcome.Valid -> "VALID"
                }
                NullSpaceLogger.w(
                    applicationContext,
                    TAG,
                    "Команда из уведомления отклонена: цель не прошла проверку",
                    mapOf("action" to action, "code" to code),
                )
            },
            currentOutageTriedIds = { outage.tried },
            loadQualityScorer = { settings ->
                if (settings.qualityDiagnosticsEnabled) serverQuality.load() else null
            },
        )
    }

    private val commandAdmission: ServiceCommandAdmission by lazy {
        ServiceCommandAdmission(
            commands = commands,
            ioDispatcher = Dispatchers.IO,
            myPid = { Process.myPid() },
            currentSnapshot = { currentSnapshot },
            hasActiveTunnel = { currentState != VpnConnectionState.STOPPED || hasResources() },
            readLatestCommand = { runCatching { VpnIpc.readLatestCommand(applicationContext) } },
            verifyTarget = { profileId, expectedConfigDigest ->
                verifyStartTarget(profileId, expectedConfigDigest, null, allowTunReplacement = true)
            },
            verifyTargetWithExpectation = { profileId, expectedConfigDigest, expectation ->
                verifyStartTarget(profileId, expectedConfigDigest, expectation, allowTunReplacement = true)
            },
            verifyTargetWithOptions = { profileId, expectedConfigDigest, expectation, allowTunReplacement ->
                verifyStartTarget(profileId, expectedConfigDigest, expectation, allowTunReplacement)
            },
            reverifyBeforePromote = { profileId, expectedConfigDigest, initial ->
                reverifyStartTarget(profileId, expectedConfigDigest, null, allowTunReplacement = true, initial)
            },
            reverifyBeforePromoteWithExpectation = { profileId, expectedConfigDigest, expectation, initial ->
                reverifyStartTarget(profileId, expectedConfigDigest, expectation, allowTunReplacement = true, initial)
            },
            reverifyBeforePromoteWithOptions = { profileId, expectedConfigDigest, expectation, allowTunReplacement, initial ->
                reverifyStartTarget(profileId, expectedConfigDigest, expectation, allowTunReplacement, initial)
            },
            reconcileRejectedStart = { rejectedCommandId, activeCommandId ->
                VpnIpc.reconcileRejectedStart(applicationContext, rejectedCommandId, activeCommandId)
            },
            promoteToForeground = { text -> promoteToForeground(text) },
            stopForegroundRemove = { stopForegroundCompat() },
            stopSelfResult = { sid -> stopSelfResult(sid) },
            publishIdleError = { opId, errorMessage ->
                publishState(
                    VpnStatusSnapshot(
                        state = VpnConnectionState.STOPPED,
                        operationId = opId,
                        errorMessage = errorMessage,
                    ),
                )
            },
            onStartAccepted = { cmdId, _ -> onStartCommandAccepted(cmdId, resetExternalSession = true) },
            runStart = { opId, request ->
                sessionBaselineStopId = if (request.dispatchedCommandId == 0L) request.baselineStopId else 0L
                if (request.receivedNs != 0L) {
                    if (request.dispatchedElapsedNs != 0L) {
                        VpnTiming.mark(opId, TimingStage.COMMAND_SENT, atNs = request.dispatchedElapsedNs)
                    }
                    VpnTiming.mark(opId, TimingStage.COMMAND_RECEIVED, atNs = request.receivedNs)
                }
                startRequestedProfile(
                    expected = opId,
                    profileId = request.profileId,
                    triedIds = emptySet(),
                    isInternalReconnect = false,
                    retryFromHeldTun = false,
                    origin = request.origin,
                    previousOp = null,
                    queuedNs = VpnTiming.now(),
                    expectedConfigDigest = request.expectedConfigDigest,
                    verifiedTarget = request.verifiedTarget,
                    lockHeld = true,
                    allowTunReplacement = request.allowTunReplacement,
                )
            },
            onStopAccepted = { cmdId -> onStopCommandAccepted(cmdId) },
            runStop = { opId, initiator, errorMessage ->
                executeStopOperation(opId, initiator, errorMessage)
            },
            onVerificationRejected = { outcome, hasActive ->
                when (outcome) {
                    is ServiceStartVerificationOutcome.ReadFailure -> {
                        NullSpaceLogger.w(
                            applicationContext,
                            TAG,
                            "Запуск отклонён: ошибка чтения библиотеки",
                            mapOf("code" to LogSanitizer.classifyFailureCode(outcome.error)),
                        )
                    }
                    is ServiceStartVerificationOutcome.RejectedAutomatic -> {
                        NullSpaceLogger.w(
                            applicationContext,
                            TAG,
                            "Автоматический запуск отклонён: профиль устарел",
                            mapOf("reason" to outcome.reason.name),
                        )
                    }
                    is ServiceStartVerificationOutcome.MissingTarget -> {
                        NullSpaceLogger.w(
                            applicationContext,
                            TAG,
                            "Запуск отклонён: целевой профиль отсутствует",
                            mapOf("hasActiveTunnel" to hasActive),
                        )
                    }
                    is ServiceStartVerificationOutcome.InvalidConfig -> {
                        NullSpaceLogger.w(
                            applicationContext,
                            TAG,
                            "Запуск отклонён: некорректная конфигурация профиля",
                            mapOf("code" to LogSanitizer.classifyFailureCode(outcome.error), "hasActiveTunnel" to hasActive),
                        )
                    }
                    is ServiceStartVerificationOutcome.InvalidTunPolicy -> {
                        NullSpaceLogger.w(
                            applicationContext,
                            TAG,
                            "Запуск отклонён: некорректная политика TUN",
                            mapOf("code" to LogSanitizer.classifyFailureCode(outcome.error), "hasActiveTunnel" to hasActive),
                        )
                    }
                    is ServiceStartVerificationOutcome.Valid -> Unit
                }
            },
            onStopSessionReadError = { error ->
                NullSpaceLogger.w(applicationContext, TAG, "Не удалось проверить команду запуска", mapOf("code" to LogSanitizer.classifyFailureCode(error)))
            },
            isForeground = { isForegroundService },
            withTunnelLock = { block -> stateMutex.withLock { block() } },
        )
    }

    private suspend fun reverifyStartTarget(
        profileId: String?,
        expectedConfigDigest: String?,
        automaticExpectation: AutomaticStartExpectation?,
        allowTunReplacement: Boolean,
        initial: VerifiedStartTarget?,
    ): ServiceStartVerificationOutcome {
        val isAutomatic = expectedConfigDigest != null || automaticExpectation != null
        val pinnedPolicy = if (!allowTunReplacement) {
            tun.activePolicyIfValid { it.fileDescriptor.valid() }
        } else {
            null
        }
        val currentStamp = runCatching { NullSpaceStorage.readLibraryStamp(applicationContext) }
            .getOrElse { err -> return ServiceStartVerificationOutcome.ReadFailure(err) }
        if (!isAutomatic &&
            profileId != null &&
            initial != null &&
            AdaptiveLibraryStamp.matches(initial.libraryStamp, currentStamp)
        ) {
            if (pinnedPolicy != null) {
                return ServiceStartVerificationOutcome.Valid(initial.copy(tunPolicy = pinnedPolicy))
            }
            return ServiceStartTargetCheck.reverifyTunPolicy(initial) { settings ->
                TunPolicy.resolve(applicationContext, settings)
            }
        }
        return verifyStartTarget(profileId, expectedConfigDigest, automaticExpectation, allowTunReplacement)
    }

    private suspend fun verifyStartTarget(
        profileId: String?,
        expectedConfigDigest: String?,
        automaticExpectation: AutomaticStartExpectation? = null,
        allowTunReplacement: Boolean = true,
    ): ServiceStartVerificationOutcome {
        val libraryResult = runCatching {
            NullSpaceStorage.readLibraryWithStamp(applicationContext)
        }
        if (libraryResult.isFailure) {
            return ServiceStartVerificationOutcome.ReadFailure(libraryResult.exceptionOrNull() ?: Exception())
        }
        val library = libraryResult.getOrThrow()
        val pinnedPolicy = if (!allowTunReplacement) {
            tun.activePolicyIfValid { it.fileDescriptor.valid() }
        } else {
            null
        }
        val currentNetInfo = if (automaticExpectation?.hasNetworkExpectation == true) {
            com.mirage.vpn.core.currentPingNetworkInfo(applicationContext)
        } else {
            null
        }
        val effectiveSettings = pinnedPolicy?.alignNetworkSettings(library.settings) ?: library.settings
        val targetId = if (profileId == null && automaticExpectation == null && expectedConfigDigest == null) {
            ServerSelectionPolicy.backgroundProfileId(
                library.profiles, library.subscriptions, effectiveSettings,
                networkType = { currentPingNetworkType(applicationContext) },
                qualityScorer = { serverQuality.load() },
            )
        } else profileId
        return ServiceStartTargetCheck.verifyForAdmission(
            profiles = library.profiles,
            settings = effectiveSettings,
            requestedProfileId = targetId,
            expectedConfigDigest = expectedConfigDigest,
            libraryStamp = library.stamp,
            automaticExpectation = automaticExpectation,
            currentNetworkType = currentNetInfo?.type,
            currentNetworkHandle = currentNetInfo?.networkHandle,
            checkCurrentNetwork = automaticExpectation?.hasNetworkExpectation == true,
            resolveTunPolicy = { settings -> pinnedPolicy ?: TunPolicy.resolve(applicationContext, settings) },
        )
    }

    private fun onStartCommandAccepted(commandId: Long?, resetExternalSession: Boolean) {
        commandId?.let { acceptedCommandId = it }
        if (resetExternalSession) {
            activeAdaptiveRuntime?.stopSession()
            activeAdaptiveRuntime = null
            adaptiveSession.terminate()
            adaptiveSessionSourceFingerprint = ""
            activeSessionId = null
            unregisterAdaptiveLinkTracker()
            cancelReloads()
            alerts.clear()
            outage.recovered()
            sessionReserve = null
            partialDetector.reset()
            lastDiagnosticState = ConnectionDiagnosticState.UNKNOWN
            activeHeldTunRecovery?.cancelByManualStop()
            activeHeldTunRecovery = null
            promoteToForeground("Подключение...")
            budget = RecoveryBudget(SystemClock::elapsedRealtime, maxHeldAttempts = 3)
        } else {
            cancelReloads()
        }
    }

    private fun onStopCommandAccepted(commandId: Long?) {
        commandId?.let { acceptedCommandId = it }
        activeAdaptiveRuntime?.stopSession()
        activeAdaptiveRuntime = null
        adaptiveSession.terminate()
        adaptiveSessionSourceFingerprint = ""
        activeSessionId = null
        unregisterAdaptiveLinkTracker()
        cancelReloads()
        alerts.clear()
        outage.recovered()
        sessionReserve = null
        partialDetector.reset()
        lastDiagnosticState = ConnectionDiagnosticState.UNKNOWN
        activeHeldTunRecovery?.cancelByManualStop()
        activeHeldTunRecovery = null
    }

    private fun requestStart(
        profileId: String?,
        startId: Int? = null,
        expected: Long? = null,
        failoverTriedIds: Set<String> = emptySet(),
        isInternalReconnect: Boolean = false,
        retryFromHeldTun: Boolean = false,
        automatic: Boolean = false,
        origin: StartOrigin? = null,
        commandId: Long? = null,
        receivedNs: Long = 0L,
        queuedNs: Long = VpnTiming.now(),
        expectedConfigDigest: String? = null,
        resetExternalSession: Boolean? = null,
    ): Boolean {
        val resolvedOrigin = origin ?: when {
            isInternalReconnect || retryFromHeldTun || automatic -> StartOrigin.INTERNAL_RECOVERY
            expectedConfigDigest != null -> StartOrigin.USER_AUTO_SELECT
            else -> StartOrigin.USER_MANUAL
        }
        val shouldResetSession = resetExternalSession ?: (startId != null || resolvedOrigin.resetsExternalSession)
        return commands.submit(
            startId = startId,
            expected = expected,
            commandId = commandId,
            onAccepted = { onStartCommandAccepted(commandId, resetExternalSession = shouldResetSession) },
        ) { opId ->
            if (receivedNs != 0L) {
                VpnTiming.mark(opId, TimingStage.COMMAND_RECEIVED, atNs = receivedNs)
            }
            startRequestedProfile(
                expected = opId,
                profileId = profileId,
                triedIds = failoverTriedIds,
                isInternalReconnect = isInternalReconnect,
                retryFromHeldTun = retryFromHeldTun,
                origin = resolvedOrigin,
                previousOp = expected,
                queuedNs = queuedNs,
                expectedConfigDigest = expectedConfigDigest,
            )
        }
    }

    private suspend fun startRequestedProfile(
        expected: Long,
        profileId: String?,
        triedIds: Set<String>,
        isInternalReconnect: Boolean = false,
        retryFromHeldTun: Boolean = false,
        automatic: Boolean = false,
        origin: StartOrigin? = null,
        failover: FailoverDecision? = null,
        adaptiveDecision: AdaptiveDecision? = null,
        previousOp: Long? = null,
        queuedNs: Long,
        expectedConfigDigest: String? = null,
        verifiedTarget: VerifiedStartTarget? = null,
        lockHeld: Boolean = false,
        allowTunReplacement: Boolean = true,
    ): Boolean {
        require(failover == null || adaptiveDecision == null) { "failover and adaptiveDecision are mutually exclusive" }
        val effectiveOrigin = origin ?: when {
            adaptiveDecision != null -> StartOrigin.ADAPTIVE_SWITCH
            failover != null || isInternalReconnect || retryFromHeldTun || automatic -> StartOrigin.INTERNAL_RECOVERY
            expectedConfigDigest != null -> StartOrigin.USER_AUTO_SELECT
            else -> StartOrigin.USER_MANUAL
        }
        val operation = checkNotNull(coroutineContext[Job])
        var opId = expected
        var admitted = failover == null && adaptiveDecision == null
        var exhausted = false
        var failoverTriedIds = triedIds
        var selected: VpnProfile? = null
        var next: VpnProfile? = null
        val failedLink = recovery.link.takeIf { it.ready }?.id
        var replacing = false
        var adaptiveAdmission: AdaptiveAdmission<ParcelFileDescriptor>? = null
        var adaptiveColdStartWithoutTun = false
        try {
            // The budget includes queueing and teardown of the previous profile.
            deadline(CONNECT_TIMEOUT_MS) {
                val executeLocked: suspend () -> Unit = withLock@{
                    if (!commands.isCurrent(opId)) return@withLock
                    val started = SystemClock.elapsedRealtime()
                    val lockedNs = VpnTiming.now()
                    if (adaptiveDecision != null) {
                        val preAdoptInput = buildAdaptivePreAdoptInput(adaptiveDecision)
                        val preAdopt = adaptiveDecision.validateBeforeNetworkLock(preAdoptInput)
                        if (preAdopt is AdaptivePreAdoptResult.Rejected) {
                            if (preAdopt.rejection == AdaptiveSwitchRejection.POLICY_CHANGED ||
                                preAdopt.rejection == AdaptiveSwitchRejection.SCOPE_VIOLATION ||
                                preAdopt.rejection == AdaptiveSwitchRejection.STRATEGY_DISALLOWED ||
                                preAdopt.rejection == AdaptiveSwitchRejection.NATIVE_HY2_DISABLED
                            ) {
                                preAdoptInput.library?.settings?.let { adaptiveSession.narrowPolicy(it) }
                            }
                            NullSpaceLogger.d(
                                applicationContext,
                                TAG,
                                "Адаптивная смена отклонена до принятия",
                                mapOf("op" to expected, "reason" to preAdopt.rejection.name),
                            )
                            return@withLock
                        }
                        val preAdoptPlan = adaptiveDecision.verifyPlanBeforeAdopt(valid = preAdopt as AdaptivePreAdoptResult.Valid) { config ->
                            nativeCall { xrayEngine.validateConfig(config) }
                        }
                        if (preAdoptPlan is AdaptivePreAdoptPlanResult.Rejected) {
                            if (preAdoptPlan.rejection == AdaptiveSwitchRejection.NATIVE_HY2_DISABLED) {
                                preAdoptInput.library?.settings?.let { adaptiveSession.narrowPolicy(it) }
                            }
                            NullSpaceLogger.d(
                                applicationContext,
                                TAG,
                                "Адаптивная смена отклонена при сверке плана до остановки ядра",
                                mapOf(
                                    "op" to expected,
                                    "reason" to preAdoptPlan.rejection.name,
                                    "detail" to preAdoptPlan.detail,
                                ),
                            )
                            return@withLock
                        }
                        val liveInput = buildAdaptivePreAdoptInput(adaptiveDecision)
                        val validPreAdopt = adaptiveDecision.recheckAfterPlan(preAdoptInput, liveInput)
                        if (validPreAdopt !is AdaptivePreAdoptResult.Valid) {
                            liveInput.library?.settings?.let { adaptiveSession.narrowPolicy(it) }
                            return@withLock
                        }
                        val tracker = adaptiveLinkTracker
                        val adoptResult = synchronized(networkLock) {
                            val networkInput = AdaptiveNetworkCheckInput(
                                trackerSnapshot = tracker?.snapshot() ?: AdaptiveLinkSnapshot(),
                                livePhysicalHandle = observedPhysicalNetwork?.networkHandle,
                                recovery = recovery,
                                bridgeGeneration = bridgeGeneration,
                            )
                            val commitInput = AdaptiveCommitCheckInput(
                                currentStateRunning = currentState == VpnConnectionState.RUNNING,
                                runningProfileId = currentSnapshot.profileId,
                                session = adaptiveSession,
                                nowElapsedMs = SystemClock.elapsedRealtime(),
                            )
                            adaptiveDecision.commitIfCurrentLocked(
                                commands = commands,
                                expected = expected,
                                operation = operation,
                                onAccepted = ::cancelReloads,
                                networkInput = networkInput,
                                commitInput = commitInput,
                            )
                        }
                        if (adoptResult is AdaptiveAdoptResult.Rejected) {
                            NullSpaceLogger.d(
                                applicationContext,
                                TAG,
                                "Адаптивная смена отклонена при принятии",
                                mapOf("op" to expected, "reason" to adoptResult.rejection.name),
                            )
                            return@withLock
                        }
                        val adopted = adoptResult as AdaptiveAdoptResult.Adopted
                        opId = adopted.newOpId
                        admitted = true
                        VpnTiming.mark(opId, TimingStage.ADAPTIVE_ADOPT, recovery.revision, roundId = adaptiveDecision.token.requestId)
                        VpnTiming.mark(opId, TimingStage.START_QUEUED, atNs = queuedNs, previousOp = expected)
                        VpnTiming.mark(opId, TimingStage.TUNNEL_LOCKED, atNs = lockedNs)
                        VpnTiming.mark(opId, TimingStage.POLICY_READY)

                        val expectedTun = checkNotNull(tunInterface) { "Отсутствует TUN" }
                        val admission = AdaptiveAdmission(
                            decision = adaptiveDecision,
                            opId = opId,
                            expectedTun = expectedTun,
                            expectedTunPolicy = validPreAdopt.resolvedTunPolicy,
                            effectivePolicy = validPreAdopt.effectivePolicy,
                            effectiveSettings = validPreAdopt.effectiveSettings,
                            adoptedOwnerEpoch = adopted.adoptedOwnerEpoch,
                            targetGroup = validPreAdopt.targetGroup,
                            planNowEpochSec = validPreAdopt.nowEpochSec,
                            nativeHy2Allowed = validPreAdopt.nativeHy2Allowed,
                        )
                        adaptiveAdmission = admission
                        val profile = validPreAdopt.targetProfile
                        val settings = validPreAdopt.effectiveSettings
                        val policy = validPreAdopt.resolvedTunPolicy
                        selected = profile

                        replacing = true
                        val switching = commands.commit(opId) {
                            val outageCause = if (adaptiveDecision.wasValidated) {
                                ConnectionHealth.PATH_UNAVAILABLE
                            } else {
                                ConnectionHealth.PROBE_ERROR
                            }
                            outage.confirm(outageCause)
                            val sid = activeSessionId
                            alerts.show(ConnectionHealth.SWITCHING, sid, settings) {
                                commands.isCurrent(opId) && activeSessionId == sid
                            }
                            transitionState(VpnConnectionState.STARTING, "adaptive_switch", opId)
                            val adaptiveState = adaptiveSession.state
                            publishState(
                                VpnStatusSnapshot(
                                    state = VpnConnectionState.STARTING,
                                    profileId = profile.id,
                                    operationId = opId,
                                    profileName = profile.name,
                                    failoverActive = settings.autoFailoverEnabled,
                                    adaptiveActive = true,
                                    adaptivePhase = AdaptivePhase.SWITCH,
                                    adaptiveReason = adaptiveState.reason,
                                    strategy = adaptiveDecision.candidate.key.strategyId,
                                    attemptCount = adaptiveState.attemptCount,
                                    nextRetryAtElapsedMs = 0L,
                                    trafficHeld = false,
                                    appliedConfigDigest = liveAppliedConfigDigest(),
                                    appliedProfileDigest = liveAppliedProfileDigest(),
                                    health = ConnectionHealth.SWITCHING,
                                ),
                            )
                        }
                        if (!switching) return@withLock
                        VpnTiming.mark(opId, TimingStage.PREVIOUS_STOPPING)
                        stopInternalLocked(keepTun = true, observeNetwork = true)
                        VpnTiming.mark(opId, TimingStage.PREVIOUS_STOPPED)
                        replacing = false

                        connectLocked(
                            profile = profile,
                            settings = settings,
                            policy = policy,
                            opId = opId,
                            connectStartMs = started,
                            failoverTriedIds = emptySet(),
                            isInternalReconnect = false,
                            origin = StartOrigin.ADAPTIVE_SWITCH,
                            adaptiveAdmission = admission,
                        )
                        return@withLock
                    }

                    val effectiveAllowTunReplacement = allowTunReplacement &&
                        effectiveOrigin == StartOrigin.USER_MANUAL &&
                        !isInternalReconnect &&
                        !retryFromHeldTun &&
                        !automatic &&
                        failover == null
                    val livePinnedPolicy = if (!effectiveAllowTunReplacement) {
                        tun.activePolicyIfValid { it.fileDescriptor.valid() }
                    } else {
                        null
                    }
                    val profiles: List<VpnProfile>
                    val rawSettings: AppSettings
                    val profile: VpnProfile?
                    val policy: TunPolicy?
                    val observedNetwork = recovery.link.pingNetworkType
                    if (verifiedTarget != null && failover == null) {
                        profile = verifiedTarget.profile
                        rawSettings = verifiedTarget.settings
                        policy = livePinnedPolicy ?: verifiedTarget.tunPolicy
                        profiles = verifiedTarget.profiles ?: if (rawSettings.autoFailoverEnabled && !isInternalReconnect) {
                            runCatching { NullSpaceStorage.readLibrary(applicationContext).second }.getOrDefault(emptyList())
                        } else {
                            emptyList()
                        }
                    } else {
                        val (_, loadedProfiles, loadedSettings) = NullSpaceStorage.readLibrary(applicationContext)
                        profiles = loadedProfiles
                        rawSettings = loadedSettings
                        val localPingContext = FailoverPingContext(
                            if (failover != null) failover.networkType
                            else observedNetwork ?: currentPingNetworkType(applicationContext),
                            rawSettings.hy2ViaXray,
                        )
                        profile = when {
                            failover != null -> nextBackup(
                                profiles, failover.profileId, failover.tried, localPingContext, rawSettings,
                            )
                            else -> when (
                                val checked = ServiceStartTargetCheck.verifyTarget(
                                    profiles = profiles,
                                    settings = rawSettings,
                                    requestedProfileId = profileId,
                                    expectedConfigDigest = expectedConfigDigest,
                                )
                            ) {
                                is StartTargetCheckResult.Valid -> checked.profile
                                is StartTargetCheckResult.RejectedAutomatic -> {
                                    NullSpaceLogger.w(
                                        applicationContext,
                                        TAG,
                                        "Автоматический запуск отклонён перед переключением",
                                        mapOf("reason" to checked.reason.name),
                                    )
                                    return@withLock
                                }

                                is StartTargetCheckResult.MissingTarget -> {
                                    if (ServiceStartTargetCheck.decideMissingTargetAction(hasRunningSession()) ==
                                        MissingTargetAction.KEEP_RUNNING_TUNNEL
                                    ) {
                                        NullSpaceLogger.w(
                                            applicationContext,
                                            TAG,
                                            "Целевой профиль исчез во время подготовки; сохраняем текущий туннель",
                                            mapOf("opId" to opId),
                                        )
                                        return@withLock
                                    }
                                    error(checked.message)
                                }
                            }
                        }
                        policy = profile?.let { livePinnedPolicy ?: TunPolicy.resolve(applicationContext, rawSettings) }
                    }
                    val settings = livePinnedPolicy?.alignNetworkSettings(rawSettings) ?: rawSettings
                    val pingContext by lazy(LazyThreadSafetyMode.NONE) {
                        val networkType = if (failover != null) failover.networkType
                            else observedNetwork ?: currentPingNetworkType(applicationContext)
                        FailoverPingContext(networkType, settings.hy2ViaXray)
                    }
                    if (admitted) selected = profile
                    coroutineContext.ensureActive()
                    if (failover != null) {
                        // Admit immediately before switching, with the tunnel mutex already held.
                        val applied = synchronized(networkLock) {
                            val runningProfile = currentSnapshot.profileId
                                .takeIf { currentState == VpnConnectionState.RUNNING }
                            failover.commitIfCurrent(commands, expected, recovery, runningProfile, outage) {
                                if (profile == null) {
                                    exhausted = true
                                } else {
                                    opId = checkNotNull(commands.adopt(expected, operation, ::cancelReloads))
                                    admitted = true
                                    failoverTriedIds = failover.tried + failover.profileId
                                }
                            }
                        }
                        if (!applied) {
                            NullSpaceLogger.d(applicationContext, TAG, "Автоматическая смена профиля отменена: состояние изменилось")
                        }
                        if (exhausted) commands.commit(expected) { confirmLoss(ConnectionHealth.EXHAUSTED, settings, opId = expected) }
                        if (!admitted) return@withLock
                    }
                    checkNotNull(profile)
                    checkNotNull(policy)
                    if (failover == null && !isInternalReconnect && triedIds.isNotEmpty()) {
                        // A queued configuration fallback may outlive a subscription refresh.
                        val reserve = sessionReserve
                        if (reserve != null) {
                            check(reserve.accepts(profile, pingContext)) { "Резервный профиль изменился" }
                        } else {
                            check(profiles.any { it.id in triedIds && it.subscriptionId == profile.subscriptionId }) {
                                "Подписка резервного профиля изменилась"
                            }
                        }
                    }
                    VpnTiming.mark(opId, TimingStage.START_QUEUED, atNs = queuedNs,
                        previousOp = if (failover != null) expected else previousOp)
                    VpnTiming.mark(opId, TimingStage.TUNNEL_LOCKED, atNs = lockedNs)
                    VpnTiming.mark(opId, TimingStage.POLICY_READY)
                    selected = profile
                    if (currentState != VpnConnectionState.STOPPED || hasResources()) {
                        replacing = true
                        val switching = commands.commit(opId) {
                            if (failoverTriedIds.isNotEmpty() && !isInternalReconnect) {
                                outage.confirm(ConnectionHealth.PATH_UNAVAILABLE)
                                val sid = activeSessionId
                                alerts.show(ConnectionHealth.SWITCHING, sid, settings) {
                                    commands.isCurrent(opId) && activeSessionId == sid
                                }
                            }
                            transitionState(VpnConnectionState.STARTING, "switch", opId)
                            publishState(VpnStatusSnapshot(
                                state = VpnConnectionState.STARTING, profileId = profile.id, operationId = opId,
                                profileName = profile.name, failoverActive = settings.autoFailoverEnabled,
                                appliedConfigDigest = liveAppliedConfigDigest(),
                                appliedProfileDigest = liveAppliedProfileDigest(),
                                health = when {
                                    isInternalReconnect -> ConnectionHealth.RECONNECTING
                                    failoverTriedIds.isNotEmpty() -> ConnectionHealth.SWITCHING
                                    else -> ConnectionHealth.CHECKING
                                },
                            ))
                        }
                        if (!switching) return@withLock
                        VpnTiming.mark(opId, TimingStage.PREVIOUS_STOPPING)
                        stopInternalLocked(keepTun = true, observeNetwork = effectiveOrigin.preservesNetworkObserverOnReplace)
                        VpnTiming.mark(opId, TimingStage.PREVIOUS_STOPPED)
                        replacing = false
                    }
                    val hasLiveTunBeforeConnect = tunInterface?.fileDescriptor?.valid() == true
                    adaptiveColdStartWithoutTun = ColdStartFailurePolicy.isAdaptiveColdStartWithoutTun(
                        adaptiveRuntimeEnabled = AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled,
                        adaptiveRecoverySetting = settings.adaptiveRecovery,
                        hasLiveTun = hasLiveTunBeforeConnect,
                        isAdaptiveSwitchDecision = false,
                    )
                    if (settings.autoFailoverEnabled && !isInternalReconnect && !adaptiveColdStartWithoutTun) {
                        if (effectiveOrigin == StartOrigin.USER_AUTO_SELECT) {
                            val planned = SessionReserve.plan(
                                profiles, profile, pingContext,
                                if (settings.qualityDiagnosticsEnabled) serverQuality.load() else null,
                                selectionScope = SelectionScope(settings),
                            )
                            if (!commands.commit(opId) { sessionReserve = planned }) return@withLock
                        }
                        next = nextBackup(profiles, profile.id, failoverTriedIds, pingContext, settings)
                    }
                    connectLocked(
                        profile = profile,
                        settings = settings,
                        policy = policy,
                        opId = opId,
                        connectStartMs = started,
                        failoverTriedIds = failoverTriedIds,
                        isInternalReconnect = isInternalReconnect,
                        origin = effectiveOrigin,
                        allowTunReplacement = effectiveAllowTunReplacement,
                    )
                }
                if (lockHeld) executeLocked() else stateMutex.withLock { executeLocked() }
            }
        } catch (cancelled: CancellationException) {
            // The successor (including onDestroy) owns cleanup under stateMutex.
            if (admitted) VpnTiming.mark(opId, TimingStage.START_CANCELLED)
            throw cancelled
        } catch (err: Throwable) {
            val failureCode = LogSanitizer.classifyFailureCode(err)
            val msg = LogSanitizer.safeVpnUserErrorMessage(err)
            if (adaptiveDecision != null) {
                val elapsedBucket = ProbeProtocol.elapsedBucketOf(
                    (SystemClock.elapsedRealtime() - adaptiveDecision.trialFinishedElapsedMs).coerceAtLeast(0L),
                )
                NullSpaceLogger.e(
                    applicationContext,
                    TAG,
                    "Сбой адаптивного запуска туннеля",
                    mapOf(
                        "opId" to opId,
                        "code" to failureCode,
                        "strategy" to adaptiveDecision.candidate.key.strategyId.name,
                        "engine" to adaptiveDecision.candidate.key.engineKind.name,
                        "elapsedMs" to elapsedBucket,
                    ),
                )
            } else {
                NullSpaceLogger.e(
                    applicationContext,
                    TAG,
                    "Сбой запуска туннеля",
                    mapOf("opId" to opId, "code" to failureCode),
                )
            }
            if (!admitted) return false
            VpnTiming.mark(opId, TimingStage.START_FAILED)
            if (adaptiveDecision != null) {
                // Card 08b/08c / spec 8.2: never call legacy Outage.next or HeldTunRecovery.claim on adaptive path.
                // Hold the existing TUN safely and hand off to HeldSearch if TUN is valid and cleanup is confirmed.
                holdOrStop(
                    id = opId,
                    message = "Не удалось переключить подключение",
                    profileId = selected?.id ?: adaptiveDecision.candidate.profileId,
                    exhausted = false,
                    recovery = null,
                    adaptiveFailedKey = adaptiveDecision.candidate.key,
                    heldReason = HeldReason.SWITCH_FAILED,
                )
                return true
            }
            val backup = next
            val failed = selected
            val badProfile = err is ProfileConfigException || (err is Exception && isXrayConfigFailure(err))
            val hasLiveTunNow = tunInterface?.fileDescriptor?.valid() == true
            val allowCascade = ColdStartFailurePolicy.shouldCascadeOutageNext(
                badProfile = badProfile,
                hasBackup = backup != null,
                hasFailedProfile = failed != null,
                adaptiveRuntimeEnabled = AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled,
                adaptiveRecoverySetting = adaptiveColdStartWithoutTun,
                hasLiveTun = hasLiveTunNow,
            )
            if (allowCascade && backup != null && failed != null) {
                requestStart(
                    backup.id,
                    expected = opId,
                    failoverTriedIds = failoverTriedIds + failed.id,
                    origin = if (effectiveOrigin == StartOrigin.INTERNAL_RECOVERY) {
                        StartOrigin.INTERNAL_RECOVERY
                    } else {
                        StartOrigin.USER_MANUAL
                    },
                    resetExternalSession = false,
                )
            } else {
                val temporary = !adaptiveColdStartWithoutTun &&
                    (isInternalReconnect || (effectiveOrigin.allowsHeldTunRecoveryOnFailure && !recovery.link.ready)) &&
                    !badProfile && failed != null &&
                    !replacing && err !is IllegalArgumentException
                holdOrStop(
                    opId, msg, failed?.id ?: profileId,
                    exhausted = badProfile && !isInternalReconnect && !adaptiveColdStartWithoutTun && failed != null,
                    recovery = when {
                        !temporary -> null
                        retryFromHeldTun -> activeHeldTunRecovery
                        else -> newHeldRecovery(failedLink)
                    },
                )
            }
        }
        return admitted || exhausted
    }

    private fun buildAdaptivePreAdoptInput(
        decision: AdaptiveDecision,
    ): AdaptivePreAdoptInput {
        val library = runCatching { NullSpaceStorage.readLibraryWithStamp(applicationContext) }.getOrNull()
        val resolvedTunPolicy = library?.let {
            runCatching { TunPolicy.resolve(applicationContext, it.settings) }.getOrNull()
        }
        val tunMatches = resolvedTunPolicy != null && tun.matchesCurrent(resolvedTunPolicy) {
            it.fileDescriptor.valid()
        }
        val recheckedStamp = runCatching { NullSpaceStorage.readLibraryStamp(applicationContext) }.getOrNull()
        val liveLinkEligibility = adaptiveLinkTracker?.evaluateLiveEligibility(observedPhysicalNetwork, decision.ticket)
            ?: AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
        // Re-check cleanliness, pending START, disk command queue, and monotonic clock AFTER all disk/IPC I/O.
        val allClean = adaptiveProbePoolHolder.isAllSlotsClean()
        val hasPendingStart = commands.hasPendingStart()
        val latestCmdResult = runCatching { VpnIpc.readLatestCommand(applicationContext) }
        val latestCmd = latestCmdResult.getOrNull()
        val pendingStopId = if (latestCmdResult.isFailure) -1L else latestCmd?.takeIf { it.isStop }?.id
        val lastStartId = if (latestCmdResult.isFailure) Long.MAX_VALUE else latestCmd?.takeIf { !it.isStop }?.id
        val runtimeRunningWithSocks = currentState == VpnConnectionState.RUNNING &&
            currentSnapshot.socksPort > 0 &&
            activeEngine != null &&
            hevSession != null
        val runtimeHeldWithValidTun = currentState == VpnConnectionState.RUNNING &&
            currentSnapshot.socksPort == 0 &&
            currentSnapshot.trafficHeld &&
            activeEngine == null &&
            hevSession == null &&
            tunInterface?.fileDescriptor?.valid() == true
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val nowEpochSec = System.currentTimeMillis() / 1000L
        return AdaptivePreAdoptInput(
            allProbeSlotsClean = allClean,
            pendingStopId = pendingStopId,
            lastStartId = lastStartId,
            library = library,
            recheckedLibraryStamp = recheckedStamp,
            resolvedTunPolicy = resolvedTunPolicy,
            tunMatchesCurrent = tunMatches,
            runtimeRunningWithSocks = runtimeRunningWithSocks,
            runtimeHeldWithValidTun = runtimeHeldWithValidTun,
            liveLinkEligibility = liveLinkEligibility,
            nowElapsedMs = nowElapsedMs,
            nowEpochSec = nowEpochSec,
            nativeHy2Allowed = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
            hasPendingStart = hasPendingStart,
        )
    }

    private suspend fun connectLocked(
        profile: VpnProfile,
        settings: AppSettings,
        policy: TunPolicy,
        opId: Long,
        connectStartMs: Long,
        failoverTriedIds: Set<String>,
        isInternalReconnect: Boolean,
        origin: StartOrigin,
        adaptiveAdmission: AdaptiveAdmission<ParcelFileDescriptor>? = null,
        allowTunReplacement: Boolean = true,
    ) {
        val sid = generateSessionId()
        val effectiveMtu = policy.mtu
        val isHy2 = profile.protocol == ProfileProtocol.HYSTERIA2
        val initialEngineName = if (adaptiveAdmission != null) {
            if (adaptiveAdmission.decision.candidate.key.engineKind == EngineKind.NATIVE_HY2) {
                hysteriaEngine.name
            } else {
                xrayEngine.name
            }
        } else if (isHy2 && !settings.hy2ViaXray) {
            hysteriaEngine.name
        } else {
            xrayEngine.name
        }

        val accepted = commands.commit(opId) {
            activeSessionId = sid
            if (adaptiveAdmission == null) {
                outage.switched(failoverTriedIds)
            }
            if (isInternalReconnect && outage.failure != null) {
                alerts.show(ConnectionHealth.RECONNECTING, sid, settings) {
                    commands.isCurrent(opId) && activeSessionId == sid
                }
            }
            if (failoverTriedIds.isNotEmpty() && !isInternalReconnect && outage.failure == null) {
                outage.confirm(ConnectionHealth.PATH_UNAVAILABLE)
                alerts.show(ConnectionHealth.SWITCHING, sid, settings) {
                    commands.isCurrent(opId) && activeSessionId == sid
                }
            }
            transitionState(
                VpnConnectionState.STARTING,
                initiator = when {
                    adaptiveAdmission != null -> "adaptive_switch"
                    isInternalReconnect -> "auto_reconnect"
                    else -> "startTunnel"
                },
                opId = opId,
            )
            val adaptiveActive = adaptiveAdmission != null || adaptiveSession.isSessionAdaptive
            val adaptiveState = adaptiveSession.state
            publishState(
                VpnStatusSnapshot(
                    state = VpnConnectionState.STARTING,
                    profileId = profile.id,
                    profileName = profile.name,
                    engineName = initialEngineName,
                    health = when {
                        adaptiveAdmission != null -> ConnectionHealth.SWITCHING
                        isInternalReconnect -> ConnectionHealth.RECONNECTING
                        failoverTriedIds.isNotEmpty() -> ConnectionHealth.SWITCHING
                        else -> ConnectionHealth.CHECKING
                    },
                    failoverActive = settings.autoFailoverEnabled,
                    adaptiveActive = adaptiveActive,
                    adaptivePhase = if (adaptiveAdmission != null) AdaptivePhase.SWITCH else adaptiveState.phase,
                    adaptiveReason = adaptiveState.reason,
                    strategy = adaptiveAdmission?.decision?.candidate?.key?.strategyId ?: adaptiveState.strategy,
                    attemptCount = adaptiveState.attemptCount,
                    nextRetryAtElapsedMs = if (adaptiveAdmission != null) 0L else adaptiveState.nextRetryAtElapsedMs,
                    trafficHeld = false,
                    appliedConfigDigest = liveAppliedConfigDigest(),
                    appliedProfileDigest = liveAppliedProfileDigest(),
                    mtu = effectiveMtu,
                    operationId = opId,
                ),
            )
            promoteToForeground("Подключение: ${profile.name}")
        }
        if (!accepted) return
        val tEngine = SystemClock.elapsedRealtime()
        VpnTiming.mark(opId, TimingStage.SOCKS_PORT_SELECTING)
        val allowUnverifiedFallback = PrimaryNativeFallbackPolicy.allowUnverifiedPrimaryFallback(
            isAdaptiveAdmission = adaptiveAdmission != null,
            origin = origin,
            isSessionAdaptive = adaptiveSession.isSessionAdaptive,
            activeSessionEngine = adaptiveSession.state.activeKey?.engineKind,
        )
        var admittedPlanKey: CandidateKey? = null
        val (plan, socksAuth) = withSocksPort(rollback = {
            stopInternalLocked(keepTun = true, observeNetwork = origin.preservesNetworkObserverOnReplace)
        }) { auth ->
            if (adaptiveAdmission != null) ensureAdaptiveReady(opId, adaptiveAdmission)
            else if (origin.requiresObservedNetworkReady) ensureReady(opId)
            VpnTiming.mark(opId, TimingStage.CONFIG_PREPARING)
            var prepared = if (adaptiveAdmission != null) {
                val (adaptivePlan, verifiedKey) = prepareAdaptiveEngineAndConfig(profile, auth, adaptiveAdmission)
                admittedPlanKey = verifiedKey
                adaptivePlan
            } else {
                prepareEngineAndConfig(
                    profile = profile,
                    auth = auth,
                    settings = settings,
                    isolateControlTargets = false,
                    allowNativeFallback = allowUnverifiedFallback,
                )
            }
            VpnTiming.mark(opId, TimingStage.CONFIG_READY)
            try {
                if (adaptiveAdmission != null) ensureAdaptiveReady(opId, adaptiveAdmission)
                else if (origin.requiresObservedNetworkReady) ensureReady(opId)
                startEngine(if (prepared.nativeHy2) hysteriaEngine else xrayEngine, prepared.config, auth.port, opId)
            } catch (e: Exception) {
                if (!allowUnverifiedFallback) throw e
                if (e is CancellationException || !isHy2 || prepared.nativeHy2 || !isXrayConfigFailure(e)) throw e
                stopInternalLocked(keepTun = true, observeNetwork = origin.preservesNetworkObserverOnReplace)
                VpnTiming.mark(opId, TimingStage.CONFIG_PREPARING)
                prepared = prepareEngineAndConfig(
                    profile = profile,
                    auth = auth,
                    settings = settings.copy(hy2ViaXray = false),
                    isolateControlTargets = false,
                    allowNativeFallback = true,
                ).copy(fallbackReason = e.message)
                VpnTiming.mark(opId, TimingStage.CONFIG_READY)
                if (origin.requiresObservedNetworkReady) ensureReady(opId)
                startEngine(hysteriaEngine, prepared.config, auth.port, opId)
            }
            waitForSocksPort(auth, checkNotNull(activeEngine), timeoutMs = 4_000)
            if (adaptiveAdmission != null) ensureAdaptiveReady(opId, adaptiveAdmission)
            VpnTiming.mark(opId, TimingStage.SOCKS_AUTHENTICATED)
            prepared to auth
        }
        val engineStartMs = SystemClock.elapsedRealtime() - tEngine
        val engine = checkNotNull(activeEngine)
        if (isHy2 && !plan.nativeHy2) VpnTiming.mark(opId, TimingStage.HY2_VIA_XRAY)
        val displayEngineName = if (isHy2 && !plan.nativeHy2) "Xray-core (Hy2)" else engine.name
        val socksPort = socksAuth.port
        activeConfigToRun = plan.config
        activeSocksPort = socksPort
        activeSocksAuth = socksAuth
        activeBootstrapDns = settings.dnsServer
        NullSpaceStorage.saveActiveSocksAuth(applicationContext, socksAuth)

        val yaml = HevConfigGenerator.buildYaml(
            mtu = effectiveMtu,
            socksPort = socksPort,
            ipv6Enabled = settings.ipv6Enabled,
            socksUser = socksAuth.username,
            socksPassword = socksAuth.password,
        )
        val preparedHevSession = HevSession(File(cacheDir, "hev_tunnel.yml"), yaml)
        preparedHevSession.prepare()

        coroutineContext.ensureActive()
        if (!commands.isCurrent(opId)) return

        val tTun = SystemClock.elapsedRealtime()
        val previousTun = tunInterface
        val previousPolicy = tun.activePolicy
        val replacementKind = previousPolicy?.replacementKindTo(policy) ?: TunReplacementKind.NONE
        val effectiveAllowReplacement = allowTunReplacement && adaptiveAdmission == null
        VpnTiming.mark(opId, TimingStage.TUN_ACQUIRING)
        val pfd = tun.acquire(
            request = policy,
            valid = { it.fileDescriptor.valid() },
            hy2ViaXray = settings.hy2ViaXray,
            allowReplacement = effectiveAllowReplacement,
            retireOld = { oldFd, newFd, kind ->
                val newIface = readTunInterfaceName(newFd)
                tunRetirement.retire(oldFd, newIface, kind)
            },
            establish = ::establishTunInterface,
        )
        if (adaptiveAdmission != null) {
            check(pfd === adaptiveAdmission.expectedTun) { "При переключении изменился TUN-интерфейс" }
        }
        VpnTiming.mark(opId, if (pfd === previousTun) TimingStage.TUN_REUSED else TimingStage.TUN_ESTABLISHED)
        val tunEstablishMs = SystemClock.elapsedRealtime() - tTun
        if (previousTun != null && pfd !== previousTun) {
            val lockdownOn = runCatching { isLockdownEnabled }.getOrDefault(false)
            NullSpaceLogger.w(
                applicationContext,
                TAG,
                "Замена TUN-интерфейса",
                mapOf(
                    "sid" to sid,
                    "kind" to replacementKind.name,
                    "lockdown" to lockdownOn,
                    "tunMs" to tunEstablishMs,
                ),
            )
        }
        NullSpaceLogger.i(
            applicationContext,
            TAG,
            "TUN-интерфейс открыт",
            mapOf(
                "sid" to sid,
                "fd" to pfd.fd,
                "mtu" to effectiveMtu,
                "ipv6" to settings.ipv6Enabled,
                "splitMode" to TunPolicy.effectiveMode(settings).name,
            ),
        )

        hevSession = preparedHevSession

        if (adaptiveAdmission != null) ensureAdaptiveReady(opId, adaptiveAdmission)
        val tHev = SystemClock.elapsedRealtime()
        VpnTiming.mark(opId, TimingStage.HEV_STARTING)
        startBridge(alreadyPrepared = true)
        VpnTiming.mark(opId, TimingStage.HEV_RUNNING)
        val hevStartMs = SystemClock.elapsedRealtime() - tHev
        check(nativeCall { engine.isRunning() }) { "Ядро остановилось при запуске HEV" }
        if (adaptiveAdmission != null) ensureAdaptiveReady(opId, adaptiveAdmission)

        val actualEngineKind = plan.actualEngineKind(profile.protocol)
        val activeCandidateKey = if (adaptiveAdmission != null) {
            checkNotNull(admittedPlanKey) { "Отсутствует подтверждённый CandidateKey адаптивного плана" }
        } else {
            val existingKey = adaptiveSession.state.activeKey
            val profileFp = AdaptiveHmac.profileFingerprint(profile)
            if (isInternalReconnect &&
                !origin.resetsExternalSession &&
                adaptiveSession.isSessionAdaptive &&
                existingKey != null &&
                existingKey.fingerprint == profileFp &&
                existingKey.strategyId == StrategyId.BASE
            ) {
                existingKey.copy(engineKind = actualEngineKind)
            } else {
                AdaptiveRuntime.buildActiveCandidateKey(
                    profile = profile,
                    settings = settings,
                    actualEngine = actualEngineKind,
                )
            }
        }
        if (adaptiveAdmission != null) {
            adaptiveSession.markSwitchSucceeded(
                expectedSessionEpoch = adaptiveAdmission.decision.token.sessionEpoch,
                newActiveProfileId = profile.id,
                newActiveKey = activeCandidateKey,
                nowElapsedMs = SystemClock.elapsedRealtime(),
            )
        } else if (origin.resetsExternalSession) {
            if (AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled && settings.adaptiveRecovery) {
                adaptiveSessionSourceFingerprint = AdaptiveHmac.profileFingerprint(profile)
                adaptiveSession.startManualSession(
                    rootProfileId = profile.id,
                    rootGroupId = profile.subscriptionId,
                    activeProfileId = profile.id,
                    activeKey = activeCandidateKey,
                    settings = settings,
                    linkUsable = false,
                    linkValidated = false,
                    linkEpoch = 0L,
                    linkStableAtElapsedMs = 0L,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    initialSelectedProfileId = settings.selectedProfileId ?: profile.id,
                    initialSourceFingerprint = adaptiveSessionSourceFingerprint,
                )
            } else if (adaptiveSession.isSessionAdaptive) {
                adaptiveSessionSourceFingerprint = ""
                adaptiveSession.terminate()
            }
        } else if (isInternalReconnect && adaptiveSession.isSessionAdaptive &&
            adaptiveSession.state.phase == AdaptivePhase.REPAIR
        ) {
            adaptiveSession.markRepairSucceeded(
                expectedSessionEpoch = adaptiveSession.sessionEpoch,
                nowElapsedMs = SystemClock.elapsedRealtime(),
            )
        } else if (AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled && settings.adaptiveRecovery &&
            origin != StartOrigin.INTERNAL_RECOVERY &&
            !isInternalReconnect && !adaptiveSession.isSessionAdaptive
        ) {
            adaptiveSessionSourceFingerprint = AdaptiveHmac.profileFingerprint(profile)
            adaptiveSession.startManualSession(
                rootProfileId = profile.id,
                rootGroupId = profile.subscriptionId,
                activeProfileId = profile.id,
                activeKey = activeCandidateKey,
                settings = settings,
                linkUsable = false,
                linkValidated = false,
                linkEpoch = 0L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = SystemClock.elapsedRealtime(),
                initialSelectedProfileId = settings.selectedProfileId ?: profile.id,
                initialSourceFingerprint = adaptiveSessionSourceFingerprint,
            )
        }
        val recoveryStart = origin == StartOrigin.INTERNAL_RECOVERY || failoverTriedIds.isNotEmpty()
        // Capture repairRevision under networkLock BEFORE registerUnderlyingNetworkCallback and
        // BEFORE entering commands.commit(opId) to maintain strict networkLock -> TunnelCommands lock order (VPN-01).
        val repairRevision = if (recoveryStart) {
            synchronized(networkLock) { recovery.revision.takeIf { recovery.link.ready } }
        } else {
            null
        }
        registerUnderlyingNetworkCallback(keepAdaptiveTracker = adaptiveAdmission != null || adaptiveSession.isSessionAdaptive)

        val totalMs = SystemClock.elapsedRealtime() - connectStartMs
        commands.commit(opId) {
            tun.markConnected(pfd, settings.hy2ViaXray, profile.connectionConfigDigest(settings.hy2ViaXray))
            transitionState(VpnConnectionState.RUNNING, initiator = "startTunnel", opId = opId, durationMs = totalMs)
            if (totalMs > 5_000L) {
                NullSpaceLogger.w(applicationContext, TAG, "Медленное подключение VPN", mapOf("totalMs" to totalMs, "engineReadyMs" to engineStartMs, "tunMs" to tunEstablishMs, "hevMs" to hevStartMs))
            } else {
                NullSpaceLogger.d(applicationContext, TAG, "Тайминги запуска", mapOf("totalMs" to totalMs, "engineReadyMs" to engineStartMs, "tunMs" to tunEstablishMs, "hevMs" to hevStartMs))
            }
            val adaptiveActive = adaptiveSession.isSessionAdaptive
            val adaptiveState = adaptiveSession.state
            val effectiveTrafficHeld = adaptiveActive && adaptiveState.trafficHeld && socksPort == 0
            val effectiveAdaptivePhase = if (socksPort > 0 && adaptiveState.phase == AdaptivePhase.HELD) {
                AdaptivePhase.WATCH
            } else {
                adaptiveState.phase
            }
            publishState(
                VpnStatusSnapshot(
                    state = VpnConnectionState.RUNNING,
                    profileId = profile.id,
                    profileName = profile.name,
                    engineName = displayEngineName,
                    health = if (settings.runsRegularProbes(settings.autoFailoverEnabled, adaptiveActive) || outage.failure != null)
                        ConnectionHealth.CHECKING else ConnectionHealth.UNVERIFIED,
                    networkNotice = plan.notice(),
                    failoverActive = settings.autoFailoverEnabled,
                    adaptiveActive = adaptiveActive,
                    adaptivePhase = effectiveAdaptivePhase,
                    adaptiveReason = adaptiveState.reason,
                    strategy = adaptiveState.strategy,
                    attemptCount = adaptiveState.attemptCount,
                    nextRetryAtElapsedMs = adaptiveState.nextRetryAtElapsedMs,
                    trafficHeld = effectiveTrafficHeld,
                    appliedConfigDigest = tun.configDigest,
                    appliedProfileDigest = tun.profileDigest,
                    mtu = effectiveMtu,
                    socksPort = socksPort,
                    connectedSinceMs = System.currentTimeMillis(),
                    operationId = opId,
                ),
            )
            VpnTiming.mark(opId, TimingStage.RUNNING_PUBLISHED)
            promoteToForeground("${profile.name} • MTU $effectiveMtu")
            startTrafficStatsLoop(profile.name)
            startHealthLoop(sid)
            val qualityEngine = if (plan.nativeHy2) PingEngine.NATIVE_HY2 else PingEngine.XRAY
            startConnectionMonitor(
                profile = profile,
                initial = settings,
                id = opId,
                repairRevision = repairRevision,
                qualityEngine = qualityEngine,
                connectStartMs = connectStartMs,
                actualEngine = actualEngineKind,
                activeCandidateKey = activeCandidateKey,
            )
            NullSpaceLogger.i(applicationContext, TAG, "Туннель активен", mapOf("sid" to sid, "mtu" to effectiveMtu, "engine" to displayEngineName, "totalMs" to totalMs))
        }
        if (commands.isCurrent(opId)) NullSpaceLogger.logHealthSnapshot(applicationContext, "start", sid)
    }

    private fun requestStop(
        initiator: String,
        errorMessage: String? = null,
        startId: Int? = null,
        expected: Long? = null,
        commandId: Long? = null,
    ) = commands.submit(
        startId = startId,
        expected = expected,
        commandId = commandId,
        isStop = true,
        onAccepted = { onStopCommandAccepted(commandId) },
    ) { opId ->
        executeStopOperation(opId, initiator, errorMessage)
    }

    private suspend fun executeStopOperation(
        opId: Long,
        initiator: String,
        errorMessage: String?,
    ) {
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
            NullSpaceLogger.e(
                applicationContext,
                TAG,
                "Не подтверждена остановка VPN",
                mapOf("opId" to opId, "code" to LogSanitizer.classifyFailureCode(err)),
            )
        }
        commands.commitStop(
            id = opId,
            onStopped = {
                transitionState(VpnConnectionState.STOPPED, initiator, opId)
                activeSessionId = null
                budget = RecoveryBudget(SystemClock::elapsedRealtime, maxHeldAttempts = 3)
                publishState(VpnStatusSnapshot(
                    state = VpnConnectionState.STOPPED, errorMessage = failure, operationId = opId,
                ))
            },
            onIdleStopSelf = { latestStartId ->
                if (stopSelfResult(latestStartId)) stopForegroundCompat()
            },
        )
    }

    private suspend fun prepareAdaptiveEngineAndConfig(
        profile: VpnProfile,
        auth: SocksCredentials,
        admission: AdaptiveAdmission<ParcelFileDescriptor>,
    ): Pair<EnginePlan, CandidateKey> {
        val expectedKey = admission.decision.candidate.key
        val effectiveSettings = admission.effectiveSettings
        val effectivePolicy = admission.effectivePolicy.toEffectivePolicy(
            nativeHy2GateEnabled = admission.nativeHy2Allowed,
        )
        val built = AdaptivePlan.build(
            profile = profile,
            settings = effectiveSettings,
            auth = auth,
            strategy = expectedKey.strategyId,
            group = admission.targetGroup,
            nowEpochSec = admission.planNowEpochSec,
            isolateControlTargets = true,
            effectivePolicy = effectivePolicy,
            requireAdaptiveRecovery = true,
            expectedKey = expectedKey,
            validate = { config ->
                xrayConfigured = true
                nativeCall {
                    xrayEngine.registerDialerController({ fd -> protect(fd) }, effectiveSettings.dnsServer)
                    xrayEngine.validateConfig(config)
                }
            },
        )
        val ready = when (built) {
            is AdaptivePlanResult.Ready -> built
            is AdaptivePlanResult.Rejected -> throw ProfileConfigException("Адаптивный план отклонён: ${built.reason}")
        }
        if (ready.engineKind != expectedKey.engineKind || ready.candidateKey != expectedKey) {
            throw ProfileConfigException("Несовпадение ядра или ключа адаптивного плана")
        }
        val plan = ready.toEnginePlan()
        if (plan.nativeHy2) {
            if (xrayConfigured) {
                nativeCall { xrayEngine.registerDialerController(null) }
                xrayConfigured = false
            }
            hysteriaEngine.socksAuth = auth
            NullSpaceLogger.w(
                applicationContext,
                TAG,
                plan.notice(),
                mapOf("reason" to LogSanitizer.classifyFallbackReason(plan.fallbackReason)),
            )
        }
        return plan to ready.candidateKey
    }

    private suspend fun prepareEngineAndConfig(
        profile: VpnProfile,
        auth: SocksCredentials,
        settings: AppSettings,
        isolateControlTargets: Boolean = false,
        allowNativeFallback: Boolean = true,
    ): EnginePlan {
        val plan = planEngine(
            profile = profile,
            settings = settings,
            auth = auth,
            isolateControlTargets = isolateControlTargets,
            allowNativeFallback = allowNativeFallback,
        ) { config ->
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
            NullSpaceLogger.w(
                applicationContext,
                TAG,
                plan.notice(),
                mapOf("reason" to LogSanitizer.classifyFallbackReason(plan.fallbackReason)),
            )
        }
        return plan
    }

    private fun hasResources() = hevSession != null || activeEngine != null || tunInterface != null || xrayConfigured

    private fun hasRunningSession(): Boolean =
        currentState == VpnConnectionState.RUNNING &&
            currentSnapshot.socksPort > 0 &&
            !currentSnapshot.trafficHeld &&
            activeEngine != null &&
            hevSession != null &&
            tunInterface?.fileDescriptor?.valid() == true

    private suspend fun startEngine(engine: ProxyCoreEngine, cfg: String, port: Int, id: Long) {
        check(activeEngine == null) { "Не подтверждена остановка предыдущего ядра" }
        // Even a partially completed start must be accounted for during rollback.
        activeEngine = engine
        val launch = Any()
        engineLaunch = launch
        if (engine === hysteriaEngine) {
            hysteriaEngine.onUnexpectedExit = { _ ->
                // Never wait for stateMutex on the child's own mutex. A failed
                // start belongs to the connect/reload error handler.
                serviceScope.launch {
                    stateMutex.withLock {
                        if (engineLaunch === launch && activeEngine === engine &&
                            currentState == VpnConnectionState.RUNNING && currentSnapshot.state == VpnConnectionState.RUNNING
                        ) {
                            signalLocalFailure(id)
                        }
                    }
                }
            }
        }
        VpnTiming.mark(id, if (engine === xrayEngine) TimingStage.XRAY_STARTING else TimingStage.HY2_STARTING)
        if (engine === xrayEngine) {
            nativeCall { engine.start(cfg, port).getOrThrow() }
        } else {
            engine.start(cfg, port).getOrThrow()
        }
        VpnTiming.mark(id, TimingStage.CORE_START_RETURNED)
    }

    private suspend fun startBridge(alreadyPrepared: Boolean = false) {
        val pfd = checkNotNull(tunInterface) { "Отсутствует TUN" }
        check(pfd.fileDescriptor.valid()) { "Дескриптор TUN закрыт" }
        val session = checkNotNull(hevSession) { "Отсутствуют параметры HEV" }
        if (!alreadyPrepared) session.prepare()
        nativeCall { session.start(pfd.fd) }
        synchronized(networkLock) { bridgeGeneration++ }
    }

    private fun readTunInterfaceName(pfd: ParcelFileDescriptor): String? = runCatching {
        if (!pfd.fileDescriptor.valid()) return@runCatching null
        com.mirage.vpn.data.StandCheckContract.parseTunInterfaceFromFdInfo(
            File("/proc/self/fdinfo/${pfd.fd}").readText(),
        ).ifBlank { null }
    }.getOrNull()

    private suspend fun stopInternalLocked(keepTun: Boolean = false, observeNetwork: Boolean = false) {
        statsJob?.cancel()
        statsJob = null
        healthJob?.cancel()
        healthJob = null
        recoveryOwner.release()
        activeAdaptiveRuntime?.closeOwner()
        activeAdaptiveRuntime = null
        monitorJob?.cancel()
        monitorJob = null
        heldSearchJob?.cancel()
        heldSearchJob = null
        stallSignal = null
        var failure: Throwable? = null
        suspend fun cleanup(action: suspend () -> Unit) {
            try {
                action()
            } catch (err: Throwable) {
                failure?.addSuppressed(err) ?: run { failure = err }
            }
        }

        if (!observeNetwork) cleanup { unregisterUnderlyingNetworkCallback() }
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
        if (!keepTun) {
            cleanup { tunRetirement.closeAllNow() }
            cleanup { tun.close() }
        }
        activeConfigToRun = null
        activeSocksPort = 0
        activeSocksAuth = null
        hysteriaEngine.socksAuth = null
        cleanup { NullSpaceStorage.saveActiveSocksAuth(applicationContext, null) }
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
        policy.applyTo(
            target = object : TunBuilderTarget {
                override fun setSession(session: String) {
                    builder.setSession(session)
                }

                override fun setMtu(mtu: Int) {
                    builder.setMtu(mtu)
                }

                override fun setMetered(isMetered: Boolean) {
                    builder.setMetered(isMetered)
                }

                override fun setUnderlyingNetworks(networks: Array<Network>?) {
                    builder.setUnderlyingNetworks(networks)
                }

                override fun addAddress(address: String, prefixLength: Int) {
                    builder.addAddress(address, prefixLength)
                }

                override fun addRoute(address: String, prefixLength: Int) {
                    builder.addRoute(address, prefixLength)
                }

                override fun addDnsServer(address: String) {
                    builder.addDnsServer(address)
                }

                override fun addAllowedApplication(packageName: String) {
                    builder.addAllowedApplication(packageName)
                }

                override fun addDisallowedApplication(packageName: String) {
                    builder.addDisallowedApplication(packageName)
                }

                override fun allowFamily(family: Int) {
                    builder.allowFamily(family)
                }
            },
            selfPackageName = packageName,
            ownUid = Process.myUid(),
            resolveUid = { pkg -> packageManager.getPackageUid(pkg, 0) },
        )
        val established = checkNotNull(builder.establish()) { "Android не разрешил создать VPN-интерфейс" }
        tunEstablishCount++
        return established
    }

    private fun startTrafficStatsLoop(profileName: String) {
        partialDetector.reset()
        lastDiagnosticState = ConnectionDiagnosticState.UNKNOWN
        statsJob?.cancel()
        trafficEvidence = null
        val id = currentSnapshot.operationId
        statsJob = serviceScope.launch {
            val telemetry = TrafficTelemetry()
            var activity: HevTrafficActivity? = null
            val stallWindow = StallTrafficWindow(STALL_CHECK_INTERVAL_MS)
            val uid = Process.myUid()
            var lastPublished: TrafficStatsSnapshot? = null
            var lastObserver: Long? = null
            var publishedGeneration = -1L
            val notificationUpdates = TrafficNotificationUpdates()
            val nm = getSystemService(NotificationManager::class.java)
            var lastSampleIdle = false
            var lastInteractiveState = screenInteractive
            var lastStatsBridgeGen = bridgeGeneration

            while (isActive && currentState == VpnConnectionState.RUNNING) {
                val preObserver = trafficObservation.tokenAt(SystemClock.elapsedRealtimeNanos())
                if (preObserver == null) {
                    NullSpaceLogger.setUiLogBroadcastEnabled(false)
                }
                if (lastInteractiveState != screenInteractive || lastStatsBridgeGen != bridgeGeneration) {
                    lastSampleIdle = false
                    lastInteractiveState = screenInteractive
                    lastStatsBridgeGen = bridgeGeneration
                }
                val stepMs = statsPollIntervalMs(
                    observing = preObserver != null,
                    interactive = screenInteractive,
                    dozing = deviceIdle,
                    adaptiveMonitorActive = adaptiveMonitorOperation == id,
                    idle = lastSampleIdle,
                )
                withTimeoutOrNull(stepMs) { statsWake.receive() }
                if (!isActive || currentState != VpnConnectionState.RUNNING) break
                // A restart owns stateMutex, so a stopped bridge here is unexpected.
                if (!stateMutex.tryLock()) continue
                val sample = try {
                    if (!commands.isCurrent(id)) break
                    if (!HevTunnelBridge.isRunning()) {
                        signalLocalFailure(id)
                        continue
                    }
                    VpnObservability.activeOrNull()?.recordCounter(VpnMetricCounter.HEV_POLLS)
                    val revision = synchronized(networkLock) { recovery.revision.takeIf { recovery.link.ready } }
                    val raw = runCatching { HevTunnelBridge.stats() }.getOrNull()
                    val stableRevision = synchronized(networkLock) {
                        revision?.takeIf { it == recovery.revision && recovery.link.ready }
                    }
                    val sample = HevTrafficSample(
                        SystemClock.elapsedRealtime(), bridgeGeneration, stableRevision, TrafficCounters.fromHev(raw),
                    )
                    if (adaptiveMonitorOperation == id) {
                        val tracker = activity ?: HevTrafficActivity().also { activity = it }
                        trafficEvidence = tracker.record(sample)
                    } else if (activity != null) {
                        activity = null
                        trafficEvidence = null
                    }
                    val stalled = stallWindow.record(sample) {
                        val tx = TrafficStats.getUidTxBytes(uid)
                        val rx = TrafficStats.getUidRxBytes(uid)
                        if (tx >= 0 && rx >= 0) TrafficCounters(tx, rx) else null
                    }
                    synchronized(networkLock) {
                        if (sample.networkRevision == recovery.revision && recovery.link.ready) {
                            commands.commit(id) {
                                partialDetector.observeHev(sample, stallWindow.completedTunDelta)
                                if (!partialDetector.isPartial && lastDiagnosticState == ConnectionDiagnosticState.PARTIAL) {
                                    lastDiagnosticState = ConnectionDiagnosticState.UNKNOWN
                                    publishState(currentSnapshot)
                                }
                                if (stalled) {
                                    stallSignal = sample
                                    monitorWake.trySend(Unit)
                                }
                            }
                        }
                    }
                    sample
                } finally {
                    stateMutex.unlock()
                }

                val stats = telemetry.record(sample) ?: continue
                val idle = stats.txBytesPerSec == 0L && stats.rxBytesPerSec == 0L
                lastSampleIdle = idle
                if (!commands.isCurrent(id)) break
                if (sample.bridgeGeneration != bridgeGeneration || currentSnapshot.state != VpnConnectionState.RUNNING) continue
                val observer = trafficObservation.tokenAt(SystemClock.elapsedRealtimeNanos())
                if (observer != null && (!idle || stats != lastPublished ||
                        observer != lastObserver || sample.bridgeGeneration != publishedGeneration)
                ) {
                    VpnIpc.notifyTrafficStats(applicationContext, stats, id)
                    lastPublished = stats
                    lastObserver = observer
                    publishedGeneration = sample.bridgeGeneration
                }
                if (nm != null) {
                    val text = notificationUpdates.next(
                        nowMs = sample.atMs,
                        observing = observer != null,
                        dozing = deviceIdle,
                        idle = idle,
                        interactive = screenInteractive,
                        staticText = { profileName },
                    ) {
                        val tx = TrafficStatsFormatter.formatRate(stats.txBytesPerSec)
                        val rx = TrafficStatsFormatter.formatRate(stats.rxBytesPerSec)
                        "$profileName • ↓ $rx ↑ $tx"
                    }
                    if (text != null) runCatching { nm.notify(NOTIFICATION_ID, buildNotification(text)) }
                }
            }
        }
    }

    private fun startHealthLoop(sessionId: String) {
        healthJob?.cancel()
        if (!BuildConfig.DEBUG) return
        healthJob = serviceScope.launch {
            while (isActive && currentState == VpnConnectionState.RUNNING) {
                delay(HEALTH_LOG_INTERVAL_MS)
                if (!isActive || currentState != VpnConnectionState.RUNNING) break
                if (deviceIdle || !screenInteractive) continue
                NullSpaceLogger.logHealthSnapshot(applicationContext, "periodic", sessionId)
            }
        }
    }

    // Called under the command generation lock. One notification is updated in place without Binder I/O under lock.
    private fun confirmLoss(cause: ConnectionHealth, settings: AppSettings, opId: Long? = null) {
        val changed = outage.confirm(cause)
        val health = outage.failure ?: return
        val rechecked = currentSnapshot.health == ConnectionHealth.CHECKING
        if (currentSnapshot.health != health) publishState(currentSnapshot.copy(health = health))
        if (changed || rechecked) {
            val sid = activeSessionId
            val expectedOpId = opId ?: currentSnapshot.operationId
            alerts.show(health, sid, settings) {
                (expectedOpId <= 0L || commands.isCurrent(expectedOpId)) && activeSessionId == sid
            }
            NullSpaceLogger.w(applicationContext, TAG, health.title)
        }
    }

    private fun newHeldRecovery(failedLink: String?) = HeldTunRecovery(
        failedValidatedNetwork = failedLink,
        maxAttemptsPerNetwork = 3,
        allowRetryOnNewNetwork = true,
        nowMs = SystemClock::elapsedRealtime,
    )

    // A failed internal start must not remove an established VPN route. Only an
    // explicit STOP (or Android revocation) releases this descriptor.
    private fun holdOrStop(
        id: Long,
        message: String,
        profileId: String? = currentSnapshot.profileId,
        exhausted: Boolean = false,
        recovery: HeldTunRecovery?,
        adaptiveFailedKey: CandidateKey? = null,
        heldReason: HeldReason? = null,
    ) {
        commands.submit(expected = id, onAccepted = ::cancelReloads) { op ->
            stateMutex.withLock {
                if (!commands.isCurrent(op)) return@withLock
                val adaptiveActive = AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled && adaptiveSession.isSessionAdaptive
                if (tunInterface?.fileDescriptor?.valid() != true) {
                    if (adaptiveActive) {
                        if (adaptiveFailedKey != null) {
                            adaptiveSession.markSwitchFailed(
                                expectedSessionEpoch = adaptiveSession.sessionEpoch,
                                tunAlive = false,
                                cleanupConfirmed = true,
                                failedKey = adaptiveFailedKey,
                                nowElapsedMs = SystemClock.elapsedRealtime(),
                            )
                        } else {
                            adaptiveSession.markRepairHeld(
                                expectedSessionEpoch = adaptiveSession.sessionEpoch,
                                reason = heldReason ?: HeldReason.REPAIR_HOLD,
                                tunAlive = false,
                                cleanupConfirmed = true,
                            )
                        }
                    }
                    requestStop("connect_error", message, expected = op)
                    return@withLock
                }
                val stopped = runCatching {
                    deadline(DISCONNECT_TIMEOUT_MS) { stopInternalLocked(keepTun = true) }
                }.isSuccess
                coroutineContext.ensureActive()
                val settings = NullSpaceStorage.readSettings(applicationContext)
                val effectiveHeldReason = when {
                    !adaptiveActive -> null
                    !stopped -> HeldReason.CLEANUP_UNCONFIRMED
                    heldReason != null -> heldReason
                    adaptiveFailedKey != null -> HeldReason.SWITCH_FAILED
                    else -> HeldReason.REPAIR_HOLD
                }
                if (adaptiveActive && effectiveHeldReason != null) {
                    if (adaptiveFailedKey != null) {
                        adaptiveSession.markSwitchFailed(
                            expectedSessionEpoch = adaptiveSession.sessionEpoch,
                            tunAlive = true,
                            cleanupConfirmed = stopped,
                            failedKey = adaptiveFailedKey,
                            nowElapsedMs = SystemClock.elapsedRealtime(),
                        )
                    } else {
                        adaptiveSession.markRepairHeld(
                            expectedSessionEpoch = adaptiveSession.sessionEpoch,
                            reason = effectiveHeldReason,
                            tunAlive = true,
                            cleanupConfirmed = stopped,
                        )
                    }
                    VpnTiming.mark(op, TimingStage.ADAPTIVE_HELD, this.recovery.revision)
                }
                val adaptiveTrafficHeld = adaptiveActive && stopped &&
                    effectiveHeldReason != null && effectiveHeldReason != HeldReason.CLEANUP_UNCONFIRMED
                commands.commit(op) {
                    transitionState(VpnConnectionState.RUNNING, "blocked", op)
                    val health = if (settings.autoFailoverEnabled && exhausted) ConnectionHealth.EXHAUSTED else ConnectionHealth.LOCAL_ERROR
                    val adaptiveState = adaptiveSession.state
                    publishState(currentSnapshot.copy(
                        state = VpnConnectionState.RUNNING, health = health, operationId = op,
                        failoverActive = settings.autoFailoverEnabled,
                        adaptiveActive = adaptiveActive,
                        adaptivePhase = if (adaptiveActive) adaptiveState.phase else AdaptivePhase.OFF,
                        adaptiveReason = if (adaptiveActive) adaptiveState.reason else AdaptiveReason.NONE,
                        strategy = if (adaptiveActive) adaptiveState.strategy else StrategyId.BASE,
                        attemptCount = if (adaptiveActive) adaptiveState.attemptCount else 0,
                        nextRetryAtElapsedMs = if (adaptiveActive) adaptiveState.nextRetryAtElapsedMs else 0L,
                        trafficHeld = if (adaptiveActive) adaptiveTrafficHeld else false,
                        appliedConfigDigest = liveAppliedConfigDigest(),
                        appliedProfileDigest = liveAppliedProfileDigest(),
                        mtu = tun.mtu ?: currentSnapshot.mtu,
                        profileId = profileId, socksPort = 0, errorMessage = "Трафик заблокирован. $message",
                    ))
                    outage.confirm(health)
                    val sid = activeSessionId
                    alerts.show(health, sid, settings) {
                        commands.isCurrent(op) && activeSessionId == sid
                    }
                    promoteToForeground("Трафик заблокирован • Переподключите VPN")
                }
                if (adaptiveActive) {
                    // Card 08c / spec 5.1, 7.2, 8.2: never mix legacy HeldTunRecovery with adaptive HeldSearch.
                    // Start HeldSearch only when TUN is valid, cleanup is confirmed, and HeldReason allows search.
                    if (stopped && effectiveHeldReason?.allowsHeldSearch == true && commands.isCurrent(op)) {
                        runCatching {
                            registerUnderlyingNetworkCallback(keepAdaptiveTracker = false)
                        }.onFailure { error ->
                            NullSpaceLogger.w(applicationContext, TAG, "Не удалось наблюдать сеть в режиме удержания", mapOf("code" to LogSanitizer.classifyFailureCode(error)))
                        }
                        val started = commands.commit(op) {
                            startHeldSearch(op, settings.selectedProfileId)
                        }
                        if (!started) {
                            unregisterUnderlyingNetworkCallback()
                        }
                    }
                } else if (stopped && recovery != null && !exhausted && profileId != null && commands.isCurrent(op)) {
                    if (!commands.commit(op) { activeHeldTunRecovery = recovery }) return@withLock
                    // Only observe the physical link. There is no live bridge to hot-reload.
                    runCatching {
                        registerUnderlyingNetworkCallback { network, validated ->
                            commands.commit(op) {
                                heldRetryJob?.cancel()
                                val key = network?.toString()
                                val wait = recovery.retryDelayMs(key, validated) ?: return@commit
                                val owner = this@CoreVpnService.recovery
                                val revision = owner.revision
                                heldRetryJob = serviceScope.launch {
                                    delay(wait)
                                    synchronized(networkLock) {
                                        if (!isActive || owner !== this@CoreVpnService.recovery ||
                                            owner.revision != revision || !owner.link.ready || owner.link.id != key
                                        ) return@synchronized
                                        commands.commit(op) retry@{
                                            if (activeHeldTunRecovery !== recovery || !budget.canClaimHeld(key)) return@retry
                                            if (!recovery.claim(key, true)) return@retry
                                            budget.claimHeld(key)
                                            requestStart(profileId, expected = op, failoverTriedIds = outage.tried,
                                                isInternalReconnect = true, retryFromHeldTun = true, automatic = true)
                                        }
                                    }
                                }
                            }
                        }
                    }.onFailure { error ->
                        NullSpaceLogger.w(applicationContext, TAG, "Не удалось дождаться возврата сети", mapOf("code" to LogSanitizer.classifyFailureCode(error)))
                    }
                }
            }
        }
    }

    private fun localFault(checkSocks: Boolean): Fault? {
        val engine = activeEngine
        val auth = activeSocksAuth
        return RecoveryCoordinator.inspectLocal(
            tun = tunInterface?.fileDescriptor?.valid() == true,
            nativeHy2 = engine === hysteriaEngine,
            hev = HevTunnelBridge.isRunning(),
            checkSocks = checkSocks,
            running = { engine?.isRunning() == true },
        ) { authenticate ->
            auth != null && auth.port == activeSocksPort &&
                (!authenticate || runCatching { Socks5Client.checkReady(auth) }.isSuccess)
        }
    }

    private suspend fun isBridgeAliveOutsideLock(): Boolean = try {
        withTunnelDeadline(DISCONNECT_TIMEOUT_MS, ::resetStalledVpnProcess) {
            nativeCall {
                val tunValid = runCatching { tunInterface?.fileDescriptor?.valid() == true }.getOrDefault(false)
                tunValid && HevTunnelBridge.isRunning()
            }
        } == true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private suspend fun probeTunnel(
        id: Long,
        onAttempt: ((ProbeDestination, ProbeAttemptEvent) -> Unit)?,
        onOutcome: ((com.mirage.vpn.core.ProbeAttemptOutcome) -> Unit)? = null,
        onBridgeLostAfterSuccess: (() -> Unit)? = null,
    ): com.mirage.vpn.core.ProbeRoundResult {
        // A successful HTTP exchange bypasses HEV. Verify local resources independently before and after 204.
        val startedMs = SystemClock.elapsedRealtime()
        return executeTunnelProbeRound(
            startedElapsedMs = startedMs,
            nowElapsedMs = SystemClock::elapsedRealtime,
            prepareAuth = {
                stateMutex.withLock {
                    if (!commands.isCurrent(id)) throw CancellationException()
                    val alive = try {
                        withTunnelDeadline(DISCONNECT_TIMEOUT_MS, ::resetStalledVpnProcess) {
                            nativeCall { localFault(checkSocks = false) == null }
                        } == true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    if (!alive) null else activeSocksAuth
                }
            },
            runProbe = { auth ->
                LatencyTester.probeRound(
                    creds = auth,
                    timeoutMs = POST_RELOAD_VERIFY_TIMEOUT_MS,
                    nowElapsedMs = SystemClock::elapsedRealtime,
                    onAttempt = onAttempt,
                    onOutcome = onOutcome,
                )
            },
            checkBridgeAfterSuccess = {
                if (!commands.isCurrent(id)) throw CancellationException()
                isBridgeAliveOutsideLock()
            },
            onOutcome = onOutcome,
            onBridgeLostAfterSuccess = onBridgeLostAfterSuccess,
        )
    }

    // One consumer owns diagnosis and repair. Only a cancellable probe (never a teardown)
    // is interrupted by a link callback. No delay or external request owns stateMutex.
    private fun startConnectionMonitor(
        profile: VpnProfile,
        initial: AppSettings,
        id: Long,
        repairRevision: Long?,
        qualityEngine: PingEngine,
        connectStartMs: Long,
        actualEngine: EngineKind,
        activeCandidateKey: CandidateKey,
    ) {
        val profileId = profile.id
        val adaptiveSessionActive = AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled && adaptiveSession.isSessionAdaptive
        // Card 08c / spec 5.1: stop HeldSearch (and any previous monitor) before starting the live monitor.
        activeAdaptiveRuntime?.closeOwner()
        activeAdaptiveRuntime = null
        heldSearchJob?.cancel()
        heldSearchJob = null
        monitorJob?.cancel()
        val expectedSessionEpoch = if (adaptiveSessionActive) adaptiveSession.sessionEpoch else null
        recoveryOwner.claim(
            kind = RecoveryOwnerKind.MONITOR,
            operationId = id,
            transferAdaptiveEpoch = adaptiveSessionActive,
            expectedSessionEpoch = expectedSessionEpoch,
            canClaim = { !adaptiveSessionActive || adaptiveSession.isSessionAdaptive },
        ) { claimedOwnerEpoch ->
        serviceScope.launch {
            val monitor = ConnectionMonitor()
            var quality = if (initial.qualityDiagnosticsEnabled) ConnectionQualityObserver(connectStartMs) else null
            repairRevision?.let { quality?.verifyRepair(it) }
            val initialDelayGate = MonitorInitialDelayGate(SystemClock.elapsedRealtime() + POST_RELOAD_VERIFY_DELAY_MS)
            var wait = POST_RELOAD_VERIFY_DELAY_MS
            var attempted = false
            var stall = false
            var verify = outage.failure != null
            var revision = -1L
            var socksSuccessRecorded = false
            var roundSequence = 0L
            var lastVerifiedProbeStart: Long? = null
            var lastKnownSettings = initial
            var lastMode: MonitorRoundMode? = null
            var lastEpoch = -1L
            var lastAdaptive = initial.adaptiveMonitoring
            var lastInterval = initial.checkIntervalSec
            var seenDozeExits = dozeExits
            var seenScreenOns = screenOnCount
            var consecutiveOutageRounds = 0
            var lastOutageProbeStart: Long? = null
            val powerManager = getSystemService(PowerManager::class.java)
            val activeKey = if (adaptiveSessionActive) {
                check(activeCandidateKey.engineKind == actualEngine) {
                    "Несовпадение actualEngine и activeCandidateKey в мониторе"
                }
                activeCandidateKey
            } else {
                null
            }
            val stableTracker = StableConfirmationTracker()
            var latestAdaptiveTicket: RecoveryCoordinator.Ticket? = null
            var latestAdaptiveLinkSnapshot: AdaptiveLinkSnapshot = AdaptiveLinkSnapshot()
            var latestAdaptiveLinkEligibility: AdaptiveLinkEligibility =
                AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
            val adaptiveRuntime = if (adaptiveSessionActive) {
                createAdaptiveRuntime(
                    id = id,
                    activeProfileId = profile.id,
                    activeProfile = profile,
                    activeKey = activeKey,
                    sourceFingerprint = AdaptiveHmac.profileFingerprint(profile),
                    currentSelectedAtPlan = { adaptiveSession.expectedSelectedProfileId ?: initial.selectedProfileId },
                    sessionEpoch = adaptiveSession.sessionEpoch,
                    ownerEpoch = claimedOwnerEpoch,
                    scope = this,
                    fromHeld = false,
                    currentTicket = { latestAdaptiveTicket },
                    currentLinkSnapshot = { latestAdaptiveLinkSnapshot },
                    currentLinkEligibility = { latestAdaptiveLinkEligibility },
                ).also { activeAdaptiveRuntime = it }
            } else {
                null
            }
            try {
            while (isActive && commands.isCurrent(id)) {
                val effectiveWait = adaptiveRuntime?.nextWaitMs(SystemClock.elapsedRealtime(), wait) ?: wait
                if (effectiveWait == Long.MAX_VALUE) monitorWake.receive()
                else if (effectiveWait > 0) withTimeoutOrNull(effectiveWait) { monitorWake.receive() }
                ensureActive()
                val (ticket, peekTicket) = synchronized(networkLock) {
                    if (!commands.isCurrent(id)) return@launch
                    if (revision != recovery.revision) {
                        revision = recovery.revision
                        socksSuccessRecorded = false
                        monitor.reset()
                        stableTracker.onFailure()
                        stall = false
                        lastVerifiedProbeStart = null
                        consecutiveOutageRounds = 0
                        lastOutageProbeStart = null
                    }
                    val (taken, nextWait) = initialDelayGate.resolveWakeLocked(recovery, SystemClock.elapsedRealtime())
                    wait = nextWait
                    if (taken != null) {
                        taken to taken
                    } else {
                        null to recovery.peek()
                    }
                }
                if (!commands.isCurrent(id)) break
                if (ticket == null && adaptiveRuntime == null) continue
                val settingsResult = runCatching { readSettingsCached() }
                    .onFailure { err ->
                        NullSpaceLogger.w(
                            applicationContext,
                            "Monitor",
                            "Не удалось прочитать настройки монитора, сохранены предыдущие",
                            mapOf("code" to LogSanitizer.classifyFailureCode(err)),
                        )
                    }
                val settingsReadOk = settingsResult.isSuccess
                val settings = settingsResult.getOrElse { lastKnownSettings }
                if (settingsReadOk) {
                    lastKnownSettings = settings
                }
                if (adaptiveRuntime != null && settingsReadOk) {
                    val nowSync = SystemClock.elapsedRealtime()
                    val tracker = adaptiveLinkTracker
                    val linkSnapshot = tracker?.snapshot() ?: AdaptiveLinkSnapshot()
                    val linkEligibility = tracker?.evaluateLiveEligibility(observedPhysicalNetwork, peekTicket)
                        ?: AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
                    latestAdaptiveTicket = peekTicket
                    latestAdaptiveLinkSnapshot = linkSnapshot
                    latestAdaptiveLinkEligibility = linkEligibility
                    val powerSave = powerManager?.isPowerSaveMode == true || powerManager?.isInteractive == false
                    val libStamp = runCatching { NullSpaceStorage.readLibraryStamp(applicationContext) }.getOrNull()
                    adaptiveRuntime.syncEnvironment(
                        AdaptiveEnvironmentSnapshot(
                            settings = settings,
                            linkEligibility = linkEligibility,
                            linkSnapshot = linkSnapshot,
                            dozing = deviceIdle,
                            screenOffOrPowerSave = powerSave,
                            libraryStamp = libStamp,
                        ),
                        nowSync,
                    )
                    adaptiveRuntime.drainEvents(nowSync)
                }
                if (ticket == null) continue
                if (!settingsReadOk && adaptiveRuntime != null && !ticket.local && ticket.present) {
                    // Do not accidentally turn a guarded round into an unguarded one.
                    wait = 3_000L
                    continue
                }
                quality = if (settingsReadOk && settings.qualityDiagnosticsEnabled) quality ?: ConnectionQualityObserver() else null
                val mode = MonitorRoundAdmission.planRound(
                    settings, settingsReadOk && adaptiveRuntime != null && adaptiveSession.isSearchAuthorized,
                    adaptiveSession.state, ticket, currentSnapshot.socksPort,
                )
                if (mode != lastMode || latestAdaptiveLinkSnapshot.linkEpoch != lastEpoch) {
                    monitor.reset()
                    stableTracker.onFailure()
                    lastVerifiedProbeStart = null
                    lastMode = mode
                    lastEpoch = latestAdaptiveLinkSnapshot.linkEpoch
                }
                if (BuildConfig.DEBUG) VpnTiming.monitor(currentSnapshot, mode)
                val regular = MonitorRoundAdmission.shouldRunRegularProbes(
                    settings = settings,
                    initialAutoFailoverEnabled = initial.autoFailoverEnabled,
                    startedAsAdaptive = adaptiveSessionActive,
                    adaptiveSearchAuthorized = mode == MonitorRoundMode.ADAPTIVE,
                )
                commands.commit(id) {
                    adaptiveMonitorOperation = id.takeIf { settings.adaptiveMonitoring && regular }
                    alerts.syncSettings(settings)
                }
                if (lastAdaptive != settings.adaptiveMonitoring || lastInterval != settings.checkIntervalSec) {
                    lastVerifiedProbeStart = null
                    lastAdaptive = settings.adaptiveMonitoring
                    lastInterval = settings.checkIntervalSec
                }
                val pendingAdaptiveLocalRepair = adaptiveRuntime?.consumePendingLocalRepair() == true
                if (ticket.local || pendingAdaptiveLocalRepair) {
                    if (adaptiveSessionActive) stableTracker.onFailure()
                    quality?.resetLatency()
                    lastVerifiedProbeStart = null
                    if (ticket.local) {
                        adaptiveRuntime?.onLocalFault(cleanupConfirmed = true, nowMs = SystemClock.elapsedRealtime())
                    }
                    val repairHint = if (ticket.local) null else Fault.SOCKS
                    val repairResult = repair(id, ticket, repairHint, settings)
                    when (repairResult) {
                        RepairResult.LOCAL_READY -> {
                            quality?.verifyRepair(ticket.revision)
                            adaptiveRuntime?.onRepairFinished(repaired = true, nowMs = SystemClock.elapsedRealtime())
                            socksSuccessRecorded = false
                            monitor.reset()
                            if (adaptiveSessionActive) stableTracker.onFailure()
                            verify = true
                            stall = false
                            initialDelayGate.arm(SystemClock.elapsedRealtime() + POST_RELOAD_VERIFY_DELAY_MS)
                        }
                        RepairResult.NONE -> {
                            adaptiveRuntime?.onRepairFinished(repaired = false, nowMs = SystemClock.elapsedRealtime())
                        }
                        RepairResult.PROFILE_REQUESTED, RepairResult.HELD -> Unit
                    }
                    wait = POST_RELOAD_VERIFY_DELAY_MS
                    continue
                }
                if (!ticket.present) {
                    synchronized(networkLock) {
                        if (recovery.valid(ticket)) commands.commit(id) {
                            if (regular) confirmLoss(ConnectionHealth.OFFLINE, settings, opId = id)
                            else publishPausedProbeHealth(physicalNetworkPresent = false)
                        }
                    }
                    wait = Long.MAX_VALUE
                    continue
                }
                if (adaptiveRuntime != null && (mode == MonitorRoundMode.WAIT || adaptiveRuntime.isSearchInFlight())) {
                    wait = adaptiveRuntime.nextWaitMs(SystemClock.elapsedRealtime(), Long.MAX_VALUE)
                    continue
                }
                val passiveWarning = synchronized(networkLock) {
                    val signal = stallSignal
                    if (signal?.networkRevision == ticket.revision && signal.bridgeGeneration == bridgeGeneration) {
                        stall = true
                        stallSignal = null
                        quality?.observeStall(ticket.revision, signal.atMs)
                    } else null
                }
                passiveWarning?.let { logQualityWarning(id, ticket.revision, it) }
                if (!regular && !stall && !verify && !ticket.roaming && outage.tried.isEmpty()) {
                    synchronized(networkLock) {
                        if (recovery.valid(ticket)) commands.commit(id) {
                            publishPausedProbeHealth(physicalNetworkPresent = true)
                        }
                    }
                    monitor.reset()
                    lastVerifiedProbeStart = null
                    wait = Long.MAX_VALUE
                    continue
                }

                val started = SystemClock.elapsedRealtime()
                val interval = settings.checkIntervalSec * 1000L
                val currentDozeExits = dozeExits
                val leftDoze = seenDozeExits != currentDozeExits
                seenDozeExits = currentDozeExits
                val currentScreenOns = screenOnCount
                val wokeScreenOn = seenScreenOns != currentScreenOns
                seenScreenOns = currentScreenOns
                val urgentScreenOn = wokeScreenOn && shouldTreatScreenOnAsUrgent(
                    hasOutage = outage.failure != null,
                    elapsedSinceVerifiedProbeMs = lastVerifiedProbeStart?.let { started - it },
                    baseIntervalMs = interval,
                )
                val urgent = ticket.roaming || stall || verify || leftDoze || urgentScreenOn
                if (urgent) {
                    consecutiveOutageRounds = 0
                    lastOutageProbeStart = null
                }
                val power = when {
                    deviceIdle || powerManager?.isDeviceIdleMode == true -> MonitorPowerState.DOZE
                    !screenInteractive || powerManager?.isInteractive == false -> MonitorPowerState.SCREEN_OFF
                    else -> MonitorPowerState.INTERACTIVE
                }
                if (outage.failure != null && !urgent && regular) {
                    val lastOutage = lastOutageProbeStart
                    if (lastOutage != null && consecutiveOutageRounds > 0) {
                        val backoffMs = outageRetryBackoffMs(interval, consecutiveOutageRounds, power)
                        val remaining = backoffMs - (started - lastOutage)
                        if (remaining > 0L) {
                            wait = remaining
                            continue
                        }
                    }
                } else if ((settings.adaptiveMonitoring || power == MonitorPowerState.DOZE) && regular) {
                    val postpone = adaptiveProbeDelayMs(
                        interval, lastVerifiedProbeStart?.let { started - it },
                        urgent = urgent,
                        power = power,
                        bidirectionalTraffic = trafficEvidence?.isBidirectional(started, ticket.revision, bridgeGeneration) == true,
                    )
                    if (postpone > 0) {
                        wait = postpone
                        continue
                    }
                }
                lastVerifiedProbeStart = null
                val roundId = ++roundSequence
                val liveLinkEpochAtStart = adaptiveLinkTracker?.snapshot()?.linkEpoch ?: latestAdaptiveLinkSnapshot.linkEpoch
                if (mode != MonitorRoundMode.REGULAR && liveLinkEpochAtStart != latestAdaptiveLinkSnapshot.linkEpoch) {
                    wait = 0L
                    continue
                }
                val roundContext = synchronized(networkLock) {
                    MonitorRoundContext(
                        opId = id,
                        ticket = ticket,
                        coordinatorIdentity = CoordinatorIdentity(recovery),
                        bridgeGeneration = bridgeGeneration,
                        sessionEpoch = adaptiveSession.sessionEpoch,
                        ownerEpoch = claimedOwnerEpoch,
                        linkEpoch = liveLinkEpochAtStart,
                        policyDigest = adaptiveSession.policy?.effectiveSettingsDigest,
                        adaptiveActive = mode == MonitorRoundMode.ADAPTIVE,
                        healthOnly = mode == MonitorRoundMode.HEALTH_ONLY,
                        roundId = roundId,
                    )
                }
                val evidenceCollector = com.mirage.vpn.vpn.adaptive.RoundEvidenceCollector(
                    roundId = roundId,
                    operationId = id,
                    revision = ticket.revision,
                    startedElapsedMs = SystemClock.elapsedRealtime(),
                    debugAttemptHook = if (BuildConfig.DEBUG) {
                        { destination, event ->
                            VpnTiming.markProbeAttempt(id, ticket.revision, roundId, destination, event)
                        }
                    } else null,
                )
                var roundEvidence: RoundEvidence? = null
                val probeBridgeLost = java.util.concurrent.atomic.AtomicBoolean(false)
                val task = async(start = CoroutineStart.LAZY) {
                    VpnObservability.activeOrNull()?.recordCounter(VpnMetricCounter.HTTPS_PROBES)
                    VpnTiming.mark(id, TimingStage.PROBE_STARTED, ticket.revision, roundId = roundId)
                    try {
                        val roundResult = probeTunnel(
                            id = id,
                            onAttempt = evidenceCollector::onAttemptEvent,
                            onOutcome = evidenceCollector::recordOutcome,
                            onBridgeLostAfterSuccess = { probeBridgeLost.set(true) },
                        )
                        roundEvidence = evidenceCollector.finish(roundResult)
                        roundResult.probe
                    } catch (e: CancellationException) {
                        evidenceCollector.finishCancelled(SystemClock.elapsedRealtime())
                        VpnTiming.mark(id, TimingStage.PROBE_ROUND_CANCELLED, ticket.revision, roundId = roundId)
                        throw e
                    }
                }
                synchronized(networkLock) {
                    val admitted = recovery.valid(ticket) && commands.commit(id) {
                        if (currentSnapshot.health == ConnectionHealth.UNVERIFIED) {
                            publishState(currentSnapshot.copy(health = ConnectionHealth.CHECKING))
                        }
                        activeProbe = task
                    }
                    if (!admitted) task.cancel()
                }
                val probe = try {
                    task.await()
                } catch (e: CancellationException) {
                    ensureActive()
                    wait = 0
                    continue
                } finally {
                    synchronized(networkLock) { if (activeProbe === task) activeProbe = null }
                }
                val probeFinishedNs = VpnTiming.now()
                val roundFinishedMs = checkNotNull(roundEvidence).finishedElapsedMs
                ensureActive()
                wait = (interval - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(1_000L)
                var qualityWarning: QualityWarning? = null
                var qualityEntry: QualityHistoryEntry? = null
                var recoveryResult: Pair<PingNetworkType, Boolean>? = null
                var pendingDiagReport: ConnectionDiagnosticReport? = null
                if (adaptiveRuntime != null && mode != MonitorRoundMode.REGULAR) {
                    // Disk and ConnectivityManager calls stay outside networkLock. A callback
                    // during these reads is still fenced by the ticket and link epoch at commit.
                    val live = runCatching { NullSpaceStorage.readSettings(applicationContext) }.getOrNull()
                    if (live == null || adaptiveRuntime.applyLivePolicyNarrowing(live) ||
                        (mode == MonitorRoundMode.HEALTH_ONLY && !live.monitorEnabled)
                    ) {
                        monitor.reset()
                        stableTracker.onFailure()
                        wait = if (live == null) 3_000L else 0L
                        continue
                    }
                    val eligibility = adaptiveLinkTracker?.evaluateLiveEligibility(observedPhysicalNetwork, ticket)
                    if (eligibility != latestAdaptiveLinkEligibility) {
                        monitor.reset()
                        stableTracker.onFailure()
                        wait = 0L
                        continue
                    }
                }
                ensureActive()
                val bridgeAliveAfterProbe = if (probeBridgeLost.get()) {
                    false
                } else if (probe.verdict == ProbeVerdict.SUCCESS) {
                    isBridgeAliveOutsideLock()
                } else {
                    true
                }
                if (!bridgeAliveAfterProbe) {
                    signalLocalFailure(id)
                }
                val applyResult = synchronized(networkLock) {
                    val liveLinkEpoch = adaptiveLinkTracker?.snapshot()?.linkEpoch ?: roundContext.linkEpoch
                    val dns = probe.result.exceptionOrNull() is java.net.UnknownHostException
                    val verdict = probe.verdict
                    MonitorRoundAdmission.applyLocked(
                        context = roundContext,
                        roundFinishedMs = roundFinishedMs,
                        recovery = recovery,
                        currentBridgeGeneration = bridgeGeneration,
                        currentLinkEpoch = liveLinkEpoch,
                        adaptiveSession = adaptiveSession,
                        monitor = monitor,
                        outage = outage,
                        budget = budget,
                        commands = commands,
                        verdict = verdict,
                        revision = revision,
                        regular = regular,
                        initialAutoFailoverEnabled = initial.autoFailoverEnabled,
                        initialSelectedProfileId = initial.selectedProfileId,
                        profileId = profileId,
                        startedAsAdaptive = adaptiveSessionActive,
                        stall = stall,
                        attempted = attempted,
                        isRunning = { currentState == VpnConnectionState.RUNNING },
                        currentHealth = { currentSnapshot.health },
                        bridgeAlive = bridgeAliveAfterProbe,
                        currentBridgeGenerationProvider = { bridgeGeneration },
                        currentLinkEpochProvider = { adaptiveLinkTracker?.snapshot()?.linkEpoch ?: roundContext.linkEpoch },
                        onBeforeSample = {
                            if (verdict != ProbeVerdict.SUCCESS && !currentSnapshot.health.failed) {
                                NullSpaceLogger.d(applicationContext, TAG, "Проверка соединения не прошла", mapOf(
                                    "stage" to probe.stage.name, "cause" to if (dns) "DNS" else verdict.name,
                                ))
                            }
                        },
                        onAdmittedSample = { result ->
                            val resultStage = when (probe.destination) {
                                ProbeDestination.PRIMARY -> TimingStage.PROBE_RESULT_PRIMARY
                                ProbeDestination.SECONDARY -> TimingStage.PROBE_RESULT_SECONDARY
                                null -> TimingStage.PROBE_RESULT_LOCAL
                            }
                            VpnTiming.mark(id, resultStage, revision, probeFinishedNs, roundId = roundId)
                            if (verdict != ProbeVerdict.SUCCESS || !socksSuccessRecorded) {
                                val stage = when (verdict) {
                                    ProbeVerdict.SUCCESS -> TimingStage.SOCKS_RESPONSE
                                    ProbeVerdict.LOCAL -> TimingStage.PROBE_LOCAL_ERROR
                                    ProbeVerdict.TRANSPORT -> TimingStage.PROBE_TRANSPORT_ERROR
                                    ProbeVerdict.TARGET -> TimingStage.PROBE_TARGET_ERROR
                                }
                                VpnTiming.mark(id, stage, revision, probeFinishedNs, roundId = roundId)
                                socksSuccessRecorded = verdict == ProbeVerdict.SUCCESS
                            }
                            if (result == ConnectionHealth.PATH_UNAVAILABLE) {
                                VpnTiming.mark(id, TimingStage.PATH_FAILURE_CONFIRMED, revision)
                            }
                            quality?.takeIf { ticket.ready }?.let { observer ->
                                val responseMs = probe.result.getOrNull()
                                val observation = observer.observeRound(
                                    revision, SystemClock.elapsedRealtime(), verdict,
                                    result == ConnectionHealth.PATH_UNAVAILABLE, ticket.roaming,
                                    probe.destination, responseMs,
                                )
                                qualityWarning = observation.warning
                                val milestone = observation.milestone
                                val network = recovery.link.pingNetworkType
                                if (network != null && observation.recoverySucceeded != null) {
                                    recoveryResult = network to observation.recoverySucceeded
                                }
                                if (milestone != null && network != null) {
                                    qualityEntry = QualityHistoryEntry(
                                        profileId, network, qualityEngine, milestone, System.currentTimeMillis(),
                                        responseMs, observation.durationMs,
                                    )
                                }
                            }
                            val diagNowMs = SystemClock.elapsedRealtime()
                            if (verdict == ProbeVerdict.SUCCESS) {
                                partialDetector.observeSmallProbeSuccess(revision, diagNowMs)
                            }
                            val diagReport = ConnectionDiagnostics.evaluate(
                                DiagnosticInputs(
                                    health = result,
                                    link = recovery.link,
                                    lastProbe = probe,
                                    localFault = Fault.SOCKS.takeIf { verdict == ProbeVerdict.LOCAL },
                                    rttDegraded = qualityWarning == QualityWarning.RTT_RISE,
                                    partialConnectivity = partialDetector.isPartial,
                                    transferStalled = partialDetector.isPartial,
                                    routeStable = !ticket.roaming,
                                    payloadProbeResult = partialDetector.payloadStatus,
                                    measuredAtMs = diagNowMs,
                                ),
                            )
                            if (diagReport.state != lastDiagnosticState) {
                                lastDiagnosticState = diagReport.state
                                pendingDiagReport = diagReport
                            }
                        },
                        onConfirmLoss = { health -> confirmLoss(health, settings, opId = id) },
                        onPublishHealth = { health -> publishState(currentSnapshot.copy(health = health)) },
                        onRestored = { health ->
                            val sid = activeSessionId
                            alerts.show(health, sid, settings) {
                                commands.isCurrent(id) && activeSessionId == sid
                            }
                            NullSpaceLogger.i(applicationContext, TAG, health.title, mapOf("op" to id, "revision" to revision))
                        },
                        onRoamingReport = {
                            reportRecovery(ticket, Fault.ROAMING, Repair.KEEP, verdict.name, started)
                        },
                        observability = VpnObservability.active(),
                    )
                }
                val applied = when (applyResult) {
                    is MonitorRoundApplyResult.Rejected -> {
                        if (BuildConfig.DEBUG) VpnTiming.monitor(currentSnapshot, mode, applyResult.reason)
                        if (applyResult.shouldResetMonitor) {
                            wait = 0
                        }
                        continue
                    }
                    MonitorRoundApplyResult.Skipped -> continue
                    is MonitorRoundApplyResult.Applied -> applyResult
                }
                if (applied.recordVerifiedProbeStart) {
                    lastVerifiedProbeStart = started
                    consecutiveOutageRounds = 0
                    lastOutageProbeStart = null
                } else if (outage.failure != null) {
                    consecutiveOutageRounds++
                    lastOutageProbeStart = started
                }
                if (applied.resetAttempted) attempted = false
                if (applied.markAttempted) attempted = true
                if (applied.resetStall) stall = false
                if (applied.resetVerify) verify = false
                applied.nextWaitMs?.let { wait = it }
                val fault = applied.fault
                val promoteSelectedProfile = applied.promoteSelectedProfile
                val failover = applied.failover
                val admittedEvidence = roundEvidence
                roundEvidence = null
                pendingDiagReport?.let { diag ->
                    synchronized(networkLock) {
                        if (recovery.valid(ticket)) commands.commit(id) {
                            val state = ConnectionDiagnostics.forSnapshot(currentSnapshot.health, lastDiagnosticState)
                            if (currentSnapshot.diagnosticStateName != state.name) publishState(currentSnapshot)
                        }
                    }
                    NullSpaceLogger.i(
                        applicationContext,
                        "Diag",
                        "Состояние диагностики соединения",
                        mapOf(
                            "state" to diag.state.name,
                            "op" to id,
                            "revision" to ticket.revision,
                            "dns" to diag.dns.name,
                            "tls" to diag.tls.name,
                            "http" to diag.http.name,
                            "payload" to diag.payload.name,
                        ),
                    )
                }
                qualityWarning?.let { logQualityWarning(id, ticket.revision, it) }
                val entry = qualityEntry
                val outcome = recoveryResult
                if ((entry != null || outcome != null) && commands.isCurrent(id)) {
                    serverQuality.update { scores ->
                        when (entry?.milestone) {
                            QualityMilestone.PATH_UNAVAILABLE ->
                                scores.recordDrop(profile, initial.hy2ViaXray, entry.network, entry.engine, entry.atMs)
                            QualityMilestone.RECOVERED, QualityMilestone.VERIFIED ->
                                scores.recordProbe(profile, initial.hy2ViaXray, entry.network, entry.engine,
                                    entry.responseMs, entry.atMs,
                                    entry.durationMs.takeIf { entry.milestone == QualityMilestone.VERIFIED })
                            null -> Unit
                        }
                        outcome?.let { (network, succeeded) ->
                            scores.recordRecovery(profile, initial.hy2ViaXray, network, qualityEngine,
                                succeeded, entry?.atMs ?: System.currentTimeMillis())
                        }
                    }
                }
                if (entry != null) {
                    qualityHistory.record(entry)
                    NullSpaceLogger.d(applicationContext, "Quality", "История качества VPN", mapOf(
                        "event" to entry.milestone.name, "op" to id, "revision" to ticket.revision,
                        "network" to entry.network.name, "engine" to entry.engine.name,
                    ))
                }
                val reserve = sessionReserve
                if (promoteSelectedProfile && reserve != null && commands.isCurrent(id) && !commands.hasPendingStart()) {
                    val promoted = runCatching {
                        NullSpaceStorage.updateSettings(applicationContext) {
                            if (commands.isCurrent(id) && !commands.hasPendingStart() &&
                                it.selectedProfileId == initial.selectedProfileId &&
                                reserve.selectionScope.allowsPromotion(it, profile.subscriptionId)
                            ) {
                                it.copy(selectedProfileId = profileId)
                            } else {
                                it
                            }
                        }.selectedProfileId == profileId
                    }.onFailure { error ->
                        NullSpaceLogger.w(applicationContext, TAG, "Не удалось сохранить выбор резерва", mapOf("code" to LogSanitizer.classifyFailureCode(error)))
                    }.getOrDefault(false)
                    if (promoted && commands.isCurrent(id)) {
                        VpnIpc.notifyLibraryUpdated(applicationContext)
                    }
                }
                failover?.let { decision ->
                    // Admission cancels this monitor. The switching job has its own lifecycle.
                    val queuedNs = VpnTiming.now()
                    attempted = serviceScope.async {
                        startRequestedProfile(
                            id, null, emptySet(), automatic = true, failover = decision, queuedNs = queuedNs,
                        )
                    }.await()
                }
                if (fault != null) {
                    if (adaptiveSessionActive) stableTracker.onFailure()
                    stall = false
                    verify = true
                    if (fault == Fault.SOCKS) {
                        adaptiveRuntime?.onLocalFault(cleanupConfirmed = true, nowMs = SystemClock.elapsedRealtime())
                    }
                    val repairResult = repair(id, ticket, fault, settings)
                    when (repairResult) {
                        RepairResult.LOCAL_READY -> {
                            quality?.verifyRepair(ticket.revision)
                            adaptiveRuntime?.onRepairFinished(repaired = true, nowMs = SystemClock.elapsedRealtime())
                            socksSuccessRecorded = false
                            monitor.reset()
                            initialDelayGate.arm(SystemClock.elapsedRealtime() + POST_RELOAD_VERIFY_DELAY_MS)
                            wait = POST_RELOAD_VERIFY_DELAY_MS
                        }
                        RepairResult.NONE -> {
                            adaptiveRuntime?.onRepairFinished(repaired = false, nowMs = SystemClock.elapsedRealtime())
                            wait = 3_000
                        }
                        RepairResult.PROFILE_REQUESTED, RepairResult.HELD -> {
                            wait = POST_RELOAD_VERIFY_DELAY_MS
                        }
                    }
                } else if (applied.adaptiveFollowUpAllowed && adaptiveRuntime != null && admittedEvidence != null && activeKey != null) {
                    val isRoundCurrent: () -> Boolean = {
                        commands.isCurrent(id) && !commands.hasPendingStart() && synchronized(networkLock) {
                            val liveLinkEpoch = adaptiveLinkTracker?.snapshot()?.linkEpoch ?: roundContext.linkEpoch
                            MonitorRoundAdmission.checkLocked(
                                context = roundContext,
                                recovery = recovery,
                                currentBridgeGeneration = bridgeGeneration,
                                currentLinkEpoch = liveLinkEpoch,
                                adaptiveSession = adaptiveSession,
                            ) is MonitorRoundCheck.Admitted
                        }
                    }
                    val nextWait = MonitorRoundAdmission.applyAdaptiveFollowUp(
                        context = roundContext,
                        evidence = admittedEvidence,
                        activeKey = activeKey,
                        profileId = profileId,
                        nowRoundMs = roundFinishedMs,
                        fallbackWaitMs = wait,
                        adaptiveSession = adaptiveSession,
                        adaptiveRuntime = adaptiveRuntime,
                        stableTracker = stableTracker,
                        isRoundCurrent = isRoundCurrent,
                        readLiveSettings = { runCatching { NullSpaceStorage.readSettings(applicationContext) }.getOrNull() },
                        onRecordHistorySuccess = { liveSettings, expectedGen, isAuthorized ->
                            com.mirage.vpn.vpn.adaptive.AdaptiveHistoryDispatch.dispatchConfirmedSuccess(
                                activeProfile = profile,
                                activeKey = activeKey,
                                liveSettings = liveSettings,
                                linkSnapshot = latestAdaptiveLinkSnapshot,
                                carrierSource = carrierHintSource,
                                latencyMs = admittedEvidence.durationMs,
                                expectedResetGeneration = expectedGen,
                                isAuthorized = isAuthorized,
                                writer = strategyHistoryWriter,
                            )
                        },
                        onPromoteProfile = promote@{ _, expectedGen, isAuthorized ->
                            val scope = adaptiveSession.policy?.selectionScope ?: return@promote false
                            val expectedSelected = adaptiveSession.expectedSelectedProfileId ?: initial.selectedProfileId
                            val expectedSourceFp = adaptiveSession.expectedSourceFingerprint.ifEmpty { adaptiveSessionSourceFingerprint }
                            AdaptiveProfilePromoter.promoteIfUnchanged(
                                context = applicationContext,
                                expectedScope = scope,
                                expectedSelectedProfileId = expectedSelected,
                                expectedSourceFingerprint = expectedSourceFp,
                                activeProfileId = profileId,
                                expectedActiveFingerprint = activeKey.fingerprint,
                                expectedResetGeneration = expectedGen,
                                isAuthorized = isAuthorized,
                            )
                        },
                        onPromotionRecorded = { promotedFp ->
                            adaptiveSessionSourceFingerprint = promotedFp
                        },
                    )
                    if (nextWait == null) {
                        continue
                    }
                    wait = nextWait
                }
            }
            } finally {
                adaptiveRuntime?.closeOwner()
                if (activeAdaptiveRuntime === adaptiveRuntime) {
                    activeAdaptiveRuntime = null
                }
                coroutineContext[Job]?.let { recoveryOwner.release(it) }
            }
        }.also { monitorJob = it }
        }
    }

    /**
     * Sole recovery consumer when `socksPort == 0` and TUN is held cleanly in adaptive mode
     * (spec 5.1, 7.2, 8.2, 08c). Cancels any live monitor and transfers `ownerEpoch`.
     */
    private fun startHeldSearch(
        id: Long,
        selectedAtPlan: String?,
    ) {
        if (!AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled || !adaptiveSession.isSessionAdaptive) return
        val sessionState = adaptiveSession.state
        if (!sessionState.held || sessionState.phase == AdaptivePhase.OFF || sessionState.phase == AdaptivePhase.BLOCKED_LOCAL) {
            return
        }
        activeAdaptiveRuntime?.closeOwner()
        activeAdaptiveRuntime = null
        monitorJob?.cancel()
        monitorJob = null
        heldSearchJob?.cancel()
        val expectedSessionEpoch = adaptiveSession.sessionEpoch
        recoveryOwner.claim(
            kind = RecoveryOwnerKind.HELD_SEARCH,
            operationId = id,
            transferAdaptiveEpoch = true,
            expectedSessionEpoch = expectedSessionEpoch,
            canClaim = {
                val st = adaptiveSession.state
                adaptiveSession.isSessionAdaptive &&
                    st.held &&
                    st.phase != AdaptivePhase.OFF &&
                    st.phase != AdaptivePhase.BLOCKED_LOCAL
            },
        ) { claimedOwnerEpoch ->
            val powerManager = getSystemService(PowerManager::class.java)
            var latestTicket: RecoveryCoordinator.Ticket? = null
            var latestLinkSnapshot = AdaptiveLinkSnapshot()
            var latestLinkEligibility: AdaptiveLinkEligibility =
                AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
            val runtime = createAdaptiveRuntime(
                id = id,
                activeProfileId = sessionState.activeProfileId,
                activeProfile = null,
                sourceFingerprint = sessionState.activeKey?.fingerprint.orEmpty(),
                currentSelectedAtPlan = { adaptiveSession.expectedSelectedProfileId ?: selectedAtPlan },
                sessionEpoch = expectedSessionEpoch,
                ownerEpoch = claimedOwnerEpoch,
                scope = serviceScope,
                fromHeld = true,
                currentTicket = { latestTicket },
                currentLinkSnapshot = { latestLinkSnapshot },
                currentLinkEligibility = { latestLinkEligibility },
            ).also { activeAdaptiveRuntime = it }

            var heldJobRef: Job? = null
            val heldSearch = HeldSearch(
                operationId = id,
                runtime = runtime,
                wakeChannel = monitorWake,
                isOperationCurrent = { commands.isCurrent(id) },
                isTunValid = { tunInterface?.fileDescriptor?.valid() == true },
                readEnvironment = {
                    val settings = NullSpaceStorage.readSettings(applicationContext)
                    val ticket = synchronized(networkLock) { recovery.peek() }
                    val tracker = adaptiveLinkTracker
                    val linkSnapshot = tracker?.snapshot() ?: AdaptiveLinkSnapshot()
                    val linkEligibility = tracker?.evaluateLiveEligibility(observedPhysicalNetwork, ticket)
                        ?: AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
                    latestTicket = ticket
                    latestLinkSnapshot = linkSnapshot
                    latestLinkEligibility = linkEligibility
                    val powerSave = powerManager?.isPowerSaveMode == true || powerManager?.isInteractive == false
                    val libStamp = NullSpaceStorage.readLibraryStamp(applicationContext)
                    AdaptiveEnvironmentSnapshot(
                        settings = settings,
                        linkEligibility = linkEligibility,
                        linkSnapshot = linkSnapshot,
                        dozing = deviceIdle,
                        screenOffOrPowerSave = powerSave,
                        libraryStamp = libStamp,
                    )
                },
                nowElapsedMs = SystemClock::elapsedRealtime,
                onLoopExit = {
                    if (activeAdaptiveRuntime === runtime) {
                        activeAdaptiveRuntime = null
                    }
                    heldJobRef?.let { recoveryOwner.release(it) }
                },
                onEnvironmentError = { err, attempt ->
                    NullSpaceLogger.w(
                        applicationContext,
                        TAG,
                        "Ошибка чтения среды в HELD",
                        mapOf(
                            "code" to LogSanitizer.classifyFailureCode(err),
                            "attempt" to attempt,
                        ),
                    )
                },
            )
            heldSearch.start(serviceScope).also {
                heldJobRef = it
                heldSearchJob = it
            }
        }
    }

    private fun createAdaptiveRuntime(
        id: Long,
        activeProfileId: String,
        activeProfile: VpnProfile?,
        activeKey: CandidateKey? = null,
        sourceFingerprint: String,
        currentSelectedAtPlan: () -> String?,
        sessionEpoch: Long,
        ownerEpoch: Long,
        scope: CoroutineScope,
        fromHeld: Boolean,
        currentTicket: () -> RecoveryCoordinator.Ticket?,
        currentLinkSnapshot: () -> AdaptiveLinkSnapshot,
        currentLinkEligibility: () -> AdaptiveLinkEligibility,
    ): AdaptiveRuntime {
        var runtimeRef: AdaptiveRuntime? = null
        val runtime = AdaptiveRuntime(
        session = adaptiveSession,
        sessionEpoch = sessionEpoch,
        ownerEpoch = ownerEpoch,
        scope = scope,
        onWake = { monitorWake.trySend(Unit) },
        readLibrary = { NullSpaceStorage.readLibraryWithStamp(applicationContext) },
        runControlProbe = { requestId ->
            val startedMs = SystemClock.elapsedRealtime()
            val (startCoord, startTicket, startBridgeGen) = synchronized(networkLock) {
                Triple(recovery, recovery.peek(), bridgeGeneration)
            }
            val startCoordinator = CoordinatorIdentity(startCoord)
            val startLinkEpoch = adaptiveLinkTracker?.snapshot()?.linkEpoch
            val collector = com.mirage.vpn.vpn.adaptive.RoundEvidenceCollector(
                roundId = requestId,
                operationId = id,
                revision = startTicket.revision,
                startedElapsedMs = startedMs,
            )
            try {
                val res = probeTunnel(
                    id = id,
                    onAttempt = collector::onAttemptEvent,
                    onOutcome = collector::recordOutcome,
                )
                val stillValid = commands.isCurrent(id) &&
                    !commands.hasPendingStart() &&
                    adaptiveSession.isOwnerCurrent(sessionEpoch, ownerEpoch) &&
                    synchronized(networkLock) {
                        startCoordinator.matches(recovery) &&
                            recovery.valid(startTicket) &&
                            bridgeGeneration == startBridgeGen
                    } &&
                    adaptiveLinkTracker?.snapshot()?.linkEpoch == startLinkEpoch
                if (stillValid) {
                    collector.finish(res)
                } else {
                    collector.finishCancelled(SystemClock.elapsedRealtime())
                }
            } catch (e: CancellationException) {
                collector.finishCancelled(SystemClock.elapsedRealtime())
                throw e
            }
        },
        runTrial = { candidate, trialProfile, trialSettings, requestId ->
            val tracker = adaptiveLinkTracker
            val (startCoord, startTicket, startBridgeGen) = synchronized(networkLock) {
                Triple(recovery, recovery.peek(), bridgeGeneration)
            }
            val startLinkSnap = tracker?.snapshot()
            val eligibility = tracker?.evaluateLiveEligibility(observedPhysicalNetwork, startTicket)
            val startPolicy = adaptiveSession.policy
            val startSelected = currentSelectedAtPlan()
            if (eligibility !is AdaptiveLinkEligibility.Eligible ||
                startLinkSnap == null ||
                startPolicy == null ||
                !startPolicy.adaptiveRecovery ||
                !adaptiveSession.isOwnerCurrent(sessionEpoch, ownerEpoch) ||
                !commands.isCurrent(id)
            ) {
                TrialExecutionResult(AdaptiveOutcome.STALE, SystemClock.elapsedRealtime())
            } else {
                val launchContext = com.mirage.vpn.vpn.adaptive.TrialLaunchContext(
                    requestId = requestId,
                    sessionEpoch = sessionEpoch,
                    ownerEpoch = ownerEpoch,
                    opId = id,
                    coordinator = startCoord,
                    coordinatorIdentity = CoordinatorIdentity(startCoord),
                    ticket = startTicket,
                    registrationEpoch = startLinkSnap.registrationEpoch,
                    linkEpoch = startLinkSnap.linkEpoch,
                    networkHandle = eligibility.networkHandle,
                    wasValidated = eligibility.validated,
                    bridgeGeneration = startBridgeGen,
                    policySnapshot = startPolicy,
                    sourceFingerprint = sourceFingerprint,
                    selectedAtPlan = startSelected,
                    candidateKey = candidate.key,
                    profileId = trialProfile.id,
                )
                val onTrialSlotAcquiredCallback: (Long, Long) -> Unit = { reqId, startedAtMs ->
                    if (reqId == requestId) {
                        val rt = runtimeRef
                        if (rt != null) {
                            rt.onTrialSlotAcquired(
                                requestId = reqId,
                                startedElapsedMs = startedAtMs,
                                expectedOwnerEpoch = ownerEpoch,
                            )
                        } else {
                            adaptiveSession.recordSlotAcquired(
                                expectedSessionEpoch = sessionEpoch,
                                requestId = reqId,
                                candidateKey = candidate.key,
                                startedElapsedMs = startedAtMs,
                            )
                        }
                    }
                }
                if (candidate.key.engineKind == EngineKind.NATIVE_HY2) {
                    val startEffectivePolicy = startPolicy.toEffectivePolicy(
                        configuredMaxSlots = effectiveMaxProbeSlots(),
                        nativeHy2GateEnabled = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
                    )
                    if (!startEffectivePolicy.isEngineAllowedForStrategy(candidate.key.engineKind, candidate.key.strategyId)) {
                        TrialExecutionResult(
                            outcome = AdaptiveOutcome.REJECTED,
                            finishedElapsedMs = SystemClock.elapsedRealtime(),
                            slotAcquired = false,
                            actualEngine = EngineKind.NATIVE_HY2,
                        )
                    } else if (adaptiveProbePoolHolder.cleanupState() == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
                        TrialExecutionResult(
                            outcome = AdaptiveOutcome.CLEANUP_FAILED,
                            finishedElapsedMs = SystemClock.elapsedRealtime(),
                            slotAcquired = false,
                            actualEngine = EngineKind.NATIVE_HY2,
                        )
                    } else {
                        val freshLib = runCatching { NullSpaceStorage.readLibrary(applicationContext) }.getOrNull()
                        val freshProfile = freshLib?.second?.firstOrNull { it.id == trialProfile.id }
                        val freshSettings = freshLib?.third
                        val freshNarrowed = freshSettings?.let { startPolicy.narrowWith(it) }
                        val freshEffectiveSettings = freshNarrowed?.toEffectiveSettings(freshSettings)
                        val freshGroup = freshProfile?.let { fp ->
                            freshLib.first.firstOrNull { it.id == fp.subscriptionId }
                        }
                        val verifyNonce = ProbeDigest.generateNonce()
                        val digestsMatch = freshProfile != null &&
                            freshSettings != null &&
                            freshNarrowed != null &&
                            freshEffectiveSettings != null &&
                            freshNarrowed.adaptiveRecovery &&
                            freshNarrowed.resetGeneration == startPolicy.resetGeneration &&
                            freshNarrowed.effectiveSettingsDigest == startPolicy.effectiveSettingsDigest &&
                            ProbeDigest.profileConfigDigest(verifyNonce, freshProfile) ==
                            ProbeDigest.profileConfigDigest(verifyNonce, trialProfile) &&
                            ProbeDigest.settingsDigest(verifyNonce, freshEffectiveSettings) ==
                            ProbeDigest.settingsDigest(verifyNonce, trialSettings)
                        if (!digestsMatch) {
                            freshSettings?.let { adaptiveSession.narrowPolicy(it) }
                            TrialExecutionResult(
                                outcome = AdaptiveOutcome.STALE,
                                finishedElapsedMs = SystemClock.elapsedRealtime(),
                                slotAcquired = false,
                                actualEngine = EngineKind.NATIVE_HY2,
                            )
                        } else {
                            val freshEffectivePolicy = checkNotNull(freshNarrowed).toEffectivePolicy(
                                configuredMaxSlots = effectiveMaxProbeSlots(),
                                nativeHy2GateEnabled = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
                            )
                            val planned = AdaptiveNativeTrialPlanHelper.prepareNativeTrial(
                                candidate = candidate,
                                profile = checkNotNull(freshProfile),
                                group = freshGroup,
                                settings = checkNotNull(freshEffectiveSettings),
                                effectivePolicy = freshEffectivePolicy,
                                verifiedNeedsNativeFingerprints = adaptiveSession.state.ledger.nativeFallbackFingerprints,
                            )
                            when (planned) {
                                is NativeTrialPlanResult.Rejected -> TrialExecutionResult(
                                    outcome = planned.outcome,
                                    finishedElapsedMs = SystemClock.elapsedRealtime(),
                                    slotAcquired = false,
                                    actualEngine = EngineKind.NATIVE_HY2,
                                )
                                is NativeTrialPlanResult.Ready -> {
                                    val nowMs = SystemClock.elapsedRealtime()
                                    val hy2Binary = File(applicationInfo.nativeLibraryDir, "libhysteria2.so")
                                    adaptiveTrialStarts.incrementAndGet()
                                    val done = ensureAdaptiveProbePool().runSingleNativeHy2Probe(
                                        requestId = requestId,
                                        binaryFile = hy2Binary,
                                        cacheDir = applicationContext.cacheDir,
                                        rawConfigJson = planned.rawConfigJson,
                                        expiresElapsedMs = nowMs + ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                                        requireDirectRoute = {
                                            verifyNativeProbeDirectRoute(
                                                opId = id,
                                                sessionEpoch = sessionEpoch,
                                                ownerEpoch = ownerEpoch,
                                                tracker = tracker,
                                                expectedLinkSnap = startLinkSnap,
                                                expectedNetworkHandle = eligibility.networkHandle,
                                                expectedCoordinator = startCoord,
                                                expectedTicket = startTicket,
                                                expectedBridgeGeneration = startBridgeGen,
                                            )
                                        },
                                        onSlotAcquired = onTrialSlotAcquiredCallback,
                                    )
                                    TrialExecutionResult(
                                        outcome = done.outcome,
                                        finishedElapsedMs = done.finishedElapsedMs,
                                        slotAcquired = done.slotAcquired,
                                        startedElapsedMs = done.startedElapsedMs,
                                        launchContext = launchContext,
                                        actualEngine = done.actualEngine,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    val nonce = ProbeDigest.generateNonce()
                    val nowMs = SystemClock.elapsedRealtime()
                    val request = ProbeRunRequest(
                        requestId = requestId,
                        profileId = trialProfile.id,
                        strategyId = candidate.key.strategyId,
                        expectedConfigDigest = ProbeDigest.profileConfigDigest(nonce, trialProfile),
                        settingsDigest = ProbeDigest.settingsDigest(nonce, trialSettings),
                        nonce = nonce,
                        networkHandle = eligibility.networkHandle,
                        expiresElapsedMs = nowMs + ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                    )
                    adaptiveTrialStarts.incrementAndGet()
                    val done = ensureAdaptiveProbePool().runSingleXrayProbe(request, onTrialSlotAcquiredCallback)
                    TrialExecutionResult(
                        outcome = done.outcome,
                        finishedElapsedMs = done.finishedElapsedMs,
                        slotAcquired = done.slotAcquired,
                        startedElapsedMs = done.startedElapsedMs,
                        launchContext = launchContext,
                        actualEngine = done.actualEngine,
                    )
                }
            }
        },
        onPublish = { status ->
            commands.commit(id) {
                if (currentState != VpnConnectionState.RUNNING) return@commit
                val next = currentSnapshot.copy(
                    adaptiveActive = status.active,
                    adaptivePhase = status.phase,
                    adaptiveReason = status.reason,
                    strategy = status.strategy,
                    attemptCount = status.attemptCount,
                    nextRetryAtElapsedMs = status.nextRetryAtElapsedMs,
                    trafficHeld = status.trafficHeld,
                )
                if (next != currentSnapshot) publishState(next)
            }
        },
        onWouldSwitch = { record ->
            NullSpaceLogger.i(
                applicationContext,
                TAG,
                "Adaptive dry-run WouldSwitch",
                mapOf("op" to id, "req" to record.requestId, "strategy" to record.candidate.key.strategyId.name),
            )
        },
        onAdmitSwitchWithContext = { candidate, requestId, trialFinishedElapsedMs, launchContext ->
            val policySnapshot = adaptiveSession.policy
            val state = adaptiveSession.state
            val (currentCoord, liveTicket, liveBridgeGen) = synchronized(networkLock) {
                Triple(recovery, recovery.peek(), bridgeGeneration)
            }
            val linkSnap = currentLinkSnapshot()
            val linkElig = currentLinkEligibility()
            val decision = AdaptiveDecision.fromVerifiedTrial(
                launchContext = launchContext,
                candidate = candidate,
                requestId = requestId,
                trialFinishedElapsedMs = trialFinishedElapsedMs,
                rootProfileId = state.rootProfileId,
                rootGroupId = state.rootGroupId,
                activeProfileId = activeProfileId,
                acceptedCommandId = acceptedCommandId,
                fromHeld = fromHeld,
                baselineStopId = sessionBaselineStopId,
                currentSessionEpoch = adaptiveSession.sessionEpoch,
                currentOwnerEpoch = adaptiveSession.ownerEpoch,
                currentOpId = id,
                currentCoordinator = currentCoord,
                currentTicket = liveTicket,
                currentLinkSnapshot = linkSnap,
                currentLinkEligibility = linkElig,
                currentBridgeGeneration = liveBridgeGen,
                currentPolicy = policySnapshot,
                currentSelectedAtPlan = currentSelectedAtPlan(),
                currentSourceFingerprint = sourceFingerprint,
            )
            if (decision == null) {
                activeAdaptiveRuntime?.notifyAdmitRejected(AdaptiveReason.ROUTE_UNKNOWN)
            } else {
                // Launch in serviceScope so the switching job survives monitorJob cancellation upon adopt (spec 8.2).
                val queuedNs = VpnTiming.now()
                serviceScope.launch {
                    val adopted = startRequestedProfile(
                        expected = id,
                        profileId = candidate.profileId,
                        triedIds = emptySet(),
                        automatic = true,
                        adaptiveDecision = decision,
                        queuedNs = queuedNs,
                    )
                    if (!adopted) {
                        activeAdaptiveRuntime?.notifyAdmitRejected(AdaptiveReason.NONE)
                    }
                }
            }
        },
        onTimingEvent = { event, reqId ->
            val stage = when (event) {
                "SEARCH_STARTED" -> TimingStage.ADAPTIVE_SEARCH_STARTED
                "TRIAL_STARTED" -> TimingStage.ADAPTIVE_TRIAL_STARTED
                "TRIAL_FINISHED" -> TimingStage.ADAPTIVE_TRIAL_FINISHED
                "WOULD_SWITCH" -> TimingStage.ADAPTIVE_WOULD_SWITCH
                "ADOPT" -> TimingStage.ADAPTIVE_ADOPT
                "HELD" -> TimingStage.ADAPTIVE_HELD
                "ACTIVE_VERIFIED" -> TimingStage.ADAPTIVE_ACTIVE_VERIFIED
                "CANCELLED" -> TimingStage.ADAPTIVE_CANCELLED
                else -> null
            }
            if (stage != null) VpnTiming.mark(id, stage, recovery.revision, roundId = reqId)
        },
        computeHistoryRanks = { profiles, effectiveSettings ->
            if (!effectiveSettings.adaptiveRemember) {
                emptyMap()
            } else {
                val hint = NetworkHint.fromLinkSnapshot(
                    snapshot = currentLinkSnapshot(),
                    allowCarrierHint = effectiveSettings.adaptiveCarrierHint,
                    carrierSource = carrierHintSource,
                )
                strategyHistoryStore.computeHistoryRanks(
                    profiles = profiles,
                    settings = effectiveSettings,
                    hint = hint,
                    currentResetGeneration = effectiveSettings.adaptiveResetGeneration,
                )
            }
        },
        onConfirmedDoubleFailure = {
            com.mirage.vpn.vpn.adaptive.AdaptiveHistoryDispatch.dispatchConfirmedDoubleFailure(
                adaptiveSession = adaptiveSession,
                sessionEpoch = sessionEpoch,
                ownerEpoch = ownerEpoch,
                activeProfile = activeProfile,
                activeKey = activeKey ?: adaptiveSession.state.activeKey,
                linkSnapshot = currentLinkSnapshot(),
                carrierSource = carrierHintSource,
                readLiveSettings = { runCatching { NullSpaceStorage.readSettings(applicationContext) }.getOrNull() },
                isCommandCurrent = { commands.isCurrent(id) && !commands.hasPendingStart() },
                writer = strategyHistoryWriter,
            )
        },
        memoryPressure = ::queryMemoryPressure,
        isScreenOffOrPowerSave = ::queryScreenOffOrPowerSave,
        maxProbeSlots = ::effectiveMaxProbeSlots,
        probeCleanupState = { adaptiveProbePoolHolder.cleanupState() },
        nowElapsedMs = SystemClock::elapsedRealtime,
        dryRunSwitch = AdaptiveRuntimeFeatures.isDryRunSwitch,
        )
        runtimeRef = runtime
        return runtime
    }

    private fun ensureAdaptiveProbePool(): CandidateProbePool = adaptiveProbePoolHolder.getOrCreate()

    private fun verifyNativeProbeDirectRoute(
        opId: Long,
        sessionEpoch: Long,
        ownerEpoch: Long,
        tracker: AdaptiveLinkTracker,
        expectedLinkSnap: AdaptiveLinkSnapshot,
        expectedNetworkHandle: Long,
        expectedCoordinator: RecoveryCoordinator,
        expectedTicket: RecoveryCoordinator.Ticket,
        expectedBridgeGeneration: Long,
    ) {
        if (!commands.isCurrent(opId) ||
            commands.hasPendingStart() ||
            !adaptiveSession.isOwnerCurrent(sessionEpoch, ownerEpoch)
        ) {
            throw AdaptiveRouteStaleException("Owner or command superseded")
        }
        val physicalNetwork = synchronized(networkLock) {
            val matches = recovery === expectedCoordinator &&
                recovery.valid(expectedTicket) &&
                bridgeGeneration == expectedBridgeGeneration &&
                observedPhysicalNetwork?.networkHandle == expectedNetworkHandle
            if (matches) observedPhysicalNetwork else null
        } ?: throw AdaptiveRouteStaleException("Physical link or bridge changed")

        val snap = tracker.snapshot()
        if (snap.registrationEpoch != expectedLinkSnap.registrationEpoch ||
            snap.linkEpoch != expectedLinkSnap.linkEpoch ||
            snap.networkHandle != expectedNetworkHandle ||
            snap.uidBlocked
        ) {
            throw AdaptiveRouteStaleException("Excluded-UID link changed")
        }
        val liveEligibility = tracker.evaluateLiveEligibility(physicalNetwork, expectedTicket)
        if (liveEligibility !is AdaptiveLinkEligibility.Eligible ||
            liveEligibility.networkHandle != expectedNetworkHandle
        ) {
            throw AdaptiveRouteStaleException("Excluded-UID route ineligible")
        }
    }

    private fun queryScreenOffOrPowerSave(): Boolean {
        val powerManager = getSystemService(PowerManager::class.java)
        return powerManager?.isPowerSaveMode == true || powerManager?.isInteractive == false
    }

    private fun effectiveMaxProbeSlots(): Int {
        if (deviceIdle) return 0
        val policy = adaptiveSession.policy
        if (policy != null && !policy.adaptiveRecovery) return 0
        val configuredMax = AdaptiveRuntimeFeatures.maxProbeSlots.coerceIn(1, 2)
        val policyMax = policy?.toEffectivePolicy(
            configuredMaxSlots = configuredMax,
            nativeHy2GateEnabled = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
        )?.maxProbeSlots ?: configuredMax
        val pressure = queryMemoryPressure()
        if (pressure == MemoryPressure.CRITICAL) return 0
        val screenOffOrPowerSave = queryScreenOffOrPowerSave() || adaptiveSession.state.screenOffOrPowerSave
        if (pressure == MemoryPressure.CONSTRAINED || screenOffOrPowerSave) return minOf(1, policyMax)
        return policyMax.coerceIn(1, 2)
    }

    private fun queryMemoryPressure(): MemoryPressure {
        val am = getSystemService(ActivityManager::class.java) ?: return MemoryPressure.NORMAL
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return when {
            info.lowMemory -> MemoryPressure.CRITICAL
            am.isLowRamDevice || (info.threshold > 0L && info.availMem <= info.threshold * 2L) -> MemoryPressure.CONSTRAINED
            else -> MemoryPressure.NORMAL
        }
    }

    private fun registerAdaptiveLinkTracker() {
        if (!AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled || !adaptiveSession.isSessionAdaptive) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val existing = adaptiveLinkTracker
        if (existing != null && existing.registeredCount > 0) return
        val tracker = existing ?: AdaptiveLinkTracker(
            connectivityManager = cm,
            looper = mainLooper,
            onLinkChanged = { _ ->
                activeAdaptiveRuntime?.invalidateAndWake()
                monitorWake.trySend(Unit)
            },
        ).also { adaptiveLinkTracker = it }
        tracker.register()
    }

    private fun unregisterAdaptiveLinkTracker() {
        adaptiveLinkTracker?.unregister()
    }

    // Called with a current network ticket under the command generation lock.
    private fun publishPausedProbeHealth(physicalNetworkPresent: Boolean) {
        val health = currentSnapshot.healthWithoutRegularProbes(physicalNetworkPresent, outage.failure)
        if (currentSnapshot.health != health) publishState(currentSnapshot.copy(health = health))
    }

    private fun logQualityWarning(opId: Long, revision: Long, warning: QualityWarning) {
        NullSpaceLogger.i(applicationContext, "Quality", "Признак ухудшения соединения", mapOf(
            "warning" to warning.name, "op" to opId, "revision" to revision,
        ))
    }

    private data class CandidateLink(
        var caps: NetworkCapabilities? = null,
        var signature: String? = null,
        var properties: AdaptiveLinkPropertiesSnapshot? = null,
        var blocked: Boolean? = null,
    )

    private fun registerUnderlyingNetworkCallback(
        keepAdaptiveTracker: Boolean = false,
        onHeldNetwork: ((Network?, Boolean) -> Unit)? = null,
    ) {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        unregisterUnderlyingNetworkCallback(keepAdaptiveTracker = keepAdaptiveTracker)
        if (adaptiveSession.isSessionAdaptive) registerAdaptiveLinkTracker()
        val routeTracker = adaptiveLinkTracker?.takeIf { adaptiveSession.isSessionAdaptive }
        // Track the best physical network without requesting it or binding traffic.
        // Request NOT_VPN on all API levels so the VPN interface never masks the physical link.
        val singleMatch = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val cb = object : ConnectivityManager.NetworkCallback() {
            private val links = LinkedHashMap<Network, CandidateLink>()

            private inline fun updateLinks(change: () -> Unit) {
                val routeChanged = synchronized(networkLock) {
                    if (networkCallback !== this) return
                    change()
                    refreshLocked()
                }
                if (routeChanged) routeTracker?.notifyPhysicalChange()
            }

            override fun onAvailable(network: Network): Unit = updateLinks {
                if (singleMatch) {
                    if (links.size == 1 && network in links) return
                    links.clear()
                } else if (network in links) return
                links[network] = CandidateLink()
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities): Unit = updateLinks {
                val entry = links[network] ?: return
                entry.caps = capabilities
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties): Unit = updateLinks {
                val entry = links[network] ?: return
                entry.signature = buildLinkSignature(properties)
                if (routeTracker != null) entry.properties = AdaptiveLinkTracker.fromLinkProperties(properties)
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean): Unit = updateLinks {
                val entry = links[network] ?: return
                entry.blocked = blocked
            }

            override fun onLost(network: Network): Unit = updateLinks {
                links.remove(network) ?: return
            }

            private fun isUsable(c: NetworkCapabilities?): Boolean =
                c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)

            private fun transportOf(c: NetworkCapabilities?): String = when {
                c == null -> "NONE"
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
                c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
                else -> "OTHER"
            }

            private fun refreshLocked(): Boolean {
                // Android can block the app UID while keeping the physical network validated.
                // A blocked route must never authorize a probe, failover or held-TUN retry.
                val preferredActive = if (!singleMatch) {
                    runCatching { cm.activeNetwork }.getOrNull()?.takeIf { net ->
                        val entry = links[net]
                        entry != null && entry.blocked != true && isUsable(entry.caps)
                    }
                } else {
                    null
                }
                val byId = HashMap<String, Map.Entry<Network, CandidateLink>>(links.size)
                val candidates = ArrayList<PhysicalLinkCandidate>(links.size)
                for (entry in links.entries) {
                    val key = entry.key.toString()
                    byId[key] = entry
                    val c = entry.value.caps
                    val usable = isUsable(c)
                    val captivePortal = c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true
                    val validated = usable && !captivePortal && c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                    candidates.add(
                        PhysicalLinkCandidate(
                            id = key,
                            usable = usable,
                            validated = validated,
                            captivePortal = captivePortal,
                            blocked = entry.value.blocked == true,
                            transport = if (usable) transportOf(c) else "NONE",
                            signature = entry.value.signature,
                        ),
                    )
                }
                val (pickedCandidate, nextLink) = PhysicalLinkSelector.select(
                    candidates = candidates,
                    preferredActiveId = preferredActive?.toString(),
                )
                val picked = pickedCandidate?.let { byId[it.id] }
                val selected = picked?.key
                val c = picked?.value?.caps
                val usable = isUsable(c)
                val link = selected.takeIf { usable || c == null }
                observedPhysicalNetwork = link
                val normalizedLink = nextLink.copy(id = link?.toString())
                val validated = normalizedLink.validated
                val changed = recovery.update(normalizedLink)
                if (changed) {
                    VpnTiming.mark(
                        currentSnapshot.operationId,
                        if (recovery.link.ready) TimingStage.NETWORK_VALIDATED else TimingStage.NETWORK_UNVALIDATED,
                        recovery.revision,
                    )
                    stallSignal = null
                    activeProbe?.cancel()
                    monitorWake.trySend(Unit)
                }
                if (changed && (selected == null || c != null)) onHeldNetwork?.invoke(link, validated)
                val tracker = routeTracker ?: return false
                val properties = picked?.value?.properties
                val blocked = picked?.value?.blocked
                val route = if (link != null && c != null && properties != null && blocked != null) {
                    PhysicalRouteObservation(link.networkHandle, AdaptiveLinkTracker.fromCapabilities(c), properties, blocked)
                } else null
                return tracker.updatePhysicalRoute(route)
            }
        }
        val request = android.net.NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        synchronized(networkLock) { networkCallback = cb }
        if (singleMatch) {
            cm.registerBestMatchingNetworkCallback(request, cb, android.os.Handler(mainLooper))
        } else {
            cm.registerNetworkCallback(request, cb, android.os.Handler(mainLooper))
        }
    }

    private fun buildLinkSignature(lp: LinkProperties?): String? {
        if (lp == null) return null
        val addrs = lp.linkAddresses.map { it.address }.filterNot { it.isLinkLocalAddress }
            .mapNotNull { it.hostAddress }.sorted()
        if (lp.interfaceName.isNullOrBlank() && addrs.isEmpty()) return null
        // A gateway can change without a new Network handle or a new local address.
        val defaults = lp.routes.filter { it.isDefaultRoute }
            .map { it.destination.toString() + "@" + it.gateway?.hostAddress }
            .toSortedSet()
        return listOf(lp.interfaceName.orEmpty(), addrs.joinToString(","), defaults.joinToString(",")).joinToString("|")
    }

    private fun reportRecovery(
        ticket: RecoveryCoordinator.Ticket, cause: Fault, action: Repair, result: String, started: Long,
    ) {
        val stats = synchronized(networkLock) { recovery.finish(ticket, action == Repair.KEEP) }
        NullSpaceLogger.i(applicationContext, "NET", "Восстановление VPN", stats.orEmpty() + mapOf(
            "cause" to cause.name, "action" to action.name, "result" to result,
            "durationMs" to SystemClock.elapsedRealtime() - started,
        ))
    }

    private enum class RepairResult {
        NONE,
        LOCAL_READY,
        PROFILE_REQUESTED,
        HELD,
    }

    // Only the monitor enters here. Re-read all local resources after acquiring the process lock,
    // including authenticated SOCKS before deciding that HEV alone can be repaired.
    private suspend fun repair(id: Long, ticket: RecoveryCoordinator.Ticket, hint: Fault?, settings: AppSettings): RepairResult =
        stateMutex.withLock {
            if (!commands.isCurrent(id) || currentState != VpnConnectionState.RUNNING) return@withLock RepairResult.NONE
            val started = SystemClock.elapsedRealtime()
            val previous = currentSnapshot
            val local = try {
                val diagnosis = withTunnelDeadline(DISCONNECT_TIMEOUT_MS, ::resetStalledVpnProcess) {
                    nativeCall { Result.success(localFault(checkSocks = true)) }
                } ?: return@withLock RepairResult.NONE
                diagnosis.getOrThrow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NullSpaceLogger.w(applicationContext, TAG, "Не удалось проверить состояние туннеля", mapOf("code" to LogSanitizer.classifyFailureCode(e)))
                return@withLock RepairResult.NONE
            }
            val cause = local ?: hint?.takeIf { it == Fault.STALL || it == Fault.ROAMING }
                ?: return@withLock RepairResult.NONE
            val reusable = hevSession != null && activeEngine != null && activeConfigToRun != null &&
                activeSocksAuth?.port == activeSocksPort && activeSocksPort > 0
            var action = RecoveryCoordinator.action(cause, ticket.ready, reusable)
            synchronized(networkLock) {
                if (!recovery.valid(ticket)) {
                    if (local != null) signalLocalFailure(id)
                    return@withLock RepairResult.NONE
                }
                if (!commands.commit(id) {
                    if (action != Repair.WAIT && !budget.claim(cause, action, outage)) {
                        action = if (local == null) Repair.KEEP else Repair.HOLD
                    }
                    if (action == Repair.ENGINE || action == Repair.BRIDGE || action == Repair.PROFILE) {
                        outage.beginRepair(cause)
                        NullSpaceLogger.i(applicationContext, TAG, ConnectionHealth.RECONNECTING.title,
                            mapOf("cause" to cause.name, "action" to action.name, "op" to id))
                    }
                    if (action == Repair.ENGINE || action == Repair.BRIDGE) {
                        val sid = activeSessionId
                        alerts.show(ConnectionHealth.RECONNECTING, sid, settings) {
                            commands.isCurrent(id) && activeSessionId == sid
                        }
                        publishState(previous.copy(state = VpnConnectionState.STARTING, health = ConnectionHealth.RECONNECTING))
                    }
                }) return@withLock RepairResult.NONE
            }
            val timingStage = when (action) {
                Repair.BRIDGE -> TimingStage.BRIDGE_REPAIR
                Repair.ENGINE -> TimingStage.ENGINE_REPAIR
                Repair.PROFILE -> TimingStage.PROFILE_REPAIR
                Repair.HOLD, Repair.WAIT -> TimingStage.HOLD_TUN
                Repair.KEEP -> TimingStage.REPAIR_SKIPPED
            }
            VpnTiming.mark(id, timingStage, ticket.revision)
            when (action) {
                Repair.KEEP -> {
                    reportRecovery(ticket, cause, action, "LIMIT", started)
                    return@withLock RepairResult.NONE
                }
                Repair.HOLD, Repair.WAIT -> {
                    reportRecovery(ticket, cause, action, "BLOCKED", started)
                    val adaptiveActive = AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled && adaptiveSession.isSessionAdaptive
                    holdOrStop(
                        id = id,
                        message = "Локальный туннель недоступен",
                        recovery = if (adaptiveActive) null else newHeldRecovery(if (ticket.ready) recovery.link.id else null),
                        heldReason = if (adaptiveActive) {
                            if (action == Repair.WAIT) HeldReason.REPAIR_WAIT else HeldReason.REPAIR_HOLD
                        } else {
                            null
                        },
                    )
                    return@withLock RepairResult.HELD
                }
                Repair.PROFILE -> {
                    reportRecovery(ticket, cause, action, "REQUESTED", started)
                    requestStart(previous.profileId, expected = id, failoverTriedIds = outage.tried, isInternalReconnect = true, automatic = true)
                    return@withLock RepairResult.PROFILE_REQUESTED
                }
                else -> Unit
            }
            try {
                deadline(HOT_RELOAD_TIMEOUT_MS) {
                    val engine = checkNotNull(activeEngine)
                    synchronized(networkLock) { bridgeGeneration++ }
                    nativeCall { checkNotNull(hevSession).stop() }
                    if (action == Repair.ENGINE) {
                        engineLaunch = null
                        nativeCall { engine.stopChecked() }
                        activeEngine = null
                        ensureReady(id)
                        if (engine === xrayEngine) {
                            nativeCall { xrayEngine.registerDialerController({ fd -> protect(fd) }, activeBootstrapDns) }
                        }
                        ensureReady(id)
                        startEngine(engine, checkNotNull(activeConfigToRun), activeSocksPort, id)
                        waitForSocksPort(checkNotNull(activeSocksAuth), engine, timeoutMs = 3_000L)
                        VpnTiming.mark(id, TimingStage.SOCKS_AUTHENTICATED, ticket.revision)
                    }
                    coroutineContext.ensureActive()
                    VpnTiming.mark(id, TimingStage.HEV_STARTING, ticket.revision)
                    startBridge()
                    VpnTiming.mark(id, TimingStage.HEV_RUNNING, ticket.revision)
                    check(nativeCall { localFault(checkSocks = false) == null })
                }
                commands.commit(id) {
                    publishState(previous.copy(health = ConnectionHealth.CHECKING))
                }
                VpnTiming.mark(id, TimingStage.REPAIR_LOCAL_READY, ticket.revision)
                reportRecovery(ticket, cause, action, "LOCAL_READY", started)
                RepairResult.LOCAL_READY
            } catch (e: CancellationException) {
                // A manual successor owns rollback, under the same mutex.
                throw e
            } catch (_: Throwable) {
                VpnTiming.mark(id, TimingStage.REPAIR_FAILED, ticket.revision)
                reportRecovery(ticket, cause, action, "FAILED", started)
                var requestedProfile = false
                commands.commit(id) {
                    if (recovery.link.ready && budget.claimFull()) {
                        requestedProfile = true
                        requestStart(previous.profileId, expected = id, failoverTriedIds = outage.tried, isInternalReconnect = true, automatic = true)
                    } else {
                        val adaptiveActive = AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled && adaptiveSession.isSessionAdaptive
                        holdOrStop(
                            id = id,
                            message = "Не удалось восстановить туннель",
                            recovery = if (adaptiveActive) null else newHeldRecovery(this.recovery.link.takeIf { it.ready }?.id),
                            heldReason = if (adaptiveActive) {
                                if (!recovery.link.ready) HeldReason.REPAIR_WAIT else HeldReason.REPAIR_HOLD
                            } else {
                                null
                            },
                        )
                    }
                }
                if (requestedProfile) RepairResult.PROFILE_REQUESTED else RepairResult.HELD
            }
        }

    private fun ensureReady(id: Long) {
        if (!commands.isCurrent(id)) throw CancellationException()
        check(recovery.link.ready) { "Ожидание сети" }
    }

    /**
     * Readiness guard for adaptive internal switches (spec 8.2, A-12):
     * requires current command, no pending START/STOP, unchanged owner/session/live policy,
     * unchanged valid TUN descriptor & policy, unchanged eligible excluded-UID link,
     * and unchanged coordinator/ticket without LOCAL fault. Never reads disk under `networkLock`.
     */
    private fun ensureAdaptiveReady(id: Long, admission: AdaptiveAdmission<ParcelFileDescriptor>) {
        if (!commands.isCurrent(id)) throw CancellationException()
        val decision = admission.decision
        // All disk and ConnectivityManager I/O strictly outside networkLock.
        val hasPendingStart = commands.hasPendingStart()
        val latestCmdResult = runCatching { VpnIpc.readLatestCommand(applicationContext) }
        val latestCmd = latestCmdResult.getOrNull()
        val pendingStopId = if (latestCmdResult.isFailure) -1L else latestCmd?.takeIf { it.isStop }?.id
        val lastStartId = if (latestCmdResult.isFailure) Long.MAX_VALUE else latestCmd?.takeIf { !it.isStop }?.id
        val liveSettings = runCatching { NullSpaceStorage.readSettings(applicationContext) }.getOrNull()
        val tunMatches = tunInterface === admission.expectedTun &&
            tun.matchesCurrent(admission.expectedTunPolicy) { it.fileDescriptor.valid() }
        val tracker = checkNotNull(adaptiveLinkTracker) { "Отсутствует трекер сети UID" }
        val snap = tracker.snapshot()
        val physicalNetwork = synchronized(networkLock) {
            val matches = recovery === decision.coordinator &&
                recovery.valid(decision.ticket) &&
                recovery.revision == decision.token.ticketRevision &&
                observedPhysicalNetwork?.networkHandle == decision.expectedNetworkHandle
            if (matches) observedPhysicalNetwork else null
        }
        val liveEligibility = if (physicalNetwork != null) {
            tracker.evaluateLiveEligibility(physicalNetwork, decision.ticket)
        } else {
            AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
        }
        val rejection = decision.validatePostAdopt(
            AdaptivePostAdoptInput(
                hasPendingStart = hasPendingStart,
                pendingStopId = pendingStopId,
                lastStartId = lastStartId,
                liveSettings = liveSettings,
                session = adaptiveSession,
                adoptedOwnerEpoch = admission.adoptedOwnerEpoch,
                tunMatchesCurrent = tunMatches,
                trackerSnapshot = snap,
                physicalNetworkMatches = physicalNetwork != null,
                liveLinkEligibility = liveEligibility,
                nativeHy2Allowed = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
            ),
        )
        if (rejection != null) {
            if (rejection == AdaptiveSwitchRejection.POLICY_CHANGED) {
                liveSettings?.let { adaptiveSession.narrowPolicy(it) }
            }
            error("Адаптивное переключение прервано: ${rejection.name}")
        }
    }

    private fun unregisterUnderlyingNetworkCallback(keepAdaptiveTracker: Boolean = false) {
        if (!keepAdaptiveTracker) {
            unregisterAdaptiveLinkTracker()
        }
        val cb = synchronized(networkLock) {
            val old = networkCallback ?: return
            networkCallback = null
            observedPhysicalNetwork = null
            adaptiveLinkTracker?.updatePhysicalRoute(null)
            activeProbe?.cancel()
            activeProbe = null
            recovery = RecoveryCoordinator(SystemClock::elapsedRealtime)
            stallSignal = null
            old
        }
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }.onFailure { err ->
            NullSpaceLogger.w(applicationContext, "NET", "Ошибка unregisterNetworkCallback", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }
    }

    private suspend fun waitForSocksPort(auth: SocksCredentials, engine: ProxyCoreEngine, timeoutMs: Long) {
        if (engine is Hysteria2Engine) return engine.awaitReady(auth, timeoutMs)
        awaitAuthenticatedSocks(
            timeoutMs = timeoutMs,
            nowMs = SystemClock::elapsedRealtime,
            checkEngine = {
                if (!nativeCall { engine.isRunning() }) {
                    error("Ядро ${engine.name} остановилось во время запуска")
                }
            },
            authenticate = { Socks5Client.checkReady(auth, it) },
        )
    }

    private fun liveAppliedConfigDigest(): String? =
        if (tunInterface?.fileDescriptor?.valid() == true) tun.configDigest else null

    private fun liveAppliedProfileDigest(): String? =
        if (tunInterface?.fileDescriptor?.valid() == true) tun.profileDigest else null

    private fun publishState(snapshot: VpnStatusSnapshot) {
        val diagnostic = when (snapshot.state) {
            VpnConnectionState.RUNNING -> ConnectionDiagnostics.forSnapshot(snapshot.health, lastDiagnosticState)
            VpnConnectionState.STARTING -> ConnectionDiagnostics.forSnapshot(snapshot.health, ConnectionDiagnosticState.UNKNOWN)
            else -> null
        }
        val normalized = statePublisher.normalizeForMemory(
            snapshot = snapshot.copy(diagnosticStateName = diagnostic?.name),
            commandId = acceptedCommandId,
            servicePid = Process.myPid(),
            nowMs = System.currentTimeMillis(),
            previousUpdatedAtMs = currentSnapshot.updatedAtMs,
        )
        currentSnapshot = normalized
        if (BuildConfig.DEBUG) VpnTiming.monitor(normalized)
        statePublisher.enqueue(normalized)
    }

    private fun ensureNotificationChannel() {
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

    private fun buildNotification(statusText: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .setContentTitle("NullSpace VPN")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openNotificationIntent)
            .addAction(0, "Отключить", stopNotificationIntent)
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
        isForegroundService = true
    }

    private fun stopForegroundCompat() {
        isForegroundService = false
        stopForeground(STOP_FOREGROUND_REMOVE)
    }
}
