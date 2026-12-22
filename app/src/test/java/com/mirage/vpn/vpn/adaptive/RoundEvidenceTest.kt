package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.LatencyTester
import com.mirage.vpn.core.ProbeAttemptEvent
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class RoundEvidenceTest {

    @Test
    fun bothTransportTimeoutsProduceBothTransportFailuresWithoutLeakingExceptionText() = runBlocking {
        val debugEvents = mutableListOf<Pair<ProbeDestination, ProbeAttemptEvent>>()
        val collector = RoundEvidenceCollector(
            roundId = 7L,
            operationId = 2L,
            revision = 11L,
            startedElapsedMs = 500L,
            debugAttemptHook = { dst, ev -> debugEvents.add(dst to ev) },
        )
        var now = 500L
        val roundResult = LatencyTester.probeEndpointsRound(
            secondaryDelayMs = 0L,
            nowElapsedMs = { now.also { now += 120L } },
            onAttempt = collector::onAttemptEvent,
            onOutcome = collector::recordOutcome,
        ) { _ ->
            ActiveProbe.failure(ProbeStage.CONNECT, SocketTimeoutException("secret-endpoint-10.0.0.1"))
        }

        val evidence = collector.finish(roundResult)
        assertEquals(7L, evidence.roundId)
        assertEquals(2L, evidence.operationId)
        assertEquals(11L, evidence.revision)
        assertEquals(ProbeVerdict.TRANSPORT, evidence.verdict)
        assertTrue(evidence.bothTransportFailures)
        assertTrue(evidence.primary?.timedOut == true)
        assertTrue(evidence.secondary?.timedOut == true)
        assertEquals(120L, evidence.durationMs)
        assertFalse(evidence.toString().contains("secret-endpoint-10.0.0.1"))
        assertEquals(
            listOf(
                ProbeDestination.PRIMARY to ProbeAttemptEvent.STARTED,
                ProbeDestination.PRIMARY to ProbeAttemptEvent.TIMEOUT,
                ProbeDestination.SECONDARY to ProbeAttemptEvent.STARTED,
                ProbeDestination.SECONDARY to ProbeAttemptEvent.TIMEOUT,
            ),
            debugEvents,
        )
    }

    @Test
    fun primaryTargetAndSecondaryTransportDoNotCountAsBothTransportFailures() = runBlocking {
        val collector = RoundEvidenceCollector(
            roundId = 8L,
            operationId = 2L,
            revision = 11L,
            startedElapsedMs = 1000L,
        )
        val roundResult = LatencyTester.probeEndpointsRound(
            secondaryDelayMs = 0L,
            nowElapsedMs = { 1050L },
            onAttempt = collector::onAttemptEvent,
            onOutcome = collector::recordOutcome,
        ) { url ->
            if (url == LatencyTester.TEST_URL) {
                ActiveProbe.failure(ProbeStage.HTTP, IllegalStateException("HTTP 200"))
            } else {
                ActiveProbe.failure(ProbeStage.CONNECT, SocketTimeoutException())
            }
        }

        val evidence = collector.finish(roundResult)
        assertEquals(ProbeVerdict.TARGET, evidence.verdict)
        assertFalse(evidence.bothTransportFailures)
        assertEquals(ProbeVerdict.TARGET, evidence.primary?.verdict)
        assertEquals(ProbeVerdict.TRANSPORT, evidence.secondary?.verdict)
    }

    @Test
    fun cancellationDuringReadMarksEvidenceCancelled() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val collector = RoundEvidenceCollector(
            roundId = 9L,
            operationId = 3L,
            revision = 12L,
            startedElapsedMs = 2000L,
        )
        val job = async {
            LatencyTester.probeEndpointsRound(
                secondaryDelayMs = 750L,
                nowElapsedMs = { 2000L },
                onAttempt = collector::onAttemptEvent,
                onOutcome = collector::recordOutcome,
            ) { _ ->
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancel(CancellationException("stop"))
        val caught = runCatching { job.await() }.exceptionOrNull()
        assertTrue(caught is CancellationException)

        val evidence = collector.finishCancelled(finishedElapsedMs = 2040L)
        assertTrue(evidence.cancelled)
        assertNull(evidence.verdict)
        assertFalse(evidence.bothTransportFailures)
        assertTrue(evidence.primary?.cancelled == true)
        assertEquals(40L, evidence.durationMs)
    }
}
