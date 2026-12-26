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
    const val FIRST_APPLICATION_UID = 10_000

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

    fun isRealTunTargetPath(path: String): Boolean {
        val normalized = path.trim()
        return normalized == "/dev/tun" ||
            normalized == "/dev/net/tun" ||
            normalized == "anon_inode:[tun]"
    }

    fun parseTunInterfaceFromFdInfo(rawFdInfo: String): String {
        for (line in rawFdInfo.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("iff:")) {
                return trimmed.substringAfter("iff:").trim()
            }
        }
        return ""
    }

    data class TunFdEvidence(
        val isRealOsDescriptor: Boolean,
        val fdNumber: Int,
        val targetPath: String = "",
        val ownerPid: Int = 0,
        val interfaceName: String = "",
        val isCharDevice: Boolean = true,
        val tunEstablishGeneration: Long = 0L,
    ) {
        fun requireRealTunFd(label: String = "TUN") {
            if (!isRealOsDescriptor || fdNumber < 0 || !isCharDevice) {
                throw AssertionError(
                    "$label handle is not a real OS TUN file descriptor " +
                        "(isRealOsDescriptor=$isRealOsDescriptor, fd=$fdNumber, isCharDevice=$isCharDevice). " +
                        "Model Closeable stubs cannot prove real TUN ownership.",
                )
            }
            if (targetPath.isNotEmpty() && !isRealTunTargetPath(targetPath)) {
                throw AssertionError(
                    "$label fd=$fdNumber does not point to a kernel TUN device (target='$targetPath').",
                )
            }
        }
    }

    fun isSameUnderlyingTun(before: TunFdEvidence, after: TunFdEvidence): Boolean {
        if (!before.isRealOsDescriptor || !after.isRealOsDescriptor) return false
        if (before.fdNumber < 0 || after.fdNumber < 0) return false
        if (!before.isCharDevice || !after.isCharDevice) return false
        if (before.ownerPid <= 0 || before.ownerPid != after.ownerPid) return false
        if (before.fdNumber != after.fdNumber) return false
        if (before.targetPath.isNotEmpty() && !isRealTunTargetPath(before.targetPath)) return false
        if (after.targetPath.isNotEmpty() && !isRealTunTargetPath(after.targetPath)) return false
        if (before.targetPath.isNotEmpty() && after.targetPath.isNotEmpty() && before.targetPath != after.targetPath) {
            return false
        }
        if ((before.tunEstablishGeneration > 0L || after.tunEstablishGeneration > 0L) &&
            before.tunEstablishGeneration != after.tunEstablishGeneration
        ) {
            return false
        }
        if (before.interfaceName.isNotEmpty() && after.interfaceName.isNotEmpty() &&
            before.interfaceName != after.interfaceName
        ) {
            return false
        }
        return true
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
            if (observedClientUid < FIRST_APPLICATION_UID) {
                throw AssertionError(
                    "Non-application system UID ($observedClientUid) is NOT valid evidence of protected-UID TUN routing.",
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
        val servicePid: Int = 0,
        val adaptiveActive: Boolean = false,
        val adaptivePhase: AdaptivePhase = AdaptivePhase.OFF,
        val adaptiveTrialStarts: Long = 0L,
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
        val bridgeRunning: Boolean = false,
        val offModeExpected: Boolean = false,
        val adaptiveProcessesRunning: Boolean = false,
        val adaptiveHistoryFileExists: Boolean = false,
    )

    fun verifyOffModeInvariants(observation: StandIndependentObservation) {
        val snap = observation.session
        if (snap.adaptiveActive || snap.adaptivePhase != AdaptivePhase.OFF) {
            throw AssertionError(
                "OFF mode must keep adaptive recovery inactive (adaptiveActive=${snap.adaptiveActive}, " +
                    "adaptivePhase=${snap.adaptivePhase}).",
            )
        }
        if (snap.adaptiveTrialStarts > 0L) {
            throw AssertionError(
                "OFF mode must execute 0 adaptive probes, observed adaptiveTrialStarts=${snap.adaptiveTrialStarts}.",
            )
        }
        if (observation.adaptiveProcessesRunning) {
            throw AssertionError("OFF mode must not spawn :adaptive0/:adaptive1 processes.")
        }
        if (observation.adaptiveHistoryFileExists) {
            throw AssertionError("OFF mode must not create adaptive-history-v1.json.")
        }
    }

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
            if (observation.bridgeRunning) {
                throw AssertionError("RESTORE mode requires TUN bridge (HEV) to be stopped.")
            }
            if (observation.offModeExpected) {
                verifyOffModeInvariants(observation)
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
        if (observation.tunFdEvidence.ownerPid > 0 &&
            snap.servicePid > 0 &&
            observation.tunFdEvidence.ownerPid != snap.servicePid
        ) {
            throw AssertionError(
                "Mode '${mode.argValue}' TUN fd ownerPid=${observation.tunFdEvidence.ownerPid} " +
                    "does not match active :vpn servicePid=${snap.servicePid}.",
            )
        }

        val isNewSession = snap.operationId > baselineOperationId ||
            (snap.sessionId.isNotBlank() && snap.sessionId != baselineSessionId)
        if (!isNewSession) {
            throw AssertionError(
                "Mode '${mode.argValue}' observed stale session (opId=${snap.operationId} <= $baselineOperationId, " +
                    "sessionId unchanged). Prior HEALTHY state must not be accepted as a new mode result.",
            )
        }

        if (!observation.bridgeRunning) {
            throw AssertionError(
                "Mode '${mode.argValue}' cannot succeed while TUN bridge (HEV) is stopped.",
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

        if (observation.offModeExpected) {
            verifyOffModeInvariants(observation)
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
