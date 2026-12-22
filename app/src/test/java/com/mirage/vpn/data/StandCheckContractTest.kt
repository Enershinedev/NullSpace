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
}
