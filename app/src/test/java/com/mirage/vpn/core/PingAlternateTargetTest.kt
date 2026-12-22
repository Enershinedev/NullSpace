package com.mirage.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PingAlternateTargetTest {
    @Test fun onlyFailedProfilesAreRetriedAndResultsKeepTheirPositions() = runBlocking {
        val targets = (1..4).map { XrayPingTarget(it.toString(), "proxy") }
        val failed = PingProbeResult(null, "timeout")
        val calls = mutableListOf<String>()
        val results = LatencyTester.pingWithAlternateTarget(targets) { candidates, url ->
            calls.add(url)
            if (calls.size == 1) {
                assertEquals(targets, candidates)
                listOf(PingProbeResult(15), failed, PingProbeResult(32), failed)
            } else {
                assertEquals(listOf(targets[1], targets[3]), candidates)
                listOf(PingProbeResult(41), failed)
            }
        }
        assertEquals(listOf(15L, 41L, 32L, null), results.map { it.delayMs })
        assertEquals(2, calls.distinct().size)
    }

    @Test fun bothQuickTargetsTimeoutWithoutConfirmingAccess() = runBlocking {
        val urls = mutableSetOf<String>()
        val result = LatencyTester.pingWithAlternateTarget(listOf(XrayPingTarget("fixture", "proxy"))) { _, url ->
            urls.add(url)
            listOf(PingProbeResult(null, "timeout"))
        }.single()
        assertEquals(2, urls.size)
        assertNull(result.delayMs)
        assertEquals(PingFailure.INCONCLUSIVE, result.failure)
    }

    @Test fun workingProfilesUseOnlyOneTarget() = runBlocking {
        var calls = 0
        LatencyTester.pingWithAlternateTarget(listOf(XrayPingTarget("fixture", "proxy"))) { _, _ ->
            calls++
            listOf(PingProbeResult(5))
        }
        assertEquals(1, calls)
    }

    @Test fun alternateTargetFailureKeepsThePrimaryResults() = runBlocking {
        val expected = listOf(PingProbeResult(15), PingProbeResult(null, "timeout"))
        var calls = 0
        val results = LatencyTester.pingWithAlternateTarget(List(2) { XrayPingTarget("$it", "proxy") }) { _, _ ->
            if (calls++ == 0) expected else error("Second target unavailable")
        }
        assertEquals(expected, results)
    }

    @Test fun primaryAndSecondaryTargetsAreQueriedInOrderOnFailure() = runBlocking {
        val urls = mutableListOf<String>()
        LatencyTester.pingWithAlternateTarget(listOf(XrayPingTarget("fixture", "proxy"))) { _, url ->
            urls.add(url)
            listOf(PingProbeResult(null, "timeout"))
        }
        assertEquals(2, urls.size)
        assertEquals(LatencyTester.TEST_URL, urls[0])
        assertNotEquals(LatencyTester.TEST_URL, urls[1])
    }
}
