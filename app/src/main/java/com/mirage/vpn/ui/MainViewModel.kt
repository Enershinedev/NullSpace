package com.mirage.vpn.ui

import android.app.Application
import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.mirage.vpn.R
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.LatencyTester
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingScanMode
import com.mirage.vpn.core.PingScope
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.AutoUpdateScheduleCalc
import com.mirage.vpn.data.BackupManager
import com.mirage.vpn.data.BackupRestorePreview
import com.mirage.vpn.data.LibraryCommitPendingException
import com.mirage.vpn.data.LibraryEdit
import com.mirage.vpn.data.LibraryEffectsReconciler
import com.mirage.vpn.data.LibraryFileStore
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.LIVE_STATE_FRESH_MS
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.ServerSortMode
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.TrafficStatsSnapshot
import com.mirage.vpn.data.TrafficStatsUpdate
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnSession
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.BatchImportParser
import com.mirage.vpn.parser.BatchImportSummary
import com.mirage.vpn.parser.DeepLinkParser
import com.mirage.vpn.parser.FetchedSubscriptionProfiles
import com.mirage.vpn.parser.SubscriptionFetcher
import com.mirage.vpn.vpn.AutomaticSelectOutcome
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.NetworkMeasurementBoundary
import com.mirage.vpn.core.currentPingNetworkType
import com.mirage.vpn.vpn.ServerQualityStore
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.vpn.TunPolicyResolution
import com.mirage.vpn.vpn.TunnelConfigReconnectStatus
import com.mirage.vpn.vpn.VpnStateSync
import com.mirage.vpn.work.SubscriptionAutoUpdateScheduler
import com.mirage.vpn.work.SubscriptionAutoUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal const val TOGGLE_DEBOUNCE_MS = 350L

internal data class ManualImportOutcome(
    val closeDialog: Boolean,
    val remainingInput: String,
    val feedbackMessage: String?,
    val isError: Boolean,
)

internal fun buildManualImportOutcome(
    rawInput: String,
    result: com.mirage.vpn.data.BatchImportResult,
): ManualImportOutcome {
    val addedTotal = result.addedSubs + result.updatedSubs + result.addedManual
    val remaining = result.failedLines.joinToString("\n")
    return when {
        remaining.isEmpty() && !result.abortedByReset && result.recognized -> ManualImportOutcome(
            closeDialog = true,
            remainingInput = "",
            feedbackMessage = null,
            isError = false,
        )
        addedTotal > 0 && remaining.isNotEmpty() -> ManualImportOutcome(
            closeDialog = false,
            remainingInput = remaining,
            feedbackMessage = "Добавлено: $addedTotal. Исправьте оставшиеся строки и повторите. ${result.summary}",
            isError = false,
        )
        result.abortedByReset -> ManualImportOutcome(
            closeDialog = false,
            remainingInput = remaining.ifEmpty { rawInput },
            feedbackMessage = result.summary,
            isError = true,
        )
        !result.recognized -> ManualImportOutcome(
            closeDialog = false,
            remainingInput = rawInput,
            feedbackMessage = result.summary,
            isError = true,
        )
        result.skippedManual > 0 && remaining.isNotEmpty() -> ManualImportOutcome(
            closeDialog = false,
            remainingInput = remaining,
            feedbackMessage = result.summary,
            isError = true,
        )
        else -> ManualImportOutcome(
            closeDialog = false,
            remainingInput = rawInput,
            feedbackMessage = result.summary,
            isError = true,
        )
    }
}

internal fun isToggleStopState(state: VpnConnectionState): Boolean =
    state == VpnConnectionState.RUNNING || state == VpnConnectionState.STARTING

internal class ToggleClickGate(private val debounceMs: Long = TOGGLE_DEBOUNCE_MS) {
    var lastClickMs: Long = 0L
        private set

    private var hasRecordedClick: Boolean = false

    fun accept(nowMs: Long, isStop: Boolean = false): Boolean {
        if (isStop) {
            lastClickMs = nowMs
            hasRecordedClick = true
            return true
        }
        val elapsed = nowMs - lastClickMs
        if (hasRecordedClick && elapsed in 0L until debounceMs) return false
        lastClickMs = nowMs
        hasRecordedClick = true
        return true
    }
}

internal fun ActiveProbe.tunnelTestFailureLabel(): String = when {
    verdict == ProbeVerdict.LOCAL -> "Локальный туннель недоступен"
    result.exceptionOrNull() is SocketTimeoutException -> "Время ожидания истекло"
    result.exceptionOrNull() is UnknownHostException -> "Ошибка DNS"
    result.exceptionOrNull() is SSLException -> "Ошибка TLS"
    verdict == ProbeVerdict.TRANSPORT -> "Не удалось связаться с сервером"
    else -> "Не получен ожидаемый HTTPS-ответ"
}

enum class NullSpaceTab(val title: String, @DrawableRes val iconRes: Int) {
    HOME("Главная", R.drawable.ic_home),
    PICKER("Выбор профиля", R.drawable.ic_swap),
    LIBRARY("Подписки", R.drawable.ic_layers),
    // Old versions serialized the return destination from Logs as this enum.
    SERVERS("Подписки", R.drawable.ic_layers),
    SETTINGS("Настройки", R.drawable.ic_tab_settings),
    LOGS("Логи", R.drawable.ic_tab_logs),
}

internal val bottomTabs = listOf(NullSpaceTab.HOME, NullSpaceTab.SETTINGS)

internal fun restoredTab(name: String?): NullSpaceTab = when (val tab = NullSpaceTab.entries.find { it.name == name }) {
    NullSpaceTab.SERVERS, NullSpaceTab.LIBRARY -> NullSpaceTab.HOME
    null -> NullSpaceTab.HOME
    else -> tab
}

internal fun NullSpaceTab.backTarget(logsFrom: NullSpaceTab) = when (this) {
    NullSpaceTab.LOGS -> restoredTab(logsFrom.name)
    else -> NullSpaceTab.HOME
}

internal fun com.mirage.vpn.vpn.SelectionReason.shortTitleRu(): String = when (this) {
    com.mirage.vpn.vpn.SelectionReason.LOWEST_PING_NO_HISTORY -> "Самый быстрый по свежей проверке"
    com.mirage.vpn.vpn.SelectionReason.STABILITY_OVER_PING -> "Выбран за стабильность по истории"
    com.mirage.vpn.vpn.SelectionReason.FASTEST_STABLE -> "Быстрый и стабильный по истории"
    com.mirage.vpn.vpn.SelectionReason.ONLY_ELIGIBLE -> "Единственный доступный сервер"
    com.mirage.vpn.vpn.SelectionReason.FAVORITE_TIEBREAK -> "Избранный среди равных"
}

internal fun updateAutoSelectionDetailsForSnapshot(
    details: AutoSelectionDetails?,
    snapshot: VpnStatusSnapshot,
): AutoSelectionDetails? {
    if (details == null) return null
    if (snapshot.state == VpnConnectionState.RUNNING && snapshot.operationId > 0L) {
        if (!snapshot.profileId.isNullOrBlank() && snapshot.profileId != details.profileId) return null
        if (details.operationId != null && snapshot.operationId != details.operationId) return null
        if (details.operationId == null && snapshot.profileId == details.profileId) {
            return details.copy(operationId = snapshot.operationId)
        }
        return details
    }
    if (snapshot.state == VpnConnectionState.STOPPED && details.operationId != null) {
        return null
    }
    return details
}

internal data class AutoSelectionDetails(
    val profileId: String,
    val reason: com.mirage.vpn.vpn.SelectionReason,
    val hasSufficientHistory: Boolean,
    val checkedCount: Int,
    val totalCount: Int,
    val partialSearch: Boolean,
    val operationId: Long? = null,
) {
    fun visibleReason(historyEnabled: Boolean): com.mirage.vpn.vpn.SelectionReason? = when {
        !historyEnabled && (
            reason == com.mirage.vpn.vpn.SelectionReason.STABILITY_OVER_PING ||
                reason == com.mirage.vpn.vpn.SelectionReason.FASTEST_STABLE
            ) -> null
        else -> reason
    }
}

class MainViewModel(application: Application, private val savedState: SavedStateHandle) : AndroidViewModel(application) {

    private val appCtx = application
    internal val releaseChecks = ReleaseChecks(appCtx, viewModelScope)
    private val xrayEngine by lazy { XrayCoreEngine(appCtx) }

