package com.mirage.vpn.vpn.adaptive

import android.content.Context
import android.os.Build
import android.telephony.TelephonyManager

/**
 * Resolves the serving cellular network operator code (MCC+MNC) only when
 * explicitly consented, telephony is available, and there is a single unambiguous
 * active SIM accessible without extra permissions (spec 9.1).
 *
 * Never requests location, SSID, BSSID, IMSI, phone number, cell ID, or public IP.
 */
internal interface CarrierHintSource {
    fun resolveSingleSimOperator(): String?
}

internal class AndroidCarrierHintSource(
    private val context: Context,
) : CarrierHintSource {
    override fun resolveSingleSimOperator(): String? = runCatching {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return null
        val slotCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tm.activeModemCount
        } else {
            @Suppress("DEPRECATION")
            tm.phoneCount
        }
        if (slotCount <= 0) return null
        if (slotCount > 1) {
            var readySlots = 0
            for (slot in 0 until slotCount) {
                if (tm.getSimState(slot) == TelephonyManager.SIM_STATE_READY) {
                    readySlots++
                }
            }
            if (readySlots != 1) return null
        } else {
            if (tm.simState != TelephonyManager.SIM_STATE_READY) return null
        }
        sanitizeOperatorCode(tm.networkOperator)
    }.getOrNull()

    companion object {
        internal fun sanitizeOperatorCode(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.length !in 5..6) return null
            if (!trimmed.all { it.isDigit() }) return null
            return trimmed
        }
    }
}

/**
 * Privacy-preserving network hint for local strategy history (spec 9.1).
 *
 * By default uses only transport, metered flag, available IP families, and Private DNS active state.
 * Optionally appends cellular MCC+MNC when `adaptiveCarrierHint == true` and a single unambiguous
 * active SIM is available.
 */
internal data class NetworkHint(
    val transport: AdaptiveTransport,
    val metered: Boolean,
    val hasIpv4: Boolean,
    val hasIpv6: Boolean,
    val privateDnsActive: Boolean,
    val carrierMccMnc: String? = null,
) {
    /**
     * General network hint (without cellular MCC+MNC) uses a shorter 6-hour priority window
     * vs 24 hours for a carrier-scoped hint (spec 9.1).
     */
    val isGeneralHint: Boolean
        get() = carrierMccMnc == null

    fun toKeyFields(): List<String> = listOf(
        transport.name,
        if (metered) "metered" else "unmetered",
        if (hasIpv4) "v4" else "no_v4",
        if (hasIpv6) "v6" else "no_v6",
        if (privateDnsActive) "priv_dns_on" else "priv_dns_off",
        carrierMccMnc ?: "",
    )

    override fun toString(): String =
        "NetworkHint(transport=$transport, metered=$metered, v4=$hasIpv4, v6=$hasIpv6, " +
            "privDns=$privateDnsActive, carrierPresent=${carrierMccMnc != null})"

    companion object {
        fun fromLinkSnapshot(
            snapshot: AdaptiveLinkSnapshot,
            allowCarrierHint: Boolean,
            carrierSource: CarrierHintSource? = null,
        ): NetworkHint? {
            val caps = snapshot.capabilities ?: return null
            val lp = snapshot.linkProperties ?: return null
            if (caps.transport == AdaptiveTransport.NONE || caps.transport == AdaptiveTransport.OTHER) {
                return null
            }
            val operator = if (allowCarrierHint && caps.transport == AdaptiveTransport.CELLULAR) {
                AndroidCarrierHintSource.sanitizeOperatorCode(carrierSource?.resolveSingleSimOperator())
            } else {
                null
            }
            return NetworkHint(
                transport = caps.transport,
                metered = !caps.notMetered,
                hasIpv4 = lp.hasDefaultIpv4Route,
                hasIpv6 = lp.hasDefaultIpv6Route,
                privateDnsActive = lp.privateDnsActive,
                carrierMccMnc = operator,
            )
        }
    }
}
