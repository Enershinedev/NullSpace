package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

// A synthetic session can request recovery in any variant. The Release policy must
// reject the wave before launching a control probe, reserving slots or touching a server.
internal fun PlannedWave.assertPlanningDenied() {
    assertFalse(BuildConfig.DEBUG)
    assertEquals(AdaptiveReason.POLICY_CHANGED, failureReason)
    assertTrue(candidates.isEmpty())
    assertFalse(anyEligibleInScope)
}

private fun AdaptiveState.assertNoSearch(previousStarts: List<Long>) {
    assertFalse(BuildConfig.DEBUG)
    assertEquals(AdaptivePhase.BACKOFF, phase)
    assertEquals(AdaptiveReason.POLICY_CHANGED, reason)
    assertTrue(inFlight.isEmpty())
    assertNull(controlProbeRequestId)
    assertNull(pendingWinner)
    assertTrue(ledger.reservedLaunches.isEmpty())
    assertEquals(previousStarts, ledger.probeStarts)
    if (held) assertTrue(trafficHeld)
}

internal fun AdaptiveTransition.assertSearchDenied(previousStarts: List<Long> = emptyList()) {
    state.assertNoSearch(previousStarts)
    assertTrue(effects.none {
        it is AdaptiveEffect.LaunchTrial || it is AdaptiveEffect.ProbeCurrent ||
            it is AdaptiveEffect.Admit || it is AdaptiveEffect.WouldSwitch
    })
}

internal fun AdaptiveRuntime.assertSearchDenied() {
    currentState.assertNoSearch(emptyList())
    assertFalse(isSearchInFlight())
}

internal suspend fun AdaptiveRuntime.awaitSignal(signal: Deferred<Unit>, name: String) {
    // Propagate failure or cancellation of the producer and diagnose a missing callback.
    val received = withTimeoutOrNull(5_000L) { signal.await() }
    check(received != null) {
        val state = currentState
        "Missing $name in ${state.phase} (${state.reason}), in flight: ${state.inFlight.size}"
    }
}

internal suspend fun CoroutineScope.finishTestJobs() {
    val owner = coroutineContext.job
    withTimeout(5_000L) { owner.cancelAndJoin() }
    assertTrue(owner.isCompleted)
    assertTrue(owner.children.none())
}

internal fun assertPreAdoptPolicy(result: AdaptivePreAdoptResult) {
    if (BuildConfig.DEBUG) {
        assertTrue("Expected valid pre-adopt, got $result", result is AdaptivePreAdoptResult.Valid)
    } else {
        assertEquals(AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.STRATEGY_DISALLOWED), result)
    }
}
