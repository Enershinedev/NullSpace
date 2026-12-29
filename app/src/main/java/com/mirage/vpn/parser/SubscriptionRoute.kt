package com.mirage.vpn.parser

import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot

/** One subscription refresh, including retries with alternative user agents. */
internal class SubscriptionRoute {
    private var requiresTunnel = false

    fun <T> fetch(
        snapshot: VpnStatusSnapshot?,
        livePid: Int?,
        auth: SocksCredentials?,
        startPending: Boolean,
        direct: () -> T,
        viaTunnel: (SocksCredentials) -> T,
    ): T {
        if (snapshot == null) {
            if (livePid != null || auth != null || startPending) requiresTunnel = true
            check(!requiresTunnel) { "Обновление подписки отложено до восстановления VPN" }
            return direct()
        }
        // A stopped snapshot from a previous service cannot vouch for a new VPN process.
        val differentProcess = livePid != null && snapshot.servicePid != livePid
        if (snapshot.state != VpnConnectionState.STOPPED || snapshot.trafficHeld || differentProcess ||
            startPending || auth != null
        ) {
            requiresTunnel = true
        }
        if (!requiresTunnel) return direct()
        check(!startPending && !snapshot.trafficHeld && snapshot.state == VpnConnectionState.RUNNING &&
            snapshot.servicePid > 0 && livePid == snapshot.servicePid &&
            snapshot.socksPort in 1..65535 && auth != null && auth.port == snapshot.socksPort &&
            auth.username.isNotBlank() && auth.password.isNotBlank()
        ) { "Обновление подписки отложено до восстановления VPN" }
        return viaTunnel(auth)
    }
}
