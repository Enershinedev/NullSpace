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

    data class StandSessionSnapshot(
        val state: VpnConnectionState,
        val engineName: String,
        val operationId: Long,
        val sessionId: String,
        val socksPort: Int,
        val trafficHeld: Boolean,
        val health: ConnectionHealth,
    )

    /**
     * Independent stand observation required to prove real-TUN routing and protected-UID traffic.
     * Raw instrumentation arguments alone (`hasIndependentSource = false`) are never sufficient proof.
     */
    data class StandIndependentObservation(
        val hasIndependentSource: Boolean,
        val session: StandSessionSnapshot,
        val tunFdEvidence: TunFdEvidence,
        val protectedUidEvidence: ProtectedUidRouteEvidence,
        val protectedUidResponseConfirmed: Boolean,
        val tunFdPreservedAfterSwitch: Boolean = false,
    )

    fun verifyModeOutcome(
        mode: StandMode,
        baselineOperationId: Long,
        baselineSessionId: String,
        observation: StandIndependentObservation,
    ) {
        val snap = observation.session
        if (mode == StandMode.RESTORE) {
            if (snap.state != VpnConnectionState.STOPPED || snap.socksPort != 0 || snap.trafficHeld) {
                throw AssertionError(
                    "RESTORE mode requires STOPPED with socksPort=0 and trafficHeld=false, " +
                        "got state=${snap.state}, socksPort=${snap.socksPort}, trafficHeld=${snap.trafficHeld}.",
                )
            }
            return
        }

        if (!observation.hasIndependentSource) {
            throw AssertionError(
                "Real-TUN stand mode '${mode.argValue}' cannot pass without an independent observation " +
                    "source for real OS TUN fd ownership, excluded direct route, and protected-UID response " +
                    "(raw CLI preconditions alone are not proof).",
            )
        }

        observation.protectedUidEvidence.requireProtectedUidProof()
        observation.tunFdEvidence.requireRealTunFd("RealTunStand[${mode.argValue}]")

        val isNewSession = snap.operationId > baselineOperationId ||
            (snap.sessionId.isNotBlank() && snap.sessionId != baselineSessionId)
        if (!isNewSession) {
            throw AssertionError(
                "Mode '${mode.argValue}' observed stale session (opId=${snap.operationId} <= $baselineOperationId, " +
                    "sessionId unchanged). Prior HEALTHY state must not be accepted as a new mode result.",
            )
        }

        if (snap.state != VpnConnectionState.RUNNING ||
            snap.socksPort <= 0 ||
            snap.trafficHeld ||
            snap.health !in setOf(ConnectionHealth.HEALTHY, ConnectionHealth.RESTORED)
        ) {
            throw AssertionError(
                "Mode '${mode.argValue}' did not reach RUNNING + HEALTHY/RESTORED with active SOCKS " +
                    "(state=${snap.state}, socksPort=${snap.socksPort}, trafficHeld=${snap.trafficHeld}, health=${snap.health}).",
            )
        }

        when (mode) {
            StandMode.XRAY_VLESS, StandMode.XRAY_HY2 -> {
                if (!snap.engineName.contains("Xray", ignoreCase = true)) {
                    throw AssertionError(
                        "Mode '${mode.argValue}' expected Xray engine, got '${snap.engineName}'.",
                    )
                }
            }
            StandMode.NATIVE_HY2 -> {
                if (!snap.engineName.contains("Hysteria", ignoreCase = true)) {
                    throw AssertionError(
                        "Mode '${mode.argValue}' expected native Hysteria 2 engine, got '${snap.engineName}'.",
                    )
                }
            }
            StandMode.REAL_TUN_SWITCH -> {
                if (!observation.tunFdPreservedAfterSwitch) {
                    throw AssertionError(
                        "Mode 'real_tun_switch' requires proof that the same real OS TUN fd was preserved across switch.",
                    )
                }
            }
            StandMode.RESTORE -> Unit
        }

        if (!observation.protectedUidResponseConfirmed) {
            throw AssertionError(
                "Mode '${mode.argValue}' lacks confirmed response from protected non-shell UID.",
            )
        }
    }

    /**
     * Polls [condition] using a monotonic clock ([clockMs]) with an inclusive deadline ([timeoutMs]).
     *
     * Policy:
     * - Elapsed time is checked both BEFORE and AFTER [condition] executes.
     * - `elapsed <= timeoutMs` is within budget (99ms and 100ms pass for limit 100ms).
     * - `elapsed > timeoutMs` (101ms, 150ms, or a slow condition overshooting the deadline) ALWAYS fails
     *   with [AssertionError], even if [condition] returned `true`.
     * - Sleep intervals are clamped to the remaining time before the deadline.
     */
    fun awaitRequired(
        stepName: String,
        timeoutMs: Long,
        clockMs: () -> Long,
        sleepStep: (Long) -> Unit,
        pollIntervalMs: Long = 100L,
        condition: () -> Boolean,
    ): Long {
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
        require(pollIntervalMs > 0L) { "pollIntervalMs must be positive" }
        val start = clockMs()
        while (true) {
            val beforeElapsed = (clockMs() - start).coerceAtLeast(0L)
            if (beforeElapsed > timeoutMs) {
                throw AssertionError(
                    "Required stand check '$stepName' timed out after ${beforeElapsed}ms (limit ${timeoutMs}ms).",
                )
            }
            val ok = condition()
            val afterElapsed = (clockMs() - start).coerceAtLeast(beforeElapsed)
            if (afterElapsed > timeoutMs) {
                throw AssertionError(
                    "Required stand check '$stepName' exceeded deadline after ${afterElapsed}ms (limit ${timeoutMs}ms, condition=$ok).",
                )
            }
            if (ok) return afterElapsed
            if (afterElapsed >= timeoutMs) {
                throw AssertionError(
                    "Required stand check '$stepName' timed out after ${afterElapsed}ms (limit ${timeoutMs}ms).",
                )
            }
            val remaining = (timeoutMs - afterElapsed).coerceAtMost(pollIntervalMs)
            sleepStep(remaining.coerceAtLeast(1L))
        }
    }
}
