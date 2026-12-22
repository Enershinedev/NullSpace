package com.mirage.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mirage.vpn.parser.NetworkValidators

internal data class DnsCommitPayload(
    val dnsServer: String,
    val dnsCustomSet: Boolean,
)

/**
 * Holds DNS editing state separately from confirmed [com.mirage.vpn.data.AppSettings].
 * Never commits invalid or empty DNS input on debounce, Done, or screen exit.
 */
internal class DnsDraftController(
    initialDns: String = NetworkValidators.DEFAULT_DNS_STRING,
) {
    var draft by mutableStateOf(initialDns)
        private set

    private var confirmedDns: String = initialDns

    val isValid: Boolean
        get() = NetworkValidators.isValidDnsList(draft)

    val isDirty: Boolean
        get() = draft != confirmedDns

    fun onInputChanged(raw: String) {
        draft = raw
    }

    fun selectPreset(presetDns: String): DnsCommitPayload? {
        draft = presetDns
        return commitIfValid(presetDns)
    }

    fun resetToDefault(): DnsCommitPayload? {
        draft = NetworkValidators.DEFAULT_DNS_STRING
        return commitIfValid(NetworkValidators.DEFAULT_DNS_STRING)
    }

    fun syncFromConfirmed(dnsServer: String, force: Boolean = false) {
        val changedExternally = dnsServer != confirmedDns
        confirmedDns = dnsServer
        if (force || changedExternally) {
            draft = dnsServer
        }
    }

    fun onDebounceElapsed(): DnsCommitPayload? = commitIfValid(draft)

    fun onDone(): DnsCommitPayload? = commitIfValid(draft)

    fun onLeaveScreen(isConfigurationChange: Boolean): DnsCommitPayload? {
        if (isConfigurationChange) {
            // Preserve user's draft across rotation without writing invalid input.
            return null
        }
        val payload = commitIfValid(draft)
        if (payload == null && !isValid) {
            draft = confirmedDns
        }
        return payload
    }

    private fun commitIfValid(raw: String): DnsCommitPayload? {
        if (!NetworkValidators.isValidDnsList(raw)) return null
        val normalized = NetworkValidators.sanitizeDnsList(raw).joinToString(", ")
        val normalizedConfirmed = if (NetworkValidators.isValidDnsList(confirmedDns)) {
            NetworkValidators.sanitizeDnsList(confirmedDns).joinToString(", ")
        } else {
            null
        }
        if (normalized == normalizedConfirmed && raw.trim() == confirmedDns.trim()) {
            return null
        }
        return DnsCommitPayload(
            dnsServer = normalized,
            dnsCustomSet = normalized != NetworkValidators.DEFAULT_DNS_STRING,
        )
    }

    companion object {
        const val DEBOUNCE_MS = 450L
    }
}
