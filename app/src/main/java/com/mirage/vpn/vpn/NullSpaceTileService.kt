package com.mirage.vpn.vpn

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.mirage.vpn.MainActivity
import com.mirage.vpn.data.LIVE_STATE_FRESH_MS
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnStartDispatchResult
import com.mirage.vpn.data.VpnStartStamp
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.isTrafficBlocked
import com.mirage.vpn.data.labelAt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class QuickSettingsPresentation(val state: Int, val subtitle: String)

internal fun VpnConnectionState.canStopFromTile() =
    this == VpnConnectionState.RUNNING || this == VpnConnectionState.STARTING

internal fun VpnStatusSnapshot.quickSettingsAt(now: Long) = QuickSettingsPresentation(
    state = if (state.canStopFromTile() && !isTrafficBlocked()) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE,
    subtitle = labelAt(now).title,
)

internal class NullSpaceTileController(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val reconcile: () -> VpnStatusSnapshot,
    private val readStartProfileId: () -> Result<String?>,
    private val needsVpnPrepare: () -> Boolean,
    private val captureStartStamp: () -> VpnStartStamp,
    private val isStartStampCurrent: (VpnStartStamp) -> Boolean,
    private val startVpnIfCurrent: (profileId: String, stamp: VpnStartStamp, canCommit: () -> Boolean) -> VpnStartDispatchResult,
    private val stopVpn: () -> Unit,
    private val requestStateSync: () -> Unit,
    private val openMainActivity: () -> Unit,
    private val renderTile: (QuickSettingsPresentation) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onStartReadError: (Throwable) -> Unit = {},
    private val onStartDispatchFailure: (String, Throwable) -> Unit = { _, _ -> },
    private val onClickObserved: (VpnConnectionState) -> Unit = {},
    private val dispatchStopDetached: (() -> Unit)? = null,
    private val stopDispatchTimeoutMs: Long = 5_000L,
) {
    private val consumer = VpnStateConsumer()
    private val detachedStopScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var listening = false
    private var freshInListeningPeriod = false
    private var destroyed = false
    private var reconcileJob: Job? = null
    private var actionJob: Job? = null
    @Volatile
    private var startGeneration: Long = 0L

    internal val currentSnapshot: VpnStatusSnapshot
        get() = consumer.snapshot

    fun onStartListening() {
        if (destroyed) return
        listening = true
        freshInListeningPeriod = false
        if (consumer.hasAuthoritativeState) {
            renderCurrentIfListening()
        }
        requestStateSync()
        launchReconcile()
    }

    fun onStopListening() {
        listening = false
        freshInListeningPeriod = false
        reconcileJob?.cancel()
        reconcileJob = null
    }

    fun onDestroy() {
        destroyed = true
        listening = false
        freshInListeningPeriod = false
        startGeneration++
        reconcileJob?.cancel()
        reconcileJob = null
        actionJob?.cancel()
        actionJob = null
    }

    fun onExternalStop() {
        startGeneration++
        actionJob?.takeIf { !destroyed }?.let {
            // Only cancel in-flight start; never cancel an active stop dispatch.
            if (activeActionIsStart) {
                it.cancel()
                actionJob = null
                activeActionIsStart = false
            }
        }
    }

    private var activeActionIsStart = false

    fun onStateChangedBroadcast(parsed: VpnIpc.ParsedVpnSnapshot?) {
        if (destroyed) return
        val outcome = consumer.onBroadcast(parsed)
        if (parsed != null && (outcome.changed || outcome.snapshot == parsed.snapshot)) {
            if (listening) freshInListeningPeriod = true
        }
        if (outcome.changed) {
            renderCurrentIfListening()
        }
        if (outcome.shouldRequestSync && listening) {
            requestStateSync()
        }
    }

    fun onClick() {
        if (destroyed) return
        if (consumer.hasAuthoritativeState && freshInListeningPeriod) {
            handleClickWithSnapshot(consumer.snapshot)
            return
        }
        val stamp = captureStartStamp()
        val generation = ++startGeneration
        val startedRevision = consumer.revision
        actionJob?.cancel()
        activeActionIsStart = true
        actionJob = scope.launch {
            try {
                val reconciled = withContext(ioDispatcher) { reconcile() }
                if (destroyed) return@launch
                consumer.onReconcileResult(startedRevision, reconciled)
                if (listening) freshInListeningPeriod = true
                renderCurrentIfListening()
                val status = consumer.snapshot
                onClickObserved(status.state)
                if (status.state.canStopFromTile()) {
                    if (generation != startGeneration) return@launch
                    dispatchStopFromClick(status)
                    return@launch
                }
                if (status.state == VpnConnectionState.STOPPING) return@launch
                if (generation != startGeneration || !isStartStampCurrent(stamp)) return@launch
                if (requiresPermissionUi()) {
                    openMainActivity()
                    return@launch
                }
                runStartAfterPrepare(generation, stamp)
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (generation == startGeneration) {
                    activeActionIsStart = false
                }
            }
        }
    }

    private fun requiresPermissionUi(): Boolean = try {
        needsVpnPrepare()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Unknown permission state must never authorize a background start.
        true
    }

    private fun handleClickWithSnapshot(status: VpnStatusSnapshot) {
        onClickObserved(status.state)
        if (status.state.canStopFromTile()) {
            startGeneration++
            actionJob?.cancel()
            actionJob = null
            activeActionIsStart = false
            val stopping = consumer.applyOptimisticStop(status)
            if (listening && !destroyed) {
                renderTile(stopping.quickSettingsAt(nowMs()))
            }
            submitDetachedStop()
            return
        }
        if (status.state == VpnConnectionState.STOPPING) return

        val stamp = captureStartStamp()
        val generation = ++startGeneration
        actionJob?.cancel()
        if (requiresPermissionUi()) {
            activeActionIsStart = false
            openMainActivity()
            return
        }
        activeActionIsStart = true
        actionJob = scope.launch {
            try {
                runStartAfterPrepare(generation, stamp)
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (generation == startGeneration) {
                    activeActionIsStart = false
                }
            }
        }
    }

    private fun dispatchStopFromClick(status: VpnStatusSnapshot) {
        startGeneration++
        activeActionIsStart = false
        val stopping = consumer.applyOptimisticStop(status)
        if (listening && !destroyed) {
            renderTile(stopping.quickSettingsAt(nowMs()))
        }
        submitDetachedStop()
    }

    private fun submitDetachedStop() {
        val detached = dispatchStopDetached
        if (detached != null) {
            detached()
            return
        }
        val stopAction = stopVpn
        detachedStopScope.launch {
            kotlinx.coroutines.withTimeoutOrNull(stopDispatchTimeoutMs) {
                stopAction()
            }
        }
    }

    private suspend fun runStartAfterPrepare(generation: Long, stamp: VpnStartStamp) {
        val profileResult = withContext(ioDispatcher) { readStartProfileId() }
        if (destroyed || generation != startGeneration || !isStartStampCurrent(stamp)) return
        if (consumer.snapshot.state != VpnConnectionState.STOPPED) return
        val profileId = profileResult.getOrElse { err ->
            onStartReadError(err)
            openMainActivity()
            return
        }
        if (profileId == null) {
            openMainActivity()
            return
        }
        val dispatch = withContext(ioDispatcher) {
            startVpnIfCurrent(profileId, stamp) {
                !destroyed && generation == startGeneration && isStartStampCurrent(stamp)
            }
        }
        if (destroyed || generation != startGeneration) return
        when (dispatch) {
            is VpnStartDispatchResult.Dispatched -> {
                val starting = consumer.applyOptimisticState(VpnConnectionState.STARTING)
                if (listening) {
                    renderTile(starting.quickSettingsAt(nowMs()))
                }
            }

            VpnStartDispatchResult.Superseded -> {
                if (listening) {
                    launchReconcile()
                }
            }

            is VpnStartDispatchResult.Failed -> {
                onStartDispatchFailure(profileId, dispatch.error)
                val stopped = consumer.applyOptimisticState(VpnConnectionState.STOPPED)
                if (listening) {
                    renderTile(stopped.quickSettingsAt(nowMs()))
                }
            }
        }
    }

    private fun launchReconcile() {
        reconcileJob?.cancel()
        val startedRevision = consumer.revision
        reconcileJob = scope.launch {
            val reconciled = withContext(ioDispatcher) { reconcile() }
            if (destroyed) return@launch
            val outcome = consumer.onReconcileResult(startedRevision, reconciled)
            if (listening && (outcome.changed || startedRevision == consumer.revision)) {
                freshInListeningPeriod = true
            }
            if (outcome.changed) {
                renderCurrentIfListening()
            }
            // A cold service may miss the initial broadcast. Keep the aged label
            // until a live response arrives, and stop retries when the panel closes.
            for (retryMs in listOf(500L, 1_500L, 3_000L)) {
                val current = consumer.snapshot
                if (!listening || destroyed || current.state != VpnConnectionState.RUNNING ||
                    nowMs() - current.updatedAtMs <= LIVE_STATE_FRESH_MS
                ) break
                delay(retryMs)
                if (consumer.snapshot !== current) break
                requestStateSync()
            }
        }
    }

    private fun renderCurrentIfListening() {
        if (!listening || destroyed) return
        renderTile(consumer.snapshot.quickSettingsAt(nowMs()))
    }
}