    var currentTab by mutableStateOf(restoredTab(savedState["screen"]))
        private set
    private val settingsEdits = SettingsEdits()
    val settings: AppSettings get() = settingsEdits.value
    internal val settingsSaveFailed: Boolean get() = settingsEdits.saveFailed
    internal val dnsDraftController = DnsDraftController()
    val dnsDraft: String get() = dnsDraftController.draft
    var subscriptions by mutableStateOf<List<SubscriptionGroup>>(emptyList())
        private set
    var profiles by mutableStateOf<List<VpnProfile>>(emptyList())
        private set
    var vpnState by mutableStateOf(VpnStatusSnapshot())
        private set
    var logs by mutableStateOf<List<String>>(emptyList())
        private set
    var isBusy by mutableStateOf(false)
        private set
    var isImporting by mutableStateOf(false)
        private set
    private val automaticConnection = AutomaticConnection()
    private val manualPingTracker = ManualPingTracker()
    private val pingProgressTracker = PingProgressTracker()
    val pingProgress: PingProgressSnapshot get() = pingProgressTracker.snapshot
    val isPinging: Boolean get() = manualPingTracker.isPinging || automaticConnection.isPinging
    val isAutoSelecting: Boolean get() = autoSelectJob?.isActive == true || automaticConnection.isPinging
    val testingProfileIds: Set<String> get() = manualPingTracker.testingProfileIds + automaticConnection.testingProfileIds
    private var activeManualPingSession: PingBatchWriter.Session? = null
    private var activeAutoPingSession: PingBatchWriter.Session? = null
    var tunnelLatency by mutableStateOf<String?>(null)
        private set
    private var activeTunnelTestJob: Job? = null
    val isTestingActiveTunnel: Boolean
        get() = tunnelLatency == "…" || activeTunnelTestJob?.isActive == true
    @Volatile
    private var libraryLoaded = false
    private val appliedSections = AppliedTunnelSections()
    internal val confirmedDns get() = settingsEdits.confirmed.dnsServer
    internal val reconnectSections get() = appliedSections.changed(
        vpnState, splitTunnelPolicyMonitor.resolution, settingsEdits.confirmed.hy2ViaXray,
    )
    internal val pendingTunReplacement get() = appliedSections.tunReplacementKind(
        vpnState, splitTunnelPolicyMonitor.resolution,
    )
    private val legacySessionTracker = LegacySessionTracker()
    private val splitTunnelPolicyMonitor = SplitTunnelPolicyMonitor(
        scope = viewModelScope,
        ioDispatcher = Dispatchers.IO,
        resolvePolicy = { target -> TunPolicy.resolve(appCtx, target) },
        onResolved = { confirmed, policy ->
            appliedSections.observe(vpnState, policy, confirmed.hy2ViaXray)
            legacySessionTracker.onResolvedPolicy(confirmed, policy)
        },
    )
    internal val tunnelConfigReconnectStatus: TunnelConfigReconnectStatus
        get() = VpnStateSync.evaluateTunnelConfigReconnect(
            snapshot = vpnState,
            confirmedSettings = settingsEdits.confirmed,
            tunPolicyResolution = splitTunnelPolicyMonitor.resolution,
            refreshInFlight = splitTunnelPolicyMonitor.refreshInFlight,
            fallbackConfigChanged = legacySessionTracker.isTunnelConfigChanged(
                snapshot = vpnState,
                confirmedSettings = settingsEdits.confirmed,
                resolution = splitTunnelPolicyMonitor.resolution,
            ),
        )
    val invalidSplitTunnelMessage: String?
        get() = if (vpnState.state == VpnConnectionState.RUNNING &&
            tunnelConfigReconnectStatus == TunnelConfigReconnectStatus.INVALID_INCLUDE
        ) {
            (splitTunnelPolicyMonitor.resolution as? TunPolicyResolution.InvalidInclude)?.message
                ?: TunPolicy.EMPTY_INCLUDE_ERROR
        } else {
            null
        }
    private val needsVpnReconnectState = derivedStateOf {
        VpnStateSync.needsVpnReconnect(
            snapshot = vpnState,
            confirmedSettings = settingsEdits.confirmed,
            fallbackConfigChanged = legacySessionTracker.isTunnelConfigChanged(
                snapshot = vpnState,
                confirmedSettings = settingsEdits.confirmed,
                resolution = splitTunnelPolicyMonitor.resolution,
            ),
            profiles = profiles,
            tunPolicyResolution = splitTunnelPolicyMonitor.resolution,
            refreshInFlight = splitTunnelPolicyMonitor.refreshInFlight,
            fallbackProfileChanged = legacySessionTracker.isProfileConfigChanged(
                snapshot = vpnState,
                confirmedSettings = settingsEdits.confirmed,
                profiles = profiles,
            ),
        )
    }
    val needsVpnReconnect: Boolean
        get() = needsVpnReconnectState.value
    private val hasPendingReconnectOrFixState = derivedStateOf {
        needsVpnReconnect || invalidSplitTunnelMessage != null
    }
    val hasPendingReconnectOrFix: Boolean
        get() = hasPendingReconnectOrFixState.value
    val needsBaseReturn: Boolean
        get() = VpnStateSync.needsBaseReturnAction(vpnState, settingsEdits.confirmed)
    var trafficStats by mutableStateOf(TrafficStatsSnapshot())
        private set
    var uiNotice by mutableStateOf<String?>(null)
        private set
    internal var lastAutoSelectionDetails by mutableStateOf<AutoSelectionDetails?>(null)
        private set
    var suggestAutoAfterImport by mutableStateOf(false)
        private set
    internal var backupRestorePreview by mutableStateOf<BackupRestorePreview?>(null)
        private set
    internal var pendingDeepLinkImport by mutableStateOf<com.mirage.vpn.parser.DeepLinkPreview?>(null)
        private set
    internal var backupInProgress by mutableStateOf(false)
        private set

    var lastToggleClickMs by mutableLongStateOf(0L)
        private set

    private var pingJob: Job? = null
    private var autoSelectJob: Job? = null
    private var logReloadJob: Job? = null
    private var logsDirty = true
    private var lastCatchupCheckMs = 0L

