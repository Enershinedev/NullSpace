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
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnStartDispatchResult
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.labelAt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class QuickSettingsPresentation(val state: Int, val subtitle: String)

internal fun VpnConnectionState.canStopFromTile() =
    this == VpnConnectionState.RUNNING || this == VpnConnectionState.STARTING

internal fun VpnStatusSnapshot.quickSettingsAt(now: Long) = QuickSettingsPresentation(
    state = if (state.canStopFromTile() && !trafficHeld) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE,
    subtitle = labelAt(now).title,
)

class NullSpaceTileService : TileService() {

    private var receiverRegistered = false
    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var startJob: Job? = null
    @Volatile
    private var startGeneration: Long = 0L

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == VpnIpc.ACTION_STATE_CHANGED) {
                val snap = VpnIpc.parseSnapshotFromIntent(intent)
                refreshTile(overrideSnapshot = snap)
            }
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
        val reconciled = VpnStateSync.reconcile(applicationContext)
        refreshTile(overrideSnapshot = reconciled.snapshot)
        VpnIpc.requestStateSync(applicationContext)
    }

    override fun onStopListening() {
        if (receiverRegistered) {
            runCatching { applicationContext.unregisterReceiver(stateReceiver) }.onFailure { err ->
                NullSpaceLogger.w(applicationContext, "Tile", "Ошибка unregisterReceiver", throwable = err)
            }
            receiverRegistered = false
        }
        super.onStopListening()
    }

    override fun onDestroy() {
        startJob?.cancel()
        tileScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val status = VpnStateSync.reconcile(applicationContext).snapshot
        NullSpaceLogger.i(applicationContext, "Tile", "Нажатие QS-плитки", mapOf("state" to status.state.name))
        if (status.state.canStopFromTile()) {
            startGeneration++
            startJob?.cancel()
            startJob = null
            VpnIpc.stopVpn(applicationContext)
            refreshTile(forceState = VpnConnectionState.STOPPING, overrideSnapshot = status)
            return
        }
        if (status.state == VpnConnectionState.STOPPING) return

        val stamp = VpnIpc.captureStartStamp()
        val generation = ++startGeneration
        startJob?.cancel()
        val prepareIntent = VpnService.prepare(applicationContext)
        if (prepareIntent != null) {
            NullSpaceLogger.d(applicationContext, "Tile", "Открытие MainActivity с плитки", mapOf("needsPrepare" to true))
            openMainActivity()
            return
        }

        startJob = tileScope.launch {
            val libraryResult = withContext(Dispatchers.IO) {
                runCatching { NullSpaceStorage.readLibrary(applicationContext) }
            }
            if (generation != startGeneration || !VpnIpc.isStartStampCurrent(stamp)) return@launch
            val (_, profiles, settings) = libraryResult.getOrElse {
                NullSpaceLogger.e(applicationContext, "Tile", "Ошибка чтения библиотеки", throwable = it)
                openMainActivity()
                return@launch
            }
            val profile = if (settings.selectedProfileId == null) profiles.firstOrNull()
                else profiles.firstOrNull { it.id == settings.selectedProfileId }

            if (profile == null) {
                NullSpaceLogger.d(applicationContext, "Tile", "Открытие MainActivity с плитки", mapOf("needsPrepare" to false, "hasProfile" to false))
                openMainActivity()
                return@launch
            }

            val dispatch = withContext(Dispatchers.IO) {
                VpnIpc.startVpnIfCurrent(applicationContext, profile.id, stamp) {
                    generation == startGeneration && VpnIpc.isStartStampCurrent(stamp)
                }
            }
            if (generation != startGeneration) return@launch
            when (dispatch) {
                is VpnStartDispatchResult.Dispatched -> {
                    refreshTile(forceState = VpnConnectionState.STARTING, overrideSnapshot = status)
                }
                VpnStartDispatchResult.Superseded -> {
                    refreshTile()
                }
                is VpnStartDispatchResult.Failed -> {
                    NullSpaceLogger.e(applicationContext, "Tile", "Сбой запуска VPN с плитки", mapOf("profileId" to profile.id), dispatch.error)
                    refreshTile(forceState = VpnConnectionState.STOPPED, overrideSnapshot = status)
                }
            }
        }
    }

    private fun refreshTile(
        forceState: VpnConnectionState? = null,
        overrideSnapshot: VpnStatusSnapshot? = null,
    ) {
        val tile = qsTile ?: return
        val status = overrideSnapshot ?: VpnStateSync.reconcile(applicationContext).snapshot
        val effective = if (forceState == null) status else VpnStatusSnapshot(state = forceState)
        val (state, subtitle) = effective.quickSettingsAt(System.currentTimeMillis())
        if (tile.state == state && tile.subtitle?.toString() == subtitle) return
        tile.state = state
        tile.subtitle = subtitle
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
