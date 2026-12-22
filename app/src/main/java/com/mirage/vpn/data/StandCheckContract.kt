package com.mirage.vpn.data

/**
 * Contract for isolated real-TUN stand instrumentation checks.
 *
 * Enforces explicit preconditions, mandatory mode selection when the stand is enabled,
 * strict timeout failures (never silent `-1`), rejection of model/stub handles as real TUN fd,
 * and rejection of shell/self UID as evidence of protected-UID routing.
 */
internal object StandCheckContract {

    const val SHELL_UID = 2000

    enum class StandMode(val argValue: String) {
        XRAY_VLESS("xray_vless"),
        XRAY_HY2("xray_hy2"),
        NATIVE_HY2("native_hy2"),
        REAL_TUN_SWITCH("real_tun_switch"),
        RESTORE("restore");

        companion object {
            fun parseRequired(raw: String?): StandMode {
                val normalized = raw?.trim()?.lowercase().orEmpty()
                if (normalized.isEmpty()) {
                    throw AssertionError(
                        "Mandatory stand argument 'standMode' is missing. " +
                            "Expected one of: ${entries.joinToString { it.argValue }}",
                    )
                }
                return entries.firstOrNull { it.argValue == normalized }
                    ?: throw AssertionError(
                        "Unknown stand argument standMode='$raw'. " +
                            "Expected one of: ${entries.joinToString { it.argValue }}",
                    )
            }
        }
    }

    sealed class StandActivation {
        data class Skipped(val reason: String) : StandActivation()
        data class Active(val mode: StandMode) : StandActivation()
    }

    data class TunFdEvidence(
        val isRealOsDescriptor: Boolean,
        val fdNumber: Int,
    ) {
        fun requireRealTunFd(label: String = "TUN") {
            if (!isRealOsDescriptor || fdNumber < 0) {
                throw AssertionError(
                    "$label handle is not a real OS TUN file descriptor " +
                        "(isRealOsDescriptor=$isRealOsDescriptor, fd=$fdNumber). " +
                        "Model Closeable stubs cannot prove real TUN ownership.",
                )
            }
        }
    }

    data class ProtectedUidRouteEvidence(
        val targetAppUid: Int,
        val observedClientUid: Int,
        val directPathExcluded: Boolean,
    ) {
        fun requireProtectedUidProof() {
            if (observedClientUid <= 0) {
                throw AssertionError("Invalid observed client UID=$observedClientUid.")
            }
            if (observedClientUid == SHELL_UID) {
                throw AssertionError(
                    "Shell invocation (UID $SHELL_UID) is NOT valid evidence of protected-UID TUN routing.",
                )
            }
            if (observedClientUid == targetAppUid) {
                throw AssertionError(
                    "VPN app own UID ($targetAppUid) is excluded by TUN policy and cannot prove protected-UID routing.",
                )
            }
            if (!directPathExcluded) {
                throw AssertionError(
                    "Protected-UID traffic test requires direct path to be excluded on the stand gateway.",
                )
            }
        }
    }

    fun evaluateActivation(standEnabledArg: String?, modeArg: String?): StandActivation {
        val enabled = standEnabledArg?.trim()?.equals("true", ignoreCase = true) == true
        if (!enabled) {
            return StandActivation.Skipped(
                "Real-TUN stand is not enabled (pass -e standEnabled true -e standMode <mode> on a dedicated isolated stand).",
            )
        }
        return StandActivation.Active(StandMode.parseRequired(modeArg))
    }

    fun awaitRequired(
        stepName: String,
        timeoutMs: Long,
        clockMs: () -> Long,
        sleepStep: (Long) -> Unit,
        pollIntervalMs: Long = 100L,
        condition: () -> Boolean,
    ): Long {
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
        val start = clockMs()
        while (true) {
            val elapsed = (clockMs() - start).coerceAtLeast(0L)
            if (condition()) return elapsed
            if (elapsed >= timeoutMs) {
                throw AssertionError(
                    "Required stand check '$stepName' timed out after ${elapsed}ms (limit ${timeoutMs}ms).",
                )
            }
            val remaining = (timeoutMs - elapsed).coerceAtMost(pollIntervalMs)
            sleepStep(remaining.coerceAtLeast(1L))
        }
    }
}