    private val writes = Mutex()
    private val vpnStateConsumer = com.mirage.vpn.vpn.VpnStateConsumer()
    private var foregroundActive = false
    private var observingTraffic = false
    private var observingLogs = false
    private var lastStateRequestMs = 0L
    private var lastLoadedLibrarySig: String? = null
    private val errors = CoroutineExceptionHandler { _, error ->
        viewModelScope.launch {
            showMessage(LogSanitizer.safeUiErrorMessage(error, "Не удалось выполнить операцию"))
        }
    }
    private val libraryEdits = LibraryEdits(
        write = { transform -> editLibrary(pendingStopSession = null, transform = transform) },
        activeSession = { vpnState.activeSession() },
        stopSession = { VpnIpc.stopVpnSession(appCtx, it) },
        onFailure = {
            NullSpaceLogger.w(appCtx, "UI", "Не удалось сохранить библиотеку", mapOf("code" to LogSanitizer.classifyFailureCode(it)))
            showMessage("Не удалось сохранить изменения в списке серверов и подписок. Повторите попытку.")
        },
        onCommitPending = {
            NullSpaceLogger.w(appCtx, "UI", "Применение изменений библиотеки не завершено", mapOf("code" to LogSanitizer.classifyFailureCode(it)))
            showMessage("Изменения записаны, но применение не завершено. Повторите действие или перезапустите приложение.")
        },
        writeForDelete = { session, transform -> editLibrary(pendingStopSession = session, transform = transform) },
        stopSessionWithAck = { session ->
            withContext(Dispatchers.IO) {
                VpnIpc.stopVpnSessionWithAck(appCtx, session)
            }
        },
        onDeleteEffectResult = { opId, clearStopSession ->
            if (opId != null) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        NullSpaceStorage.updatePendingEffects(appCtx) { list ->
                            list.map { effect ->
                                if (effect.operationId == opId) {
                                    effect.copy(
                                        stopSession = if (clearStopSession) null else effect.stopSession,
                                        notifyLibraryUpdated = false,
                                    )
                                } else {
                                    effect
                                }
                            }
                        }
                    }
                }
            }
        },
    )

    private val pingBatchWriter = PingBatchWriter(
        scope = viewModelScope,
        persistBatch = { batch, testedProfiles ->
            operationResult {
                editLibrary {
                    SubscriptionManager.applyPingResults(
                        state = it,
                        results = batch,
                        testedProfiles = testedProfiles,
                        expectedHy2ViaXray = settings.hy2ViaXray,
                    )
                }.after.profiles
            }
        },
        onPersistFailureWithContext = { err, afterCancel, timedOut ->
            NullSpaceLogger.w(
                appCtx,
                "Ping",
                if (timedOut) "Истёк срок сохранения пакета результатов пинга" else "Не удалось сохранить пакет результатов пинга",
                mapOf("code" to LogSanitizer.classifyFailureCode(err), "afterCancel" to afterCancel, "timedOut" to timedOut),
            )
            // При отмене не перезаписываем сообщения следующего запроса, но всегда согласуем UI с диском.
            if (!afterCancel) {
                if (err is LibraryCommitPendingException) {
                    showMessage("Результаты проверки записаны, но применение не завершено. Повторите попытку или перезапустите приложение.")
                } else {
                    showMessage("Не удалось сохранить часть результатов проверки")
                }
            }
            onLibraryBroadcastReceived()
        },
    )

    private val manualSelectionPersister = ManualSelectionPersister(
        writes = writes,
        settingsEdits = settingsEdits,
        ioDispatcher = Dispatchers.IO,
        persistOnIo = { profileId, canCommit, onCommittedOnDisk ->
            NullSpaceStorage.selectManualProfileForStart(appCtx, profileId, canCommit, onCommittedOnDisk)
        },
        onMessage = ::showMessage,
        onFailure = { err ->
            NullSpaceLogger.w(appCtx, "UI", "Не удалось сохранить выбранный сервер", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
            showMessage("Не удалось сохранить выбранный сервер")
        },
    )

    internal suspend fun persistProfileSelectionForStart(
        profileId: String,
        canCommit: () -> Boolean,
    ): Boolean = manualSelectionPersister.commitForStart(profileId, canCommit) is ManualSelectOutcome.Committed

    private val automaticSelectionPersister = AutomaticSelectionPersister(
        writes = writes,
        settingsEdits = settingsEdits,
        automaticConnection = automaticConnection,
        ioDispatcher = Dispatchers.IO,
        isStillCurrentOnMain = { generation ->
            cancelAutoSelectionIfStopped()
            automaticConnection.isCurrent(generation)
        },
        isStillCurrentOnIo = { generation ->
            automaticConnection.isCurrentThreadSafe(generation, VpnIpc.latestStopRequest.value)
        },
        readCurrentBoundaryOnMain = {
            NetworkMeasurementBoundary(
                pingContext = FailoverPingContext(currentPingNetworkType(appCtx), settings.hy2ViaXray),
            )
        },
        persistOnIo = { candidate, currentBoundary, canCommit ->
            NullSpaceStorage.selectAutomaticProfile(appCtx, candidate, currentBoundary, canCommit)
        },
        persistOnIoWithCommitHook = { candidate, currentBoundary, canCommit, onCommittedOnDisk ->
            NullSpaceStorage.selectAutomaticProfile(appCtx, candidate, currentBoundary, canCommit, onCommittedOnDisk)
        },
        persistOnIoWithLiveBoundary = { candidate, readCurrentBoundary, canCommit, onCommittedOnDisk ->
            NullSpaceStorage.selectAutomaticProfile(appCtx, candidate, readCurrentBoundary, canCommit, onCommittedOnDisk)
        },
        onMessage = ::showMessage,
        onFailure = { err ->
            NullSpaceLogger.w(appCtx, "UI", "Не удалось сохранить выбранный сервер", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
            showMessage("Не удалось сохранить выбранный сервер")
        },
    )

    suspend fun awaitSaved(): Boolean = writes.withLock { !settingsSaveFailed }

    internal fun currentResetGeneration(): Long? =
        if (libraryLoaded) settingsEdits.confirmedResetGeneration else null

    internal fun useSavedSettings() {
        viewModelScope.launch {
            writes.withLock {
                settingsEdits.acknowledgeFailure()
                dnsDraftController.syncFromConfirmed(settingsEdits.confirmed.dnsServer, force = true)
            }
        }
    }

    private fun onConfirmedSettingsUpdated(saved: AppSettings, forcePolicyRefresh: Boolean = false) {
        libraryLoaded = true
        splitTunnelPolicyMonitor.onConfirmedSettings(saved, forceRefresh = forcePolicyRefresh)
        val resolvedPolicy = (splitTunnelPolicyMonitor.resolution as? TunPolicyResolution.Resolved)?.policy
        legacySessionTracker.onLibraryLoaded(vpnState, saved, profiles, resolvedPolicy)
    }

    private fun confirmSettings(saved: AppSettings, forceDnsSync: Boolean = false, forcePolicyRefresh: Boolean = false) {
        settingsEdits.confirm(saved)
        dnsDraftController.syncFromConfirmed(settingsEdits.confirmed.dnsServer, force = forceDnsSync)
        onConfirmedSettingsUpdated(saved, forcePolicyRefresh = forcePolicyRefresh)
    }

    private fun commitDnsPayload(payload: DnsCommitPayload?) {
        if (payload == null) return
        val commitRevision = dnsDraftController.lastSubmittedEditRevision
        val current = settings
        if (current.dnsServer == payload.dnsServer && current.dnsCustomSet == payload.dnsCustomSet) return
        updateSettingsInternal(
            updated = current.copy(
                dnsServer = payload.dnsServer,
                dnsCustomSet = payload.dnsCustomSet,
            ),
            dnsCommitRevision = commitRevision,
        )
    }

    fun onDnsDraftChanged(raw: String) {
        dnsDraftController.onInputChanged(raw)
    }

    fun onDnsPresetSelected(presetDns: String) {
        commitDnsPayload(dnsDraftController.selectPreset(presetDns))
    }

    fun onDnsResetToDefault() {
        commitDnsPayload(dnsDraftController.resetToDefault())
    }

    fun onDnsDebounceElapsed() {
        commitDnsPayload(dnsDraftController.onDebounceElapsed())
    }

    fun onDnsDone() {
        commitDnsPayload(dnsDraftController.onDone())
    }

    fun onDnsLeaveScreen(isConfigurationChange: Boolean) {
        commitDnsPayload(dnsDraftController.onLeaveScreen(isConfigurationChange))
    }

    private fun saveChange(
        updated: AppSettings,
        dnsCommitRevision: Long? = null,
        onSaved: suspend (previous: AppSettings, saved: AppSettings) -> Unit = { _, _ -> },
        action: () -> AppSettings,
    ) {
        val revision = settingsEdits.stage(updated)
        viewModelScope.launch(errors) {
            writes.withLock {
                val previous = settingsEdits.confirmed
                val result = settingsEdits.save(revision) { withContext(Dispatchers.IO) { action() } }
                result.onFailure {
                    NullSpaceLogger.w(appCtx, "UI", "Не удалось сохранить настройки", mapOf("code" to LogSanitizer.classifyFailureCode(it)))
                    if (dnsCommitRevision != null) {
                        dnsDraftController.onCommitResult(
                            revision = dnsCommitRevision,
                            confirmedDnsServer = settingsEdits.confirmed.dnsServer,
                            success = false,
                        )
                    } else {
                        dnsDraftController.syncFromConfirmed(settingsEdits.confirmed.dnsServer, force = false)
                    }
                    if (it is LibraryCommitPendingException) {
                        showMessage("Изменения настроек записаны, но применение не завершено. Повторите попытку или перезапустите приложение.")
                    }
                }
                result.onSuccess {
                    if (dnsCommitRevision != null) {
                        dnsDraftController.onCommitResult(
                            revision = dnsCommitRevision,
                            confirmedDnsServer = it.dnsServer,
                            success = true,
                        )
                    } else {
                        dnsDraftController.syncFromConfirmed(it.dnsServer, force = false)
                    }
                    onConfirmedSettingsUpdated(it)
                    onSaved(previous, it)
                }
            }
        }
    }

    private suspend fun editLibrary(
        pendingStopSession: VpnSession? = null,
        recordLibraryUpdatedEffect: Boolean = false,
        canCommitBeforeMarker: (() -> Boolean)? = null,
        transform: (LibraryState) -> LibraryState,
    ): LibraryEdit = writes.withLock {
        val committedOnDisk = java.util.concurrent.atomic.AtomicReference<LibraryEdit?>(null)
        val saved = try {
            withContext(Dispatchers.IO) {
                NullSpaceStorage.editLibrary(
                    context = appCtx,
                    pendingStopSession = pendingStopSession,
                    recordLibraryUpdatedEffect = recordLibraryUpdatedEffect,
                    canCommitBeforeMarker = canCommitBeforeMarker,
                    transform = transform,
                ).also { committedOnDisk.set(it) }
            }
        } catch (cancelled: CancellationException) {
            committedOnDisk.get()?.let { committed ->
                applyCommittedLibraryEdit(committed)
                if (recordLibraryUpdatedEffect && committed.changed) {
                    completeLibraryUpdatedEffect(committed.operationId)
                }
            }
            throw cancelled
        }
        applyCommittedLibraryEdit(saved)
        if (recordLibraryUpdatedEffect && saved.changed) {
            completeLibraryUpdatedEffect(saved.operationId)
        }
        saved
    }

    private fun computeLibraryDiskSignature(): String {
        val dir = appCtx.filesDir
        val noBackup = appCtx.noBackupFilesDir
        val stamp = com.mirage.vpn.data.AdaptiveLibraryStamp.read(noBackup).orEmpty()
        val p = java.io.File(dir, "profiles.json")
        val s = java.io.File(dir, "subscriptions.json")
        val c = java.io.File(dir, "settings.json")
        val m = java.io.File(dir, ".library.commit")
        val e = java.io.File(dir, ".library.effects.json")
        return "$stamp|${p.length()}:${p.lastModified()}|${s.length()}:${s.lastModified()}|${c.length()}:${c.lastModified()}|${m.exists()}|${e.exists()}:${e.length()}"
    }

    private fun applyCommittedLibraryEdit(saved: LibraryEdit) {
        subscriptions = saved.after.subscriptions
        profiles = saved.after.profiles
        val committed = saved.committedSettings
            ?: settingsEdits.confirmed.copy(selectedProfileId = saved.after.selectedProfileId)
        settingsEdits.confirm(committed)
        onConfirmedSettingsUpdated(committed)
        lastLoadedLibrarySig = null
    }

    private suspend fun completeLibraryUpdatedEffect(operationId: String?) {
        withContext(NonCancellable + Dispatchers.IO) {
            VpnIpc.notifyLibraryUpdated(appCtx)
            if (operationId != null) {
                runCatching {
                    NullSpaceStorage.updatePendingEffects(appCtx) { list ->
                        list.map { effect ->
                            if (effect.operationId == operationId) {
                                effect.copy(notifyLibraryUpdated = false)
                            } else {
                                effect
                            }
                        }
                    }
                }
            }
        }
    }

    init {
        viewModelScope.launch {
            VpnIpc.latestStopRequest.collect {
                cancelAutoSelectionIfStopped()
            }
        }
        onLibraryBroadcastReceived()
        refreshVpnState()
    }

    fun consumeNotice() {
        uiNotice = null
    }

    fun showMessage(msg: String) {
        uiNotice = msg
    }

    private val toggleClickGate = ToggleClickGate()

    fun markToggleClick(nowMs: Long, isStop: Boolean = false): Boolean {
        val accepted = toggleClickGate.accept(nowMs, isStop = isStop)
        if (accepted) lastToggleClickMs = toggleClickGate.lastClickMs
        return accepted
    }

    private fun syncTrafficObservation() {
        val shouldObserveTraffic = foregroundActive && currentTab == NullSpaceTab.HOME
        val shouldObserveLogs = foregroundActive && currentTab == NullSpaceTab.LOGS
        if (shouldObserveTraffic != observingTraffic || shouldObserveLogs != observingLogs) {
            observingTraffic = shouldObserveTraffic
            observingLogs = shouldObserveLogs
            NullSpaceLogger.setUiLogBroadcastEnabled(shouldObserveLogs)
            VpnIpc.requestStateSync(
                appCtx,
                observeTraffic = shouldObserveTraffic,
                observeLogs = shouldObserveLogs,
            )
        }
    }

    fun selectTab(destination: NullSpaceTab) {
        val tab = restoredTab(destination.name)
        if (currentTab == NullSpaceTab.SETTINGS && tab != NullSpaceTab.SETTINGS) {
            onDnsLeaveScreen(isConfigurationChange = false)
        }
        savedState["screen"] = tab.name
        currentTab = tab
        syncTrafficObservation()
        if (tab == NullSpaceTab.LOGS && (logsDirty || logs.isEmpty())) {
            scheduleLogReload(immediate = true)
        }
    }

    fun refreshVpnState() {
        val revision = vpnStateConsumer.revision
        requestLiveState()
        viewModelScope.launch(errors) {
            val snapshot = withContext(Dispatchers.IO) { VpnStateSync.reconcile(appCtx).snapshot }
            val outcome = vpnStateConsumer.onReconcileResult(revision, snapshot)
            if (outcome.changed) applyVpnState(outcome.snapshot)
        }
    }

    private fun requestLiveState() {
        lastStateRequestMs = SystemClock.elapsedRealtime()
        VpnIpc.requestStateSync(
            appCtx,
            observeTraffic = true.takeIf { observingTraffic },
            observeLogs = observingLogs,
        )
    }

    fun pollVpnState() {
        if (!observingTraffic || vpnState.state == VpnConnectionState.STOPPED) return
        if (System.currentTimeMillis() - vpnState.updatedAtMs >= LIVE_STATE_FRESH_MS) {
            refreshVpnState()
        } else if (SystemClock.elapsedRealtime() - lastStateRequestMs >= 9_000L) {
            requestLiveState()
        }
    }

    fun onResumeSync() {
        releaseChecks.setForeground(true)
        foregroundActive = true
        observingTraffic = currentTab == NullSpaceTab.HOME
        observingLogs = currentTab == NullSpaceTab.LOGS
        NullSpaceLogger.setUiLogBroadcastEnabled(observingLogs)
        logsDirty = true
        splitTunnelPolicyMonitor.onResume()
        refreshVpnState()
        onLibraryBroadcastReceived()
        viewModelScope.launch(errors) {
            val freshSettings = writes.withLock {
                withContext(Dispatchers.IO) {
                    NullSpaceStorage.readSettings(appCtx)
                }
            }
            withContext(Dispatchers.IO) {
                runCatching {
                    SubscriptionAutoUpdateScheduler.syncScheduleAwaiting(
                        context = appCtx,
                        settings = freshSettings,
                        forceReschedule = false,
                    )
                }
            }
            if (freshSettings.autoUpdateEnabled) {
                val now = System.currentTimeMillis()
                if (now - lastCatchupCheckMs > 30_000L && AutoUpdateScheduleCalc.isOverdue(freshSettings, now)) {
                    lastCatchupCheckMs = now
                    SubscriptionAutoUpdater.runAutoUpdate(appCtx, trigger = "app_open_catchup")
                }
            }
        }
        if (currentTab == NullSpaceTab.LOGS && logsDirty) {
            scheduleLogReload(immediate = true)
        }
    }

    fun onPauseSync() {
        releaseChecks.setForeground(false)
        foregroundActive = false
        observingTraffic = false
        observingLogs = false
        NullSpaceLogger.setUiLogBroadcastEnabled(false)
        VpnIpc.requestStateSync(appCtx, observeTraffic = false, observeLogs = false)
    }

    var packageRevision by mutableLongStateOf(0L)
        private set

    fun onPackageChanged(packageName: String?) {
        packageRevision++
        splitTunnelPolicyMonitor.onPackageChanged(packageName)
    }

    internal fun onStateChangedBroadcast(parsed: VpnIpc.ParsedVpnSnapshot?) {
        val outcome = vpnStateConsumer.onBroadcast(parsed)
        if (com.mirage.vpn.BuildConfig.DEBUG) {
            com.mirage.vpn.vpn.VpnTiming.monitor(outcome.snapshot, received = true, refresh = parsed?.requiresRefresh != false)
        }
        if (outcome.changed) {
            applyVpnState(outcome.snapshot)
        }
        if (outcome.shouldRequestSync) {
            if (parsed == null) {
                refreshVpnState()
            } else {
                requestLiveState()
            }
        }
    }

    internal fun onTrafficStatsBroadcast(update: TrafficStatsUpdate?) {
        if (observingTraffic && update?.matches(vpnState) == true) {
            trafficStats = update.stats
        }
    }

    fun onLogsBroadcastReceived() {
        logsDirty = true
        if (foregroundActive && currentTab == NullSpaceTab.LOGS) {
            scheduleLogReload(immediate = false)
        }
    }

    fun onLibraryBroadcastReceived() {
        viewModelScope.launch(errors) {
            writes.withLock {
                // Skip full JSON deserialization on resume/broadcast when disk stamp, sizes,
                // mtimes, and commit/effects markers are completely unchanged (PERF-05).
                val diskSigBefore = withContext(Dispatchers.IO) { computeLibraryDiskSignature() }
                if (libraryLoaded && lastLoadedLibrarySig != null && diskSigBefore == lastLoadedLibrarySig &&
                    diskSigBefore.endsWith("|false|false:0")
                ) {
                    return@withLock
                }
                val loaded = try {
                    withContext(Dispatchers.IO) {
                        NullSpaceStorage.readLibrary(appCtx)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: LibraryCommitPendingException) {
                    lastLoadedLibrarySig = null
                    NullSpaceLogger.w(appCtx, "UI", "Не удалось завершить чтение незавершённой библиотеки", mapOf("code" to LogSanitizer.classifyFailureCode(e)))
                    showMessage("Изменения ещё не применены. Повторите попытку.")
                    return@withLock
                }
                val (subs, profs, freshSettings) = loaded
                subscriptions = subs
                profiles = profs
                confirmSettings(freshSettings)
                reconcilePendingLibraryEffectsLocked()
                // Only cache the signature if disk did not mutate concurrently during readLibrary() (REV-06).
                val diskSigAfter = withContext(Dispatchers.IO) { computeLibraryDiskSignature() }
                lastLoadedLibrarySig = if (diskSigAfter == diskSigBefore && diskSigAfter.endsWith("|false|false:0")) {
                    diskSigAfter
                } else {
                    null
                }
            }
        }
    }

    private suspend fun reconcilePendingLibraryEffectsLocked() {
        val report = withContext(Dispatchers.IO) {
            val reconciler = LibraryEffectsReconciler(
                store = NullSpaceStorage.libraryStore,
                filesDir = appCtx.filesDir,
                noBackupDir = appCtx.noBackupFilesDir,
                resetHistory = { gen ->
                    com.mirage.vpn.vpn.adaptive.StrategyHistoryStore(appCtx.noBackupFilesDir)
                        .clearAndAdvanceReset(gen)
                },
                syncSchedule = { latestSettings ->
                    val expectedFp = LibraryFileStore.scheduleFingerprint(latestSettings)
                    val synced = SubscriptionAutoUpdateScheduler.syncRestoredSchedule(appCtx, latestSettings)
                    NullSpaceStorage.updateSettings(appCtx) { current ->
                        if (LibraryFileStore.scheduleFingerprint(current) == expectedFp) {
                            current.copy(nextAutoUpdateMs = synced.nextAutoUpdateMs)
                        } else {
                            current
                        }
                    }
                    true
                },
                notifyLibraryUpdated = {
                    VpnIpc.notifyLibraryUpdated(appCtx)
                    true
                },
                notifyMonitorChanged = {
                    appCtx.sendBroadcast(
                        android.content.Intent(VpnIpc.ACTION_MONITOR_CHANGED).setPackage(appCtx.packageName),
                    )
                    true
                },
                handleDeleteStop = { session ->
                    com.mirage.vpn.data.DeleteSessionStopPolicy.execute(
                        targetSession = session,
                        readActiveSessionStrict = {
                            runCatching { NullSpaceStorage.readVpnState(appCtx, strict = true).activeSession() }
                        },
                        readProfilesStrict = {
                            runCatching { NullSpaceStorage.readProfilesStrict(appCtx) }
                        },
                        sendStopWithAck = { target ->
                            VpnIpc.stopVpnSessionWithAck(appCtx, target)
                        },
                    )
                },
            )
            reconciler.reconcile()
        }
        if (report.effectsReadFailed) {
            NullSpaceLogger.w(
                appCtx,
                "UI",
                "Не удалось прочитать журнал отложенных действий библиотеки",
                mapOf("reason" to (report.effectsReadErrorReason?.name ?: "UNKNOWN")),
            )
        }
        if (report.processedOperations > 0) {
            val freshSettings = withContext(Dispatchers.IO) {
                runCatching { NullSpaceStorage.readSettings(appCtx) }.getOrNull()
            }
            if (freshSettings != null) {
                confirmSettings(freshSettings)
            }
        }
    }

    private fun applyVpnState(snapshot: VpnStatusSnapshot) {
        val previous = vpnState
        val newSession = previous.servicePid != snapshot.servicePid || previous.operationId != snapshot.operationId
        val hasTunnel = snapshot.state == VpnConnectionState.RUNNING && snapshot.socksPort > 0
        vpnState = snapshot
        cancelAutoSelectionIfStopped()
        lastAutoSelectionDetails = updateAutoSelectionDetailsForSnapshot(lastAutoSelectionDetails, snapshot)
        if (!hasTunnel || newSession) {
            tunnelLatency = null
            trafficStats = TrafficStatsSnapshot()
        }
        if (observingTraffic && hasTunnel &&
            (newSession || previous.state != VpnConnectionState.RUNNING || previous.socksPort == 0)
        ) requestLiveState()
        val resolvedPolicy = (splitTunnelPolicyMonitor.resolution as? TunPolicyResolution.Resolved)?.policy
        appliedSections.observe(snapshot, resolvedPolicy, settingsEdits.confirmed.hy2ViaXray)
        legacySessionTracker.onVpnState(
            snapshot = snapshot,
            confirmedSettings = settingsEdits.confirmed,
            profiles = profiles,
            libraryLoaded = libraryLoaded,
            resolvedPolicy = resolvedPolicy,
        )
        if (snapshot.state == VpnConnectionState.RUNNING &&
            (previous.state != VpnConnectionState.RUNNING || newSession) &&
            libraryLoaded
        ) {
            splitTunnelPolicyMonitor.onConfirmedSettings(settingsEdits.confirmed, forceRefresh = true)
        }
    }

    private fun scheduleLogReload(immediate: Boolean) {
        logReloadJob?.cancel()
        logReloadJob = viewModelScope.launch(errors) {
            if (!immediate) {
                delay(200L)
            }
            val recent = withContext(Dispatchers.IO) {
                NullSpaceLogger.readRecentLines(appCtx)
            }
            logs = recent
            logsDirty = false
        }
    }

    // Hold the snapshot across rotation while Android's document picker is open.
    var exportLines: List<String>? = null

    fun clearLogs() {
        logs = emptyList()
        logsDirty = false
        viewModelScope.launch(Dispatchers.IO + errors) {
            NullSpaceLogger.clear(appCtx)
        }
    }

    fun migrateLegacyAppearance(accent: Int, amoled: Boolean, onPersisted: () -> Unit = {}) {
        val safeAccent = accent.coerceIn(0, 3)
        saveChange(
            settings.copy(accent = safeAccent, amoled = amoled),
            onSaved = { _, _ -> onPersisted() },
        ) {
            NullSpaceStorage.updateSettings(appCtx) { it.copy(accent = safeAccent, amoled = amoled) }
        }
    }

    fun updateSettings(updated: AppSettings) {
        updateSettingsInternal(updated, dnsCommitRevision = null)
    }

    private fun updateSettingsInternal(updated: AppSettings, dnsCommitRevision: Long?) {
        val base = settings
        saveChange(updated, dnsCommitRevision = dnsCommitRevision, onSaved = ::applySavedSettings) {
            NullSpaceStorage.updateSettings(appCtx) { latest ->
                SettingsMergePolicy.applyIntent(base = base, updated = updated, latest = latest)
            }
        }
    }

    fun resetAdaptiveHistory() {
        viewModelScope.launch {
            writes.withLock {
                operationResult {
                    withContext(Dispatchers.IO) {
                        NullSpaceStorage.resetAdaptiveHistoryChecked(appCtx)
                    }
                }.onSuccess { outcome ->
                    settingsEdits.confirm(outcome.settings)
                    onConfirmedSettingsUpdated(outcome.settings)
                    appCtx.sendBroadcast(
                        android.content.Intent(VpnIpc.ACTION_MONITOR_CHANGED).setPackage(appCtx.packageName),
                    )
                    if (outcome.historyCleared) {
                        showMessage("История стратегий сброшена")
                    } else {
                        NullSpaceLogger.w(appCtx, "UI", "Поколение сброса обновлено, но файл истории не удалён")
                        showMessage("Поколение сброса обновлено, но не удалось очистить файл истории. Повторите попытку.")
                    }
                }.onFailure {
                    NullSpaceLogger.w(appCtx, "UI", "Не удалось сбросить историю стратегий")
                    showMessage("Не удалось сбросить историю")
                }
            }
        }
    }

    private suspend fun applySavedSettings(prev: AppSettings, updated: AppSettings) {
        val autoUpdateChanged =
            updated.autoUpdateEnabled != prev.autoUpdateEnabled ||
                updated.autoUpdateMode != prev.autoUpdateMode ||
                updated.autoUpdateIntervalMinutes != prev.autoUpdateIntervalMinutes ||
                updated.autoUpdateDailyHour != prev.autoUpdateDailyHour ||
                updated.autoUpdateDailyMinute != prev.autoUpdateDailyMinute

        val monitorChanged =
            updated.monitorEnabled != prev.monitorEnabled ||
                updated.checkIntervalSec != prev.checkIntervalSec ||
                updated.adaptiveMonitoring != prev.adaptiveMonitoring ||
                updated.notifyLoss != prev.notifyLoss ||
                updated.notifyRecovery != prev.notifyRecovery ||
                updated.autoFailoverEnabled != prev.autoFailoverEnabled ||
                updated.adaptiveRecovery != prev.adaptiveRecovery ||
                updated.adaptiveRemember != prev.adaptiveRemember ||
                updated.adaptiveOtherGroups != prev.adaptiveOtherGroups ||
                updated.adaptiveCarrierHint != prev.adaptiveCarrierHint ||
                updated.adaptiveExperiments != prev.adaptiveExperiments ||
                updated.adaptiveConsentVersion != prev.adaptiveConsentVersion ||
                updated.adaptiveDualSlotConsent != prev.adaptiveDualSlotConsent ||
                updated.adaptiveAutoNativeHy2Consent != prev.adaptiveAutoNativeHy2Consent ||
                updated.adaptiveExperimentsConsent != prev.adaptiveExperimentsConsent ||
                updated.adaptiveResetGeneration != prev.adaptiveResetGeneration

        if (monitorChanged) {
            appCtx.sendBroadcast(android.content.Intent(VpnIpc.ACTION_MONITOR_CHANGED).setPackage(appCtx.packageName))
        }
        if (autoUpdateChanged) {
            val expectedFp = LibraryFileStore.scheduleFingerprint(updated)
            operationResult {
                withContext(Dispatchers.IO) {
                    val scheduled = SubscriptionAutoUpdateScheduler.syncScheduleAwaiting(appCtx, updated)
                    NullSpaceStorage.updateSettings(appCtx) { latest ->
                        if (LibraryFileStore.scheduleFingerprint(latest) == expectedFp) {
                            latest.copy(nextAutoUpdateMs = scheduled.nextAutoUpdateMs)
                        } else {
                            latest
                        }
                    }
                }
            }.onSuccess { saved ->
                settingsEdits.confirm(saved)
                onConfirmedSettingsUpdated(saved)
            }.onFailure {
                NullSpaceLogger.w(appCtx, "UI", "Не удалось обновить расписание подписок", mapOf("code" to LogSanitizer.classifyFailureCode(it)))
                showMessage("Не удалось обновить расписание подписок")
            }
        }
    }

    fun selectProfile(profile: VpnProfile) {
        cancelAutoSelection()
        lastAutoSelectionDetails = null
        suggestAutoAfterImport = false
        saveSelectedProfile(profile)
    }

    fun selectAutoMode(groupId: String? = null) {
        cancelAutoSelection()
        lastAutoSelectionDetails = null
        suggestAutoAfterImport = false
        val cleanGroupId = groupId?.trim()?.ifBlank { null }
        saveChange(
            updated = settings.copy(
                selectionMode = com.mirage.vpn.data.ServerSelectionMode.AUTO,
                autoSelectGroupId = cleanGroupId,
            ),
        ) {
            NullSpaceStorage.selectAutoMode(appCtx, cleanGroupId)
        }
    }

    fun dismissAutoSuggestion() {
        suggestAutoAfterImport = false
    }

    private fun saveSelectedProfile(profile: VpnProfile, onSaved: () -> Unit = {}) {
        saveChange(
            updated = settings.copy(
                selectedProfileId = profile.id,
                selectionMode = com.mirage.vpn.data.ServerSelectionMode.MANUAL,
                autoSelectGroupId = null,
            ),
            onSaved = { _, _ -> onSaved() },
        ) {
            NullSpaceStorage.selectProfile(appCtx, profile.id)
        }
    }

    private suspend fun commitLibraryState(transform: (LibraryState) -> LibraryState): Result<LibraryEdit> =
        libraryEdits.commit(transform)

    fun toggleProfileFavorite(profile: VpnProfile) {
        viewModelScope.launch(errors) {
            commitLibraryState { SubscriptionManager.toggleProfileFavorite(it, profile.id) }
        }
    }

    fun renameProfile(profile: VpnProfile, newName: String) {
        viewModelScope.launch(errors) {
            val saved = commitLibraryState { SubscriptionManager.renameProfile(it, profile.id, newName) }
            if (saved.getOrNull()?.changed == true) {
                NullSpaceLogger.i(appCtx, "UI", "Сервер переименован", mapOf("profileId" to profile.id))
            }
        }
    }

    fun deleteProfile(profile: VpnProfile) {
        viewModelScope.launch(errors) {
            libraryEdits.delete({ SubscriptionManager.deleteProfile(it, profile.id) }) {
                NullSpaceLogger.i(appCtx, "UI", "Сервер удалён", mapOf("profileId" to profile.id))
                showMessage("Сервер удалён")
            }
        }
    }

    fun toggleSubscriptionCollapsed(group: SubscriptionGroup) {
        viewModelScope.launch(errors) {
            commitLibraryState { SubscriptionManager.toggleSubscriptionCollapsed(it, group.id) }
        }
    }

    fun toggleSubscriptionFavorite(group: SubscriptionGroup) {
        viewModelScope.launch(errors) {
            commitLibraryState { SubscriptionManager.toggleSubscriptionFavorite(it, group.id) }
        }
    }

    fun renameSubscription(group: SubscriptionGroup, newName: String) {
        viewModelScope.launch(errors) {
            val saved = commitLibraryState { SubscriptionManager.renameSubscription(it, group.id, newName) }
            if (saved.getOrNull()?.changed == true) {
                NullSpaceLogger.i(appCtx, "Sub", "Подписка переименована", mapOf("subId" to group.id))
            }
        }
    }

    fun deleteSubscription(group: SubscriptionGroup) {
        viewModelScope.launch(errors) {
            libraryEdits.delete({ SubscriptionManager.deleteSubscription(it, group.id) }) {
                NullSpaceLogger.i(appCtx, "Sub", "Подписка удалена", mapOf("subId" to group.id))
                showMessage("Подписка удалена")
            }
        }
    }

    fun setSubscriptionSort(group: SubscriptionGroup, mode: ServerSortMode) {
        viewModelScope.launch(errors) {
            commitLibraryState { SubscriptionManager.setSubscriptionSortMode(it, group.id, mode) }
        }
    }

    internal fun importBatch(rawInput: String, onOutcome: ((ManualImportOutcome) -> Unit)? = null) {
        if (isImporting || isBusy) return
        val wasLibraryEmpty = profiles.isEmpty()
        isImporting = true
        isBusy = true
        viewModelScope.launch(errors) {
            try {
                val result = com.mirage.vpn.data.SubscriptionBatchImporter.run(
                    rawInput = rawInput,
                    parseInput = { input -> withContext(Dispatchers.IO) { BatchImportParser.parse(input) } },
                    readSettings = { NullSpaceStorage.readSettings(appCtx) },
                    readSubscriptions = { NullSpaceStorage.readSubscriptions(appCtx) },
                    ioDispatcher = Dispatchers.IO,
                    fetchUrl = { url ->
                        withContext(Dispatchers.IO) {
                            SubscriptionFetcher.fetchAndParseCancellable(
                                url = url,
                                context = appCtx,
                            )
                        }
                    },
                    editLibrary = { canCommitBeforeMarker, transform ->
                        editLibrary(
                            recordLibraryUpdatedEffect = true,
                            canCommitBeforeMarker = canCommitBeforeMarker,
                            transform = transform,
                        )
                    },
                    onUnrecognized = { parsedBatch ->
                        NullSpaceLogger.w(
                            appCtx,
                            "Sub",
                            "Импорт не распознан",
                            mapOf("invalidLines" to parsedBatch.invalidLines, "unsupportedLines" to parsedBatch.unsupportedLines),
                        )
                    },
                    onUrlFetchFailed = { err ->
                        NullSpaceLogger.e(
                            appCtx,
                            "Sub",
                            "Ошибка загрузки подписки",
                            mapOf("code" to LogSanitizer.classifyFailureCode(err)),
                        )
                    },
                )
                if (wasLibraryEmpty &&
                    (result.addedSubs > 0 || result.addedManual > 0) &&
                    settings.selectedProfileId == null &&
                    settings.selectionMode == com.mirage.vpn.data.ServerSelectionMode.MANUAL
                ) {
                    suggestAutoAfterImport = true
                }
                val outcome = buildManualImportOutcome(rawInput, result)
                showMessage(result.summary)
                onOutcome?.invoke(outcome)
            } catch (error: CancellationException) {
                throw error
            } catch (e: LibraryCommitPendingException) {
                NullSpaceLogger.w(appCtx, "Sub", "Применение импортированной библиотеки не завершено", mapOf("code" to LogSanitizer.classifyFailureCode(e)))
                val msg = "Импорт записан, но применение изменений не завершено. Повторите попытку или перезапустите приложение."
                showMessage(msg)
                onOutcome?.invoke(
                    ManualImportOutcome(
                        closeDialog = false,
                        remainingInput = rawInput,
                        feedbackMessage = msg,
                        isError = true,
                    ),
                )
            } catch (t: Throwable) {
                NullSpaceLogger.e(appCtx, "Sub", "Сбой пакетного импорта", mapOf("code" to LogSanitizer.classifyFailureCode(t)))
                val msg = "Ошибка импорта. Проверьте формат и повторите попытку."
                showMessage(msg)
                onOutcome?.invoke(
                    ManualImportOutcome(
                        closeDialog = false,
                        remainingInput = rawInput,
                        feedbackMessage = msg,
                        isError = true,
                    ),
                )
            } finally {
                isImporting = false
                isBusy = false
            }
        }
    }

    fun refreshSingleSubscription(group: SubscriptionGroup) {
        if (group.url.isBlank()) return
        val expectedResetGeneration = settings.adaptiveResetGeneration
        viewModelScope.launch(errors) {
            isBusy = true
            try {
                val parsedCount = com.mirage.vpn.data.SubscriptionRefreshCoordinator.run(
                    group = group,
                    expectedResetGeneration = expectedResetGeneration,
                    fetchSubscription = { url ->
                        withContext(Dispatchers.IO) {
                            SubscriptionFetcher.fetchAndParseCancellable(
                                url = url,
                                context = appCtx,
                            )
                        }
                    },
                    readCurrentResetGeneration = { NullSpaceStorage.readSettings(appCtx).adaptiveResetGeneration },
                    editLibrary = { canCommitBeforeMarker, transform ->
                        editLibrary(
                            recordLibraryUpdatedEffect = true,
                            canCommitBeforeMarker = canCommitBeforeMarker,
                            transform = transform,
                        )
                    },
                )
                NullSpaceLogger.i(appCtx, "Sub", "Подписка обновлена", mapOf("subId" to group.id, "count" to parsedCount))
                showMessage("Обновлено серверов: $parsedCount")
            } catch (error: CancellationException) {
                throw error
            } catch (e: LibraryCommitPendingException) {
                NullSpaceLogger.w(
                    appCtx,
                    "Sub",
                    "Применение обновлённой подписки не завершено",
                    mapOf("subId" to group.id, "code" to LogSanitizer.classifyFailureCode(e)),
                )
                showMessage("Обновление подписки записано, но применение не завершено. Повторите попытку или перезапустите приложение.")
            } catch (err: Throwable) {
                NullSpaceLogger.e(
                    appCtx,
                    "Sub",
                    "Ошибка обновления подписки",
                    mapOf("subId" to group.id, "code" to LogSanitizer.classifyFailureCode(err)),
                )
                showMessage(SubscriptionFetcher.safeUserMessage(err, fallback = "Ошибка обновления подписки"))
            } finally {
                isBusy = false
            }
        }
    }

    private suspend fun saveProbeQuality(
        results: Map<String, PingProbeResult>,
        tested: Map<String, VpnProfile>,
        saved: List<VpnProfile>,
        scanSettings: AppSettings,
    ) {
        if (!scanSettings.qualityDiagnosticsEnabled) return
        withContext(Dispatchers.IO) {
            ServerQualityStore(appCtx.noBackupFilesDir).recordScan(results, tested, saved, scanSettings, settings)
        }
    }

    fun dismissPingSummary() {
        pingProgressTracker.dismiss()
    }

    fun startPartialUrlTest(scope: PingScope, mode: PingScanMode = PingScanMode.FAST) {
        val current = profiles
        val targets = when (scope) {
            PingScope.All -> current
            is PingScope.Subscription -> current.filter { it.subscriptionId == scope.groupId }
            is PingScope.Single -> current.filter { it.id == scope.profileId }
            PingScope.UnreachableOnly -> current.filter { it.pingStatus == PingStatus.INCONCLUSIVE }
            PingScope.InconclusiveOnly -> {
                val retryIds = pingProgressTracker.retryIds()
                current.filter { it.id in retryIds }
            }
            PingScope.Favorites -> current.filter { it.isFavorite }
        }
        startUrlTest(targets, mode, scope)
    }

    private fun startUrlTest(
        targets: List<VpnProfile>,
        mode: PingScanMode = PingScanMode.FAST,
        scope: PingScope = PingScope.All,
    ) {
        if (targets.isEmpty()) {
            showMessage("Нет серверов для проверки")
            return
        }
        cancelAutoSelection()
        if (pingJob?.isActive == true) {
            NullSpaceLogger.i(appCtx, "Ping", "Перезапуск URL-теста: отмена предыдущего")
            activeManualPingSession?.stopAcceptingAndFlushAsync()
            activeManualPingSession = null
            pingJob?.cancel()
        }
        val runId = manualPingTracker.begin()
        pingProgressTracker.begin(runId = runId, totalCount = targets.size, mode = mode, scope = scope)
        val scanSettings = settings
        val testedProfiles = targets.associateBy { it.id }
        val batchSession = pingBatchWriter.openSession(testedProfiles)
        activeManualPingSession = batchSession
        val job = viewModelScope.launch(errors, start = CoroutineStart.LAZY) {
            try {
                NullSpaceLogger.i(
                    appCtx,
                    "Ping",
                    "Старт URL-теста",
                    mapOf("count" to targets.size, "mode" to mode.name),
                )
                val results = LatencyTester.testProfilesWithMode(
                    context = appCtx,
                    xrayEngine = xrayEngine,
                    profiles = targets,
                    settings = scanSettings,
                    mode = mode,
                    maxConcurrency = if (mode == PingScanMode.DEEP) 3 else 2,
                    onProfileStarting = { ids ->
                        manualPingTracker.updateTestingProfiles(runId, started = ids)
                    },
                    onBatchResult = { batch ->
                        if (manualPingTracker.isCurrent(runId)) {
                            manualPingTracker.updateTestingProfiles(runId, finished = batch.keys)
                            pingProgressTracker.onBatchResult(runId, batch)
                            batchSession.accept(batch)
                        }
                    },
                    onRetryBatchResult = { retryBatch ->
                        if (manualPingTracker.isCurrent(runId)) {
                            manualPingTracker.updateTestingProfiles(runId, finished = retryBatch.keys)
                            pingProgressTracker.onBatchResult(runId, retryBatch)
                            batchSession.accept(retryBatch)
                        }
                    },
                    onPhaseChange = { phase ->
                        if (manualPingTracker.isCurrent(runId) && phase != com.mirage.vpn.core.PingBatchPhase.COMPLETED) {
                            pingProgressTracker.onPhaseChange(runId, phase)
                        }
                    },
                )
                val saved = batchSession.finishAndFlush(results)
                if (saved == null) {
                    pingProgressTracker.fail(runId, "Не удалось сохранить часть результатов проверки")
                } else {
                    saveProbeQuality(results, testedProfiles, saved, scanSettings)
                    pingProgressTracker.complete(runId, results)
                }
            } catch (error: CancellationException) {
                batchSession.stopAcceptingAndFlushAsync()
                pingProgressTracker.cancel(runId)
                NullSpaceLogger.i(appCtx, "Ping", "URL-тест отменён пользователем", mapOf("count" to targets.size))
                throw error
            } catch (t: Throwable) {
                batchSession.stopAcceptingAndFlushAsync()
                val safeMsg = LogSanitizer.safeUiErrorMessage(t, "Ошибка URL-теста")
                pingProgressTracker.fail(runId, safeMsg)
                NullSpaceLogger.e(
                    appCtx,
                    "Ping",
                    "Ошибка URL-теста",
                    mapOf("count" to targets.size, "code" to LogSanitizer.classifyFailureCode(t)),
                )
                showMessage(safeMsg)
            } finally {
                if (activeManualPingSession === batchSession) {
                    activeManualPingSession = null
                }
                manualPingTracker.finish(runId)
                if (pingJob === coroutineContext[Job]) {
                    pingJob = null
                }
            }
        }
        pingJob = job
        job.start()
    }

    fun startDeepProfileTest(profile: VpnProfile) {
        if (pingJob?.isActive == true || autoSelectJob?.isActive == true) return
        val current = profiles.firstOrNull { it.id == profile.id } ?: return
        if (current.pingStatus != PingStatus.INCONCLUSIVE) return
        val probeSettings = settings
        if (current.protocol == ProfileProtocol.HYSTERIA2 && !probeSettings.hy2ViaXray) return
        pingProgressTracker.dismiss()
        val runId = manualPingTracker.begin(setOf(current.id))
        val job = viewModelScope.launch(errors, start = CoroutineStart.LAZY) {
            try {
                val result = LatencyTester.testProfileDeep(appCtx, xrayEngine, current, probeSettings)
                val probeContext = coroutineContext
                editLibrary {
                    probeContext.ensureActive()
                    SubscriptionManager.applyPingResults(
                        state = it,
                        results = mapOf(current.id to result),
                        testedProfiles = mapOf(current.id to current),
                        expectedHy2ViaXray = settings.hy2ViaXray,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: LibraryCommitPendingException) {
                NullSpaceLogger.w(appCtx, "Ping", "Применение результата глубокой проверки не завершено", mapOf("code" to LogSanitizer.classifyFailureCode(error)))
                showMessage("Результат проверки записан, но применение не завершено. Повторите попытку или перезапустите приложение.")
                onLibraryBroadcastReceived()
            } catch (error: Exception) {
                showMessage(LogSanitizer.safeUiErrorMessage(error, "Не удалось выполнить глубокую проверку"))
            } finally {
                manualPingTracker.finish(runId)
                if (pingJob === coroutineContext[Job]) {
                    pingJob = null
                }
            }
        }
        pingJob = job
        job.start()
    }

    fun cancelUrlTest() {
        val cancelledAutoSelection = cancelAutoSelection()
        val hadManual = pingJob?.isActive == true || manualPingTracker.isPinging
        if (hadManual) {
            activeManualPingSession?.stopAcceptingAndFlushAsync()
            activeManualPingSession = null
            val job = pingJob
            pingJob = null
            pingProgressTracker.cancel()
            manualPingTracker.cancel()
            job?.cancel()
            showMessage("Проверка остановлена")
        } else if (cancelledAutoSelection) {
            showMessage("Проверка остановлена")
        }
    }

    fun testActiveTunnel() {
        val port = vpnState.socksPort
        if (vpnState.state != VpnConnectionState.RUNNING || port <= 0 || isTestingActiveTunnel) return
        val session = vpnState.activeSession() ?: return
        tunnelLatency = "…"
        activeTunnelTestJob = viewModelScope.launch(errors) {
            try {
                val probe = LatencyTester.testActiveSocks5(appCtx, port)
                if (vpnState.activeSession() != session || vpnState.socksPort != port) return@launch
                tunnelLatency = probe.result.fold(
                    onSuccess = { ms ->
                        NullSpaceLogger.i(appCtx, "Ping", "URL-тест активного туннеля", mapOf("ms" to ms))
                        "$ms мс"
                    },
                    onFailure = {
                        probe.tunnelTestFailureLabel().also { label ->
                            NullSpaceLogger.w(appCtx, "Ping", "Сбой URL-теста туннеля", mapOf("type" to label))
                        }
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (vpnState.activeSession() != session || vpnState.socksPort != port) return@launch
                NullSpaceLogger.w(appCtx, "Ping", "Исключение при URL-тесте", mapOf("type" to error.javaClass.simpleName))
                tunnelLatency = "Не удалось выполнить проверку"
            } finally {
                if (activeTunnelTestJob === coroutineContext[Job]) {
                    activeTunnelTestJob = null
                }
            }
        }
    }

    internal val pendingConnection: AutomaticConnection.Request? get() = automaticConnection.pending

    fun cancelAutoSelection(): Boolean {
        lastAutoSelectionDetails = null
        val cancelled = automaticConnection.cancel()
        cancelAutoSelectionJob()
        return cancelled
    }

    private fun cancelAutoSelectionJob() {
        activeAutoPingSession?.stopAcceptingAndFlushAsync()
        activeAutoPingSession = null
        val job = autoSelectJob
        autoSelectJob = null
        job?.cancel()
    }

    fun cancelUnclaimedAutoSelection() {
        if (automaticConnection.claimed == null) cancelAutoSelection()
    }

    private fun cancelAutoSelectionIfStopped() {
        if (automaticConnection.cancelIfStopped(vpnState.state, VpnIpc.latestStopRequest.value)) cancelAutoSelectionJob()
    }

    internal fun claimConnection(request: AutomaticConnection.Request): Boolean {
        cancelAutoSelectionIfStopped()
        return automaticConnection.claim(request)
    }

    internal fun currentAutomaticStart(): AutomaticConnection.Request? {
        cancelAutoSelectionIfStopped()
        return automaticConnection.claimed
    }

    internal fun finishAutomaticStart(request: AutomaticConnection.Request): Boolean {
        cancelAutoSelectionIfStopped()
        return automaticConnection.finishStart(request)
    }

    internal fun verifyAutomaticRequest(
        request: AutomaticConnection.Request,
    ): com.mirage.vpn.vpn.CandidateVerificationResult {
        val candidate = request.candidate
            ?: return com.mirage.vpn.vpn.CandidateVerificationResult.Rejected(
                com.mirage.vpn.vpn.CandidateRejectionReason.RESULT_STALE,
            )
        val observer = automaticConnection.currentRouteObserver(request.generation)
            ?: return com.mirage.vpn.vpn.CandidateVerificationResult.Rejected(
                com.mirage.vpn.vpn.CandidateRejectionReason.NETWORK_CHANGED,
            )
        val currentBoundary = NetworkMeasurementBoundary.fromSnapshot(
            snapshot = observer.observe(),
            hy2ViaXray = settings.hy2ViaXray,
        )
        return com.mirage.vpn.vpn.AutomaticStartVerification.verifyForSelection(
            profiles = profiles,
            settings = settings,
            candidate = candidate,
            currentBoundary = currentBoundary,
        )
    }

    internal fun isAutomaticRequestCurrentForCommitOnIo(
        request: AutomaticConnection.Request,
    ): Boolean {
        val stopId = VpnIpc.latestStopRequest.value
        if (!automaticConnection.isClaimedCurrentThreadSafe(request, stopId)) return false
        val candidate = request.candidate ?: return false
        val observer = automaticConnection.currentRouteObserverThreadSafe(request.generation, stopId)
            ?: return false
        val currentBoundary = NetworkMeasurementBoundary.fromSnapshot(
            snapshot = observer.observe(),
            hy2ViaXray = candidate.boundary.pingContext.hy2ViaXray,
        )
        return currentBoundary.isSameRouteAs(candidate.boundary) &&
            currentBoundary.pingContext.routeStability != com.mirage.vpn.core.PingRouteStability.ROUTE_CHANGED
    }

    fun autoSelectFastest(fromAutoMode: Boolean = false) {
        if (pingJob?.isActive == true || vpnState.state == VpnConnectionState.STOPPING) return
        val currentProfiles = if (fromAutoMode || settings.selectionMode == com.mirage.vpn.data.ServerSelectionMode.AUTO) {
            when (val intent = com.mirage.vpn.vpn.ServerSelectionPolicy.resolveConnectIntent(profiles, subscriptions, settings)) {
                is com.mirage.vpn.vpn.ConnectIntent.AutoSelect -> intent.candidates
                is com.mirage.vpn.vpn.ConnectIntent.SelectionUnavailable -> {
                    showMessage("Выбранная группа недоступна. Выберите сервер вручную или сбросьте «Авто»")
                    return
                }
                com.mirage.vpn.vpn.ConnectIntent.EmptyLibrary -> {
                    showMessage("Нет серверов для автовыбора")
                    return
                }
                is com.mirage.vpn.vpn.ConnectIntent.ManualProfile,
                com.mirage.vpn.vpn.ConnectIntent.NeedsSelectionOrAuto,
                -> com.mirage.vpn.vpn.FailoverSelector.inSelectedGroup(profiles, settings.selectedProfileId)
            }
        } else {
            com.mirage.vpn.vpn.FailoverSelector.inSelectedGroup(profiles, settings.selectedProfileId)
        }
        if (currentProfiles.isEmpty()) {
            showMessage("Нет серверов для автовыбора")
            return
        }
        cancelAutoSelection()
        pingProgressTracker.dismiss()
        val generation = automaticConnection.begin(vpnState.state, VpnIpc.latestStopRequest.value)
        val scanSettings = settings
        val hy2ViaXrayAtStart = scanSettings.hy2ViaXray
        val job = viewModelScope.launch(errors, start = CoroutineStart.LAZY) {
            var batchSession: PingBatchWriter.Session? = null
            try {
                val routeTracker = com.mirage.vpn.core.PingNetworkTracker(appCtx)
                if (!automaticConnection.attachRouteTracker(generation, routeTracker, routeTracker)) {
                    return@launch
                }
                val currentBoundary: () -> NetworkMeasurementBoundary = {
                    NetworkMeasurementBoundary.fromSnapshot(
                        snapshot = routeTracker.observe(),
                        hy2ViaXray = hy2ViaXrayAtStart,
                    )
                }
                val qualityScorer = if (scanSettings.qualityDiagnosticsEnabled) {
                    withContext(Dispatchers.IO) { ServerQualityStore(appCtx.noBackupFilesDir).load() }
                } else null
                val findResult = automaticConnection.findFastestTieredResult(
                    id = generation,
                    profiles = currentProfiles,
                    boundary = currentBoundary,
                    qualityScorer = qualityScorer,
                    test = { candidates ->
                        val session = pingBatchWriter.openSession(candidates.associateBy { it.id })
                        batchSession = session
                        activeAutoPingSession = session
                        LatencyTester.testProfilesWithMode(
                            context = appCtx,
                            xrayEngine = xrayEngine,
                            profiles = candidates,
                            settings = scanSettings,
                            mode = PingScanMode.FAST,
                            maxConcurrency = 2,
                            onProfileStarting = { ids ->
                                automaticConnection.updateTestingProfiles(generation, started = ids)
                            },
                            onBatchResult = { batch ->
                                if (automaticConnection.isCurrent(generation)) {
                                    automaticConnection.updateTestingProfiles(generation, finished = batch.keys)
                                    session.accept(batch)
                                }
                            },
                            routeObserver = routeTracker,
                        )
                    },
                    apply = { results, tested ->
                        cancelAutoSelectionIfStopped()
                        coroutineContext.ensureActive()
                        val saved = checkNotNull(batchSession).finishAndFlush(results).orEmpty()
                        saveProbeQuality(results, tested, saved, scanSettings)
                        saved
                    },
                )
                coroutineContext.ensureActive()
                cancelAutoSelectionIfStopped()
                if (!automaticConnection.isCurrent(generation)) return@launch
                when (findResult) {
                    is AutomaticFindResult.Selected -> {
                        val outcome = automaticSelectionPersister.commitAndPublish(
                            generation = generation,
                            candidate = findResult.candidate,
                            partialCoverage = if (findResult.partialSearch) {
                                findResult.checkedCount to findResult.totalCount
                            } else null,
                            readCurrentBoundary = currentBoundary,
                        )
                        if (outcome is AutomaticSelectOutcome.Committed && automaticConnection.isCurrent(generation)) {
                            val reason = findResult.decisionReason ?: findResult.candidate.decisionReason
                            if (reason != null) {
                                lastAutoSelectionDetails = AutoSelectionDetails(
                                    profileId = outcome.profile.id,
                                    reason = reason,
                                    hasSufficientHistory = findResult.hasSufficientHistory,
                                    checkedCount = findResult.checkedCount,
                                    totalCount = findResult.totalCount,
                                    partialSearch = findResult.partialSearch,
                                )
                            }
                        } else if (outcome is AutomaticSelectOutcome.Rejected && automaticConnection.isCurrent(generation)) {
                            val msg = if (outcome.reason == com.mirage.vpn.vpn.CandidateRejectionReason.NETWORK_CHANGED) {
                                "Сеть изменилась во время проверки, повторите автовыбор"
                            } else {
                                "Выбранный сервер изменился, повторите автовыбор"
                            }
                            showMessage(msg)
                        }
                    }
                    AutomaticFindResult.NetworkChanged -> {
                        showMessage("Сеть изменилась во время проверки, повторите автовыбор")
                    }
                    AutomaticFindResult.Offline -> showMessage("Нет доступа к сети")
                    AutomaticFindResult.NoReachable -> {
                        showMessage("Подходящий сервер не найден. Повторите поиск или выберите вручную")
                    }
                    AutomaticFindResult.Cancelled -> Unit
                }
            } catch (error: CancellationException) {
                batchSession?.stopAcceptingAndFlushAsync()
                throw error
            } finally {
                if (activeAutoPingSession === batchSession) {
                    activeAutoPingSession = null
                }
                automaticConnection.finishSelection(generation)
                if (autoSelectJob === coroutineContext[Job]) {
                    autoSelectJob = null
                }
            }
        }
        autoSelectJob = job
        job.start()
    }

    fun exportBackup(writeText: suspend (String) -> Unit) {
        if (backupInProgress || backupRestorePreview != null) return
        backupInProgress = true
        viewModelScope.launch(errors) {
            try {
                val (groups, entries, savedSettings) = writes.withLock {
                    withContext(Dispatchers.IO) { NullSpaceStorage.readLibrary(appCtx) }
                }
                val json = withContext(Dispatchers.Default) {
                    BackupManager.exportToJson(savedSettings, groups, entries)
                }
                writeText(json)
                NullSpaceLogger.i(appCtx, "Backup", "Резервная копия экспортирована", mapOf("profiles" to entries.size, "subs" to groups.size))
                showMessage("Резервная копия сохранена")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(LogSanitizer.safeUiErrorMessage(e, "Ошибка экспорта резервной копии"))
            } finally {
                backupInProgress = false
            }
        }
    }

    internal fun importBackup(openInput: () -> InputStream?) {
        if (backupInProgress || backupRestorePreview != null) return
        backupInProgress = true
        viewModelScope.launch(errors) {
            try {
                val payload = withContext(Dispatchers.IO) {
                    val input = checkNotNull(openInput()) { "Не удалось открыть резервную копию" }
                    input.use(BackupManager::readBackup)
                }
                backupRestorePreview = BackupRestorePreview(payload)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(LogSanitizer.safeUiErrorMessage(e, "Не удалось прочитать резервную копию"))
            } finally {
                backupInProgress = false
            }
        }
    }

    internal fun finishBackupRestore(preview: BackupRestorePreview, confirmed: Boolean) {
        if (backupRestorePreview !== preview) return
        backupRestorePreview = null
        val payload = preview.finish(confirmed) ?: return
        backupInProgress = true
        viewModelScope.launch(errors) {
            try {
                writes.withLock {
                    val edit = try {
                        withContext(Dispatchers.IO) {
                            NullSpaceStorage.editLibrary(appCtx, replacementSettings = payload.settings) {
                                LibraryState(payload.subscriptions, payload.profiles, payload.settings.selectedProfileId)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: LibraryCommitPendingException) {
                        NullSpaceLogger.w(appCtx, "Backup", "Применение восстановленной библиотеки не завершено", mapOf("code" to LogSanitizer.classifyFailureCode(e)))
                        showMessage("Резервная копия записана, но применение не завершено. Повторите попытку или перезапустите приложение.")
                        return@withLock
                    } catch (e: Exception) {
                        NullSpaceLogger.w(appCtx, "Backup", "Не удалось завершить запись библиотеки", mapOf("code" to LogSanitizer.classifyFailureCode(e)))
                        showMessage("Не удалось сохранить подписки и профили")
                        return@withLock
                    }
                    val restored = edit.after
                    val committedSettings = edit.committedSettings ?: payload.settings.copy(
                        selectedProfileId = restored.selectedProfileId,
                        adaptiveRecovery = false,
                        adaptiveOtherGroups = false,
                        adaptiveCarrierHint = false,
                        adaptiveExperiments = false,
                        adaptiveConsentVersion = 0,
                        adaptiveDualSlotConsent = false,
                        adaptiveAutoNativeHy2Consent = false,
                        adaptiveExperimentsConsent = false,
                    )
                    subscriptions = restored.subscriptions
                    profiles = restored.profiles
                    confirmSettings(committedSettings, forceDnsSync = true, forcePolicyRefresh = true)
                    settingsEdits.acknowledgeFailure()
                    cancelAutoSelection()
                    val reconnectReason = ReconnectTargetPolicy.evaluateRestoreWhileActive(vpnState, restored.profiles)
                    VpnIpc.notifyLibraryUpdated(appCtx)
                    appCtx.sendBroadcast(
                        android.content.Intent(VpnIpc.ACTION_MONITOR_CHANGED).setPackage(appCtx.packageName),
                    )
                    edit.operationId?.let { opId ->
                        withContext(Dispatchers.IO) {
                            runCatching {
                                NullSpaceStorage.updatePendingEffects(appCtx) { list ->
                                    list.map { effect ->
                                        if (effect.operationId == opId) {
                                            effect.copy(
                                                notifyLibraryUpdated = false,
                                                notifyMonitorChanged = false,
                                            )
                                        } else {
                                            effect
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val summary = "Восстановлено групп: ${restored.subscriptions.size}, профилей: ${restored.profiles.size}"
                    val issues = mutableListOf<String>()
                    ReconnectTargetPolicy.restoreReconnectHint(reconnectReason)?.let { issues += it }
                    if (!edit.historyCleared) {
                        NullSpaceLogger.w(appCtx, "Backup", "Не удалось очистить файл истории стратегий после восстановления")
                        issues += "Не удалось очистить файл истории стратегий."
                    }
                    val expectedFp = LibraryFileStore.scheduleFingerprint(committedSettings)
                    try {
                        val updated = withContext(Dispatchers.IO) {
                            val synced = SubscriptionAutoUpdateScheduler.syncRestoredSchedule(appCtx, committedSettings)
                            val saved = NullSpaceStorage.updateSettings(appCtx) { latest ->
                                if (LibraryFileStore.scheduleFingerprint(latest) == expectedFp) {
                                    latest.copy(nextAutoUpdateMs = synced.nextAutoUpdateMs)
                                } else {
                                    latest
                                }
                            }
                            edit.operationId?.let { opId ->
                                runCatching {
                                    NullSpaceStorage.updatePendingEffects(appCtx) { list ->
                                        list.map { effect ->
                                            if (effect.operationId == opId) {
                                                effect.copy(syncSchedule = false, scheduleFingerprint = null)
                                            } else {
                                                effect
                                            }
                                        }
                                    }
                                }
                            }
                            saved
                        }
                        settingsEdits.confirm(updated)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        NullSpaceLogger.w(appCtx, "Backup", "Не удалось синхронизировать расписание автообновления", mapOf("code" to LogSanitizer.classifyFailureCode(e)))
                        issues += "Не удалось синхронизировать расписание автообновления."
                    }
                    NullSpaceLogger.i(
                        appCtx,
                        "Backup",
                        "Резервная копия восстановлена",
                        mapOf("profiles" to restored.profiles.size, "groups" to restored.subscriptions.size),
                    )
                    showMessage(if (issues.isEmpty()) summary else "$summary. ${issues.joinToString(" ")}")
                }
            } finally {
                backupInProgress = false
            }
        }
    }

    fun requestDeepLinkImport(rawUri: String?) {
        val preview = DeepLinkParser.parseForConfirmation(rawUri) ?: return
        selectTab(NullSpaceTab.HOME)
        pendingDeepLinkImport = preview
    }

    internal fun confirmDeepLinkImport(preview: com.mirage.vpn.parser.DeepLinkPreview) {
        if (pendingDeepLinkImport !== preview) return
        pendingDeepLinkImport = null
        NullSpaceLogger.i(appCtx, "UI", "Импорт по Deep Link", mapOf("scheme" to preview.scheme))
        importBatch(preview.payload)
    }

    fun dismissDeepLinkImport() {
        pendingDeepLinkImport = null
    }

    fun handleDeepLink(rawUri: String?) {
        requestDeepLinkImport(rawUri)
    }

    override fun onCleared() {
        cancelAutoSelection()
        pingJob?.cancel()
        logReloadJob?.cancel()
        super.onCleared()
    }
}
