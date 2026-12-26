package com.mirage.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mirage.vpn.data.VpnIpc

class VpnStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == VpnIpc.ACTION_STOP) {
            val pending = goAsync()
            VpnIpc.stopVpn(context, onDispatched = { runCatching { pending.finish() } })
        }
    }
}
