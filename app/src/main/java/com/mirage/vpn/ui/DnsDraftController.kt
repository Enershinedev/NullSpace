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
 * Never commits invalid or empty DNS input on debounce, Done, or screen exit,
 * and protects a newer user draft from stale in-flight save results or unrelated failures.
 */
internal class DnsDraftController(
    initialDns: String = NetworkValidators.DEFAULT_DNS_STRING,
) {
    var draft by mutableStateOf(initialDns)
        private set

    private var confirmedDns: String = initialDns
    private var editRevision: Long = 0L
    private var lastSubmittedRevision: Long = -1L
    private var lastSubmittedNormalized: String? = null

    val currentEditRevision: Long
        get() = editRevision

    val lastSubmittedEditRevision: Long
        get() = lastSubmittedRevision

    val isValid: Boolean
        get() = NetworkValidators.isValidDnsList(draft)

    val isDirty: Boolean
        get() = draft != confirmedDns

    fun onInputChanged(raw: String) {
        if (raw != draft) {
            draft = raw
            editRevision++
        }
    }

    fun selectPreset(presetDns: String): DnsCommitPayload? {
        if (draft != presetDns) {
            draft = presetDns
            editRevision++
        }
        return commitIfValid(presetDns)
    }

    fun resetToDefault(): DnsCommitPayload? {
        if (draft != NetworkValidators.DEFAULT_DNS_STRING) {
            draft = NetworkValidators.DEFAULT_DNS_STRING
            editRevision++
        }
        return commitIfValid(NetworkValidators.DEFAULT_DNS_STRING)
    }

    fun onCommitResult(revision: Long, confirmedDnsServer: String, success: Boolean) {
        confirmedDns = confirmedDnsServer
        if (!success && lastSubmittedRevision == revision) {
            lastSubmittedRevision = -1L
            lastSubmittedNormalized = null
        }
        if (editRevision == revision) {
            draft = confirmedDnsServer
            if (success) {
                lastSubmittedRevision = -1L
                lastSubmittedNormalized = null
            }
        }
    }

    fun syncFromConfirmed(dnsServer: String, force: Boolean = false) {
        val wasClean = draft == confirmedDns
        confirmedDns = dnsServer
        if (force) {
            draft = dnsServer
            editRevision++
            lastSubmittedRevision = -1L
            lastSubmittedNormalized = null
        } else if (wasClean) {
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
            editRevision++
            lastSubmittedRevision = -1L
            lastSubmittedNormalized = null
        }
        return payload
    }

    private fun commitIfValid(raw: String): DnsCommitPayload? {
        if (!NetworkValidators.isValidDnsList(raw)) return null
        val normalized = NetworkValidators.sanitizeDnsList(raw).joinToString(", ")
        if (lastSubmittedRevision == editRevision && lastSubmittedNormalized == normalized) {
            return null
        }
        val normalizedConfirmed = if (NetworkValidators.isValidDnsList(confirmedDns)) {
            NetworkValidators.sanitizeDnsList(confirmedDns).joinToString(", ")
        } else {
            null
        }
        if (normalized == normalizedConfirmed && raw.trim() == confirmedDns.trim()) {
            return null
        }
        lastSubmittedRevision = editRevision
        lastSubmittedNormalized = normalized
        return DnsCommitPayload(
            dnsServer = normalized,
            dnsCustomSet = normalized != NetworkValidators.DEFAULT_DNS_STRING,
        )
    }

    companion object {
        const val DEBOUNCE_MS = 450L
    }
}
