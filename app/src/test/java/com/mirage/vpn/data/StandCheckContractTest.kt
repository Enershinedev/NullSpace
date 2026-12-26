package com.mirage.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StandCheckContractTest {

    @Test
    fun absentStandReturnsExplicitSkipWithReasonInsteadOfSilentPass() {
        val activation = StandCheckContract.evaluateActivation(
            standEnabledArg = null,
            modeArg = null,
        )
        assertTrue(activation is StandCheckContract.StandActivation.Skipped)
        val reason = (activation as StandCheckContract.StandActivation.Skipped).reason
        assertTrue(reason.contains("standEnabled"))
        assertTrue(reason.contains("standMode"))
    }

    @Test
    fun activeStandWithMissingOrUnknownModeFails() {
        val missingErr = runCatching {
            StandCheckContract.evaluateActivation(standEnabledArg = "true", modeArg = null)
        }.exceptionOrNull()
        assertTrue(missingErr is AssertionError)
        assertTrue(missingErr!!.message!!.contains("standMode"))

        val unknownErr = runCatching {
            StandCheckContract.evaluateActivation(standEnabledArg = "true", modeArg = "unknown_mode")
        }.exceptionOrNull()
        assertTrue(unknownErr is AssertionError)
    }

    @Test
    fun mandatoryCheckTimeoutFailsInsteadOfReturningNegativeOne() {
        var now = 1_000L
        val err = runCatching {
            StandCheckContract.awaitRequired(
                stepName = "main_204_verify",
                timeoutMs = 500L,
                clockMs = { now },
                sleepStep = { step -> now += step },
                pollIntervalMs = 100L,
            ) { false }
        }.exceptionOrNull()
        assertTrue(err is AssertionError)
        assertTrue(err!!.message!!.contains("main_204_verify"))
        assertTrue(err.message!!.contains("timed out"))
    }

    @Test
    fun modelTunStubIsRejectedAsRealOsTunFd() {
        val stubErr = runCatching {
            StandCheckContract.TunFdEvidence(isRealOsDescriptor = false, fdNumber = 42).requireRealTunFd()
        }.exceptionOrNull()
        assertTrue(stubErr is AssertionError)

        val negFdErr = runCatching {
            StandCheckContract.TunFdEvidence(isRealOsDescriptor = true, fdNumber = -1).requireRealTunFd()
        }.exceptionOrNull()
        assertTrue(negFdErr is AssertionError)

        // Controlled valid real OS fd passes.
        StandCheckContract.TunFdEvidence(isRealOsDescriptor = true, fdNumber = 77).requireRealTunFd()
    }

    @Test
    fun shellUidAndOwnAppUidAreRejectedAsProtectedUidRoutingProof() {
        val shellErr = runCatching {
            StandCheckContract.ProtectedUidRouteEvidence(
                targetAppUid = 10250,
                observedClientUid = StandCheckContract.SHELL_UID,
                directPathExcluded = true,
            ).requireProtectedUidProof()
        }.exceptionOrNull()
        assertTrue(shellErr is AssertionError)
        assertTrue(shellErr!!.message!!.contains("2000"))

        val ownUidErr = runCatching {
            StandCheckContract.ProtectedUidRouteEvidence(
                targetAppUid = 10250,
                observedClientUid = 10250,
                directPathExcluded = true,
            ).requireProtectedUidProof()
        }.exceptionOrNull()
        assertTrue(ownUidErr is AssertionError)

        val directNotExcludedErr = runCatching {
            StandCheckContract.ProtectedUidRouteEvidence(
                targetAppUid = 10250,
                observedClientUid = 10301,
                directPathExcluded = false,
            ).requireProtectedUidProof()
        }.exceptionOrNull()
        assertTrue(directNotExcludedErr is AssertionError)
    }

    @Test
    fun controlledSuccessPassesAllPreconditionsAndReturnsElapsedTime() {
        TestIsolationGuard.requireIsolatedTarget(
            targetPackage = TestIsolationGuard.ISOLATED_TEST_PACKAGE,
            testPackage = "${TestIsolationGuard.ISOLATED_TEST_PACKAGE}.test",
        )
        val activation = StandCheckContract.evaluateActivation(
            standEnabledArg = "true",
            modeArg = "real_tun_switch",
        )
        assertEquals(
            StandCheckContract.StandActivation.Active(StandCheckContract.StandMode.REAL_TUN_SWITCH),
            activation,
        )
        StandCheckContract.ProtectedUidRouteEvidence(
            targetAppUid = 10250,
            observedClientUid = 10301,
            directPathExcluded = true,
        ).requireProtectedUidProof()
        StandCheckContract.TunFdEvidence(isRealOsDescriptor = true, fdNumber = 19).requireRealTunFd()

        var now = 5_000L
        var polls = 0
        val elapsed = StandCheckContract.awaitRequired(
            stepName = "controlled_success",
            timeoutMs = 1_000L,
            clockMs = { now },
            sleepStep = { step -> now += step },
            pollIntervalMs = 100L,
        ) {
            polls++
            polls >= 3
        }
        assertEquals(200L, elapsed)
    }

    @Test
    fun d20_awaitRequiredEnforcesDeadlineBeforeAndAfterCondition() {
        // 1) First true at 150ms with 100ms limit MUST fail (late result after sleep overshoot).
        var clock1 = 1_000L
        var calls1 = 0
        val lateAfterSleep = runCatching {
            StandCheckContract.awaitRequired(
                stepName = "late_150ms",
                timeoutMs = 100L,
                clockMs = { clock1 },
                sleepStep = { clock1 += 150L },
                pollIntervalMs = 50L,
            ) {
                calls1++
                clock1 - 1_000L >= 150L
            }
        }.exceptionOrNull()
        assertTrue("Expected AssertionError for 150ms > 100ms, got: $lateAfterSleep", lateAfterSleep is AssertionError)
        assertEquals("Condition must not be called once deadline is already exceeded", 1, calls1)

        // 2) Long condition() that consumes 101ms / 150ms MUST fail even if it returns true.
        var clock2 = 2_000L
        val longConditionOver = runCatching {
            StandCheckContract.awaitRequired(
                stepName = "long_condition_150ms",
                timeoutMs = 100L,
                clockMs = { clock2 },
                sleepStep = { step -> clock2 += step },
                pollIntervalMs = 50L,
            ) {
                clock2 += 150L
                true
            }
        }.exceptionOrNull()
        assertTrue("Long condition returning true at 150ms must fail", longConditionOver is AssertionError)

        // 3) Exact boundaries: 99ms -> pass, 100ms -> pass, 101ms -> fail.
        var clock99 = 3_000L
        assertEquals(
            99L,
            StandCheckContract.awaitRequired(
                stepName = "boundary_99ms",
                timeoutMs = 100L,
                clockMs = { clock99 },
                sleepStep = { step -> clock99 += step },
                pollIntervalMs = 99L,
            ) { clock99 - 3_000L >= 99L },
        )

        var clock100 = 4_000L
        assertEquals(
            100L,
            StandCheckContract.awaitRequired(
                stepName = "boundary_100ms",
                timeoutMs = 100L,
                clockMs = { clock100 },
                sleepStep = { step -> clock100 += step },
                pollIntervalMs = 100L,
            ) { clock100 - 4_000L >= 100L },
        )

        var clock101 = 5_000L
        val err101 = runCatching {
            StandCheckContract.awaitRequired(
                stepName = "boundary_101ms",
                timeoutMs = 100L,
                clockMs = { clock101 },
                sleepStep = { step -> clock101 += step },
                pollIntervalMs = 50L,
            ) {
                clock101 += 101L
                true
            }
        }.exceptionOrNull()
        assertTrue("101ms must fail under 100ms limit", err101 is AssertionError)

        // 4) Immediate success on first check returns 0ms without sleeping.
        var slept = 0
        assertEquals(
            0L,
            StandCheckContract.awaitRequired(
                stepName = "immediate_ok",
                timeoutMs = 100L,
                clockMs = { 6_000L },
                sleepStep = { slept++ },
            ) { true },
        )
        assertEquals(0, slept)

        // 5) Sleep step is clamped to remaining budget (e.g., 70ms elapsed -> sleep 30ms, not 50ms).
        var clockClamp = 7_000L
        val recordedSleeps = mutableListOf<Long>()
        val clampErr = runCatching {
            StandCheckContract.awaitRequired(
                stepName = "clamp_sleep",
                timeoutMs = 100L,
                clockMs = { clockClamp },
                sleepStep = { step ->
                    recordedSleeps.add(step)
                    clockClamp += step
                },
                pollIntervalMs = 70L,
            ) { false }
        }.exceptionOrNull()
        assertTrue(clampErr is AssertionError)
        assertEquals(listOf(70L, 30L), recordedSleeps)
    }

    @Test
    fun d20_verifyModeOutcomeDistinguishesModesStaleSessionAndIndependentSource() {
        val validUid = StandCheckContract.ProtectedUidRouteEvidence(
            targetAppUid = 10250,
            observedClientUid = 10301,
            directPathExcluded = true,
        )
        val validFd = StandCheckContract.TunFdEvidence(isRealOsDescriptor = true, fdNumber = 44)

        fun session(
            state: VpnConnectionState = VpnConnectionState.RUNNING,
            engine: String = "Xray",
            opId: Long = 2L,
            sessionId: String = "sess-2",
            socksPort: Int = 10808,
            trafficHeld: Boolean = false,
            health: ConnectionHealth = ConnectionHealth.HEALTHY,
        ) = StandCheckContract.StandSessionSnapshot(
            state = state,
            engineName = engine,
            operationId = opId,
            sessionId = sessionId,
            socksPort = socksPort,
            trafficHeld = trafficHeld,
            health = health,
        )

        // 1) RESTORE requires STOPPED + socksPort=0 + !trafficHeld.
        StandCheckContract.verifyModeOutcome(
            mode = StandCheckContract.StandMode.RESTORE,
            baselineOperationId = 1L,
            baselineSessionId = "sess-1",
            observation = StandCheckContract.StandIndependentObservation(
                hasIndependentSource = false,
                session = session(state = VpnConnectionState.STOPPED, socksPort = 0),
                tunFdEvidence = StandCheckContract.TunFdEvidence(false, -1),
                protectedUidEvidence = validUid,
                protectedUidResponseConfirmed = false,
            ),
        )
        assertTrue(
            runCatching {
                StandCheckContract.verifyModeOutcome(
                    mode = StandCheckContract.StandMode.RESTORE,
                    baselineOperationId = 1L,
                    baselineSessionId = "sess-1",
                    observation = StandCheckContract.StandIndependentObservation(
                        hasIndependentSource = false,
                        session = session(state = VpnConnectionState.RUNNING, socksPort = 10808),
                        tunFdEvidence = validFd,
                        protectedUidEvidence = validUid,
                        protectedUidResponseConfirmed = false,
                    ),
                )
            }.exceptionOrNull() is AssertionError,
        )

        // 2) Missing independent source MUST fail even if CLI preconditions and HEALTHY look valid.
        val noSourceErr = runCatching {
            StandCheckContract.verifyModeOutcome(
                mode = StandCheckContract.StandMode.XRAY_VLESS,
                baselineOperationId = 1L,
                baselineSessionId = "sess-1",
                observation = StandCheckContract.StandIndependentObservation(
                    hasIndependentSource = false,
                    session = session(engine = "Xray", opId = 2L, sessionId = "sess-2"),
                    tunFdEvidence = validFd,
                    protectedUidEvidence = validUid,
                    protectedUidResponseConfirmed = true,
                ),
            )
        }.exceptionOrNull()
        assertTrue(noSourceErr is AssertionError)

        // 3) Stale HEALTHY from baseline session MUST fail.
        val staleErr = runCatching {
            StandCheckContract.verifyModeOutcome(
                mode = StandCheckContract.StandMode.XRAY_HY2,
                baselineOperationId = 5L,
                baselineSessionId = "sess-5",
                observation = StandCheckContract.StandIndependentObservation(
                    hasIndependentSource = true,
                    session = session(engine = "Xray", opId = 5L, sessionId = "sess-5"),
                    tunFdEvidence = validFd,
                    protectedUidEvidence = validUid,
                    protectedUidResponseConfirmed = true,
                ),
            )
        }.exceptionOrNull()
        assertTrue(staleErr is AssertionError)

        // 4) Wrong engine for NATIVE_HY2 fails; Hysteria 2 engine passes.
        assertTrue(
            runCatching {
                StandCheckContract.verifyModeOutcome(
                    mode = StandCheckContract.StandMode.NATIVE_HY2,
                    baselineOperationId = 1L,
                    baselineSessionId = "sess-1",
                    observation = StandCheckContract.StandIndependentObservation(
                        hasIndependentSource = true,
                        session = session(engine = "Xray", opId = 2L, sessionId = "sess-2"),
                        tunFdEvidence = validFd,
                        protectedUidEvidence = validUid,
                        protectedUidResponseConfirmed = true,
                        bridgeRunning = true,
                    ),
                )
            }.exceptionOrNull() is AssertionError,
        )
        StandCheckContract.verifyModeOutcome(
            mode = StandCheckContract.StandMode.NATIVE_HY2,
            baselineOperationId = 1L,
            baselineSessionId = "sess-1",
            observation = StandCheckContract.StandIndependentObservation(
                hasIndependentSource = true,
                session = session(engine = "Hysteria 2", opId = 2L, sessionId = "sess-2"),
                tunFdEvidence = validFd,
                protectedUidEvidence = validUid,
                protectedUidResponseConfirmed = true,
                bridgeRunning = true,
            ),
        )

        // 5) REAL_TUN_SWITCH requires tunFdPreservedAfterSwitch=true and protectedUidResponseConfirmed=true.
        assertTrue(
            runCatching {
                StandCheckContract.verifyModeOutcome(
                    mode = StandCheckContract.StandMode.REAL_TUN_SWITCH,
                    baselineOperationId = 1L,
                    baselineSessionId = "sess-1",
                    observation = StandCheckContract.StandIndependentObservation(
                        hasIndependentSource = true,
                        session = session(engine = "Xray", opId = 2L, sessionId = "sess-2"),
                        tunFdEvidence = validFd,
                        protectedUidEvidence = validUid,
                        protectedUidResponseConfirmed = true,
                        tunFdPreservedAfterSwitch = false,
                        bridgeRunning = true,
                    ),
                )
            }.exceptionOrNull() is AssertionError,
        )
        StandCheckContract.verifyModeOutcome(
            mode = StandCheckContract.StandMode.REAL_TUN_SWITCH,
            baselineOperationId = 1L,
            baselineSessionId = "sess-1",
            observation = StandCheckContract.StandIndependentObservation(
                hasIndependentSource = true,
                session = session(engine = "Xray", opId = 2L, sessionId = "sess-2"),
                tunFdEvidence = validFd,
                protectedUidEvidence = validUid,
                protectedUidResponseConfirmed = true,
                tunFdPreservedAfterSwitch = true,
                bridgeRunning = true,
            ),
        )
    }

    @Test
    fun b05_stoppedBridgeNonTunFdWrongUidAndOffProbesNeverPass() {
        val validUid = StandCheckContract.ProtectedUidRouteEvidence(
            targetAppUid = 10250,
            observedClientUid = 10301,
            directPathExcluded = true,
        )
        val realTunFd = StandCheckContract.TunFdEvidence(
            isRealOsDescriptor = true,
            fdNumber = 64,
            targetPath = "/dev/tun",
            ownerPid = 777,
            interfaceName = "tun0",
            isCharDevice = true,
            tunEstablishGeneration = 1L,
        )
        val validSession = StandCheckContract.StandSessionSnapshot(
            state = VpnConnectionState.RUNNING,
            engineName = "Xray",
            operationId = 2L,
            sessionId = "777:2",
            socksPort = 10808,
            trafficHeld = false,
            health = ConnectionHealth.HEALTHY,
            servicePid = 777,
            adaptiveActive = false,
            adaptivePhase = AdaptivePhase.OFF,
            adaptiveTrialStarts = 0L,
        )

        // 1) Stopped bridge (bridgeRunning = false) MUST fail even if session + fd + UID + response look valid.
        val bridgeOffErr = runCatching {
            StandCheckContract.verifyModeOutcome(
                mode = StandCheckContract.StandMode.XRAY_VLESS,
                baselineOperationId = 1L,
                baselineSessionId = "777:1",
                observation = StandCheckContract.StandIndependentObservation(
                    hasIndependentSource = true,
                    session = validSession,
                    tunFdEvidence = realTunFd,
                    protectedUidEvidence = validUid,
                    protectedUidResponseConfirmed = true,
                    bridgeRunning = false,
                ),
            )
        }.exceptionOrNull()
        assertTrue("Bridge OFF must fail", bridgeOffErr is AssertionError)

        // 2) System non-app UID (< 10000) MUST fail.
        val systemUidErr = runCatching {
            validUid.copy(observedClientUid = 1000).requireProtectedUidProof()
        }.exceptionOrNull()
        assertTrue("System UID 1000 must fail", systemUidErr is AssertionError)

        // 3) Non-TUN proc targetPath or non-char device or mismatched ownerPid MUST fail.
        assertTrue(
            runCatching {
                realTunFd.copy(targetPath = "/dev/null").requireRealTunFd()
            }.exceptionOrNull() is AssertionError,
        )
        assertTrue(
            runCatching {
                realTunFd.copy(isCharDevice = false).requireRealTunFd()
            }.exceptionOrNull() is AssertionError,
        )
        assertTrue(
            runCatching {
                StandCheckContract.verifyModeOutcome(
                    mode = StandCheckContract.StandMode.XRAY_VLESS,
                    baselineOperationId = 1L,
                    baselineSessionId = "777:1",
                    observation = StandCheckContract.StandIndependentObservation(
                        hasIndependentSource = true,
                        session = validSession,
                        tunFdEvidence = realTunFd.copy(ownerPid = 888),
                        protectedUidEvidence = validUid,
                        protectedUidResponseConfirmed = true,
                        bridgeRunning = true,
                    ),
                )
            }.exceptionOrNull() is AssertionError,
        )

        // 4) isSameUnderlyingTun rejects reopened fd (incremented generation) and accepts identical live TUN fd.
        assertTrue(StandCheckContract.isSameUnderlyingTun(realTunFd, realTunFd))
        assertTrue(!StandCheckContract.isSameUnderlyingTun(realTunFd, realTunFd.copy(tunEstablishGeneration = 2L)))
        assertTrue(!StandCheckContract.isSameUnderlyingTun(realTunFd, realTunFd.copy(fdNumber = 65)))
        assertTrue(!StandCheckContract.isSameUnderlyingTun(realTunFd, realTunFd.copy(ownerPid = 778)))
        assertEquals("tun0", StandCheckContract.parseTunInterfaceFromFdInfo("pos:\t0\nflags:\t02000002\niff:\ttun0\n"))

        // 5) OFF mode invariants reject any adaptive activity, trial starts, adaptive processes, or history file.
        val validOffObs = StandCheckContract.StandIndependentObservation(
            hasIndependentSource = true,
            session = validSession,
            tunFdEvidence = realTunFd,
            protectedUidEvidence = validUid,
            protectedUidResponseConfirmed = true,
            bridgeRunning = true,
            offModeExpected = true,
            adaptiveProcessesRunning = false,
            adaptiveHistoryFileExists = false,
        )
        StandCheckContract.verifyModeOutcome(
            mode = StandCheckContract.StandMode.XRAY_VLESS,
            baselineOperationId = 1L,
            baselineSessionId = "777:1",
            observation = validOffObs,
        )
        assertTrue(
            runCatching {
                StandCheckContract.verifyModeOutcome(
                    mode = StandCheckContract.StandMode.XRAY_VLESS,
                    baselineOperationId = 1L,
                    baselineSessionId = "777:1",
                    observation = validOffObs.copy(session = validSession.copy(adaptiveTrialStarts = 1L)),
                )
            }.exceptionOrNull() is AssertionError,
        )
        assertTrue(
            runCatching {
                StandCheckContract.verifyModeOutcome(
                    mode = StandCheckContract.StandMode.XRAY_VLESS,
                    baselineOperationId = 1L,
                    baselineSessionId = "777:1",
                    observation = validOffObs.copy(adaptiveProcessesRunning = true),
                )
            }.exceptionOrNull() is AssertionError,
        )
        assertTrue(
            runCatching {
                StandCheckContract.verifyModeOutcome(
                    mode = StandCheckContract.StandMode.XRAY_VLESS,
                    baselineOperationId = 1L,
                    baselineSessionId = "777:1",
                    observation = validOffObs.copy(adaptiveHistoryFileExists = true),
                )
            }.exceptionOrNull() is AssertionError,
        )
    }
}
