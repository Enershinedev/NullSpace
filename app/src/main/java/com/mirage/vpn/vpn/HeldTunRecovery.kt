package com.mirage.vpn.vpn

/** Accessed under networkLock. The initial callback can repeat the link that just failed. */
internal class HeldTunRecovery(private val failedValidatedNetwork: String?) {
    private var lostValidation = false
    private var consumed = false

    fun claim(network: String?, validated: Boolean): Boolean {
        if (consumed) return false
        if (network == null || !validated) {
            lostValidation = true
            return false
        }
        if (!lostValidation && network == failedValidatedNetwork) return false
        consumed = true
        return true
    }
}
