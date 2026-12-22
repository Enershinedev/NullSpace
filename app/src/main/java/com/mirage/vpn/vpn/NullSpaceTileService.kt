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
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.labelAt

internal data class QuickSettingsPresentation(val state: Int, val subtitle: String)

internal fun VpnConnectionState.canStopFromTile() =
    this == VpnConnectionState.RUNNING || this == VpnConnectionState.STARTING

internal fun VpnStatusSnapshot.quickSettingsAt(now: Long) = QuickSettingsPresentation(
    state = if (state.canStopFromTile() && !trafficHeld) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE,
    subtitle = labelAt(now).title,
)

class NullSpaceTileService : TileService() {

    private var receiverRegistered = false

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

    override fun onClick() {
        super.onClick()
        val status = VpnStateSync.reconcile(applicationContext).snapshot
        NullSpaceLogger.i(applicationContext, "Tile", "Нажатие QS-плитки", mapOf("state" to status.state.name))
        if (status.state.canStopFromTile()) {
            VpnIpc.stopVpn(applicationContext)
            refreshTile(forceState = VpnConnectionState.STOPPING, overrideSnapshot = status)
            return
        }
        if (status.state == VpnConnectionState.STOPPING) return

        val prepareIntent = VpnService.prepare(applicationContext)
        val (_, profiles, settings) = runCatching { NullSpaceStorage.readLibrary(applicationContext) }.getOrElse {
            NullSpaceLogger.e(applicationContext, "Tile", "Ошибка чтения библиотеки", throwable = it)
            openMainActivity()
            return
        }
        val profile = if (settings.selectedProfileId == null) profiles.firstOrNull()
            else profiles.firstOrNull { it.id == settings.selectedProfileId }

        if (prepareIntent == null && profile != null) {
            VpnIpc.startVpn(applicationContext, profile.id)
                .onSuccess {
                    refreshTile(forceState = VpnConnectionState.STARTING, overrideSnapshot = status)
                }
                .onFailure { err ->
                    NullSpaceLogger.e(applicationContext, "Tile", "Сбой запуска VPN с плитки", mapOf("profileId" to profile.id), err)
                    refreshTile(forceState = VpnConnectionState.STOPPED, overrideSnapshot = status)
                }
        } else {
            NullSpaceLogger.d(applicationContext, "Tile", "Открытие MainActivity с плитки", mapOf("needsPrepare" to (prepareIntent != null), "hasProfile" to (profile != null)))
            openMainActivity()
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