class NullSpaceTileService : TileService() {

    private var receiverRegistered = false
    private var removeStopListener: (() -> Unit)? = null
    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val controller by lazy {
        NullSpaceTileController(
            scope = tileScope,
            ioDispatcher = Dispatchers.IO,
            reconcile = { VpnStateSync.reconcile(applicationContext).snapshot },
            readStartProfileId = { runCatching { NullSpaceStorage.readStartProfileId(applicationContext) } },
            needsVpnPrepare = { VpnService.prepare(applicationContext) != null },
            captureStartStamp = { VpnIpc.captureStartStamp() },
            isStartStampCurrent = { VpnIpc.isStartStampCurrent(it) },
            startVpnIfCurrent = { profileId, stamp, canCommit ->
                VpnIpc.startVpnIfCurrent(applicationContext, profileId, stamp, canCommit = canCommit)
            },
            stopVpn = { VpnIpc.stopVpn(applicationContext) },
            dispatchStopDetached = { VpnIpc.stopVpnAsync(applicationContext) },
            requestStateSync = { VpnIpc.requestStateSync(applicationContext) },
            openMainActivity = {
                try {
                    openMainActivity()
                } catch (err: RuntimeException) {
                    NullSpaceLogger.w(applicationContext, "Tile", "Не удалось открыть приложение",
                        mapOf("code" to LogSanitizer.classifyFailureCode(err)))
                }
            },
            renderTile = { presentation -> applyTilePresentation(presentation) },
            onStartReadError = { err ->
                NullSpaceLogger.e(applicationContext, "Tile", "Ошибка чтения библиотеки", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
            },
            onStartDispatchFailure = { profileId, err ->
                NullSpaceLogger.e(applicationContext, "Tile", "Сбой запуска VPN с плитки", mapOf("profileId" to profileId, "code" to LogSanitizer.classifyFailureCode(err)))
            },
            onClickObserved = { state ->
                NullSpaceLogger.i(applicationContext, "Tile", "Нажатие QS-плитки", mapOf("state" to state.name))
            },
        )
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == VpnIpc.ACTION_STATE_CHANGED) {
                controller.onStateChangedBroadcast(VpnIpc.parseSnapshotWithMeta(intent))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        removeStopListener = VpnIpc.addStopListener {
            tileScope.launch { controller.onExternalStop() }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        if (!receiverRegistered) {
            VpnIpc.registerInternalReceiver(
                applicationContext,
                stateReceiver,
                VpnIpc.ACTION_STATE_CHANGED,
            )
            receiverRegistered = true
        }
        controller.onStartListening()
    }

    override fun onStopListening() {
        if (receiverRegistered) {
            runCatching { applicationContext.unregisterReceiver(stateReceiver) }.onFailure { err ->
                NullSpaceLogger.w(applicationContext, "Tile", "Ошибка unregisterReceiver", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
            }
            receiverRegistered = false
        }
        controller.onStopListening()
        super.onStopListening()
    }

    override fun onDestroy() {
        removeStopListener?.invoke()
        removeStopListener = null
        if (receiverRegistered) {
            runCatching { applicationContext.unregisterReceiver(stateReceiver) }
            receiverRegistered = false
        }
        controller.onDestroy()
        tileScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        // Require device unlock before toggling VPN from lock-screen Quick Settings (SEC-02).
        if (isLocked) {
            unlockAndRun { controller.onClick() }
        } else {
            controller.onClick()
        }
    }

    private fun applyTilePresentation(presentation: QuickSettingsPresentation) {
        val tile = qsTile ?: return
        if (tile.state == presentation.state && tile.subtitle?.toString() == presentation.subtitle) return
        tile.state = presentation.state
        tile.subtitle = presentation.subtitle
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
