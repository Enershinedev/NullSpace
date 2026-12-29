package com.mirage.vpn.core

import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.vpn.TunnelCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread

class ActiveProbeTest {
    @Test fun missingCredentialsAreLocal() = runBlocking {
        assertEquals(ProbeVerdict.LOCAL, LatencyTester.probeActive(null, 500).verdict)
    }

    @Test fun probeStopsAtHeadersEvenIfPeerKeepsConnectionOpenOrRedirects() {
        for (code in listOf(204, 302)) {
            val location = if (code == 302) "Location: https://example.org/other\r\n" else ""
            val headers = "HTTP/1.1 $code Test\r\n${location}\r\n".byteInputStream()
            val input = object : java.io.InputStream() {
                override fun read(): Int = headers.read().also { if (it == -1) throw SocketTimeoutException() }
            }
            assertEquals(code, Socks5Client.readStatusResponse(input).statusCode)
        }
    }

    @Test fun anInvalidStatusLineCannotConfirmReachability() {
        for (line in listOf("\r\nHTTP/1.1 204 OK", "other 204 OK", "HTTP/1.1 +204 OK", "HTTP/1.1 0204 OK")) {
            assertTrue(runCatching { Socks5Client.readStatusResponse((line + "\r\n\r\n").byteInputStream()) }.isFailure)
        }
    }

    @Test fun lateLocalTimeoutCannotDiscardAnAlreadyRunningSuccessfulSecondary() = runBlocking {
        val secondaryStarted = CompletableDeferred<Unit>()
        val primaryFailed = CompletableDeferred<Unit>()
        val result = LatencyTester.probeEndpoints(secondaryDelayMs = 0, onAttempt = { target, event ->
            if (target == ProbeDestination.PRIMARY && event == ProbeAttemptEvent.TIMEOUT) primaryFailed.complete(Unit)
        }) { url ->
            if (url == LatencyTester.TEST_URL) {
                secondaryStarted.await()
                ActiveProbe.failure(ProbeStage.LOCAL, SocketTimeoutException())
            } else {
                secondaryStarted.complete(Unit)
                primaryFailed.await()
                kotlinx.coroutines.yield()
                ActiveProbe.success(45L)
            }
        }
        assertEquals(ProbeVerdict.SUCCESS, result.verdict)
        assertEquals(ProbeDestination.SECONDARY, result.destination)
    }

    @Test fun transportTimeoutAndSuccessInEitherOrderVerifyTheTunnel() = runBlocking {
        for (primaryWins in listOf(false, true)) {
            val result = LatencyTester.probeEndpoints(secondaryDelayMs = 0) { url ->
                if ((url == LatencyTester.TEST_URL) == primaryWins) ActiveProbe.success(42)
                else ActiveProbe.failure(ProbeStage.TLS, SocketTimeoutException())
            }
            assertEquals(ProbeVerdict.SUCCESS, result.verdict)
        }
    }

    @Test fun socketFailureAfterCancellationIsLoggedAsCancelled() = runBlocking {
        val secondaryStarted = CompletableDeferred<Unit>()
        val events = mutableListOf<ProbeAttemptEvent>()
        val result = LatencyTester.probeEndpoints(secondaryDelayMs = 0, onAttempt = { target, event ->
            if (target == ProbeDestination.SECONDARY) events.add(event)
        }) { url ->
            if (url == LatencyTester.TEST_URL) {
                secondaryStarted.await()
                ActiveProbe.success(50)
            } else {
                secondaryStarted.complete(Unit)
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    // Closing the losing socket can return an I/O failure to the probe.
                    ActiveProbe.failure(ProbeStage.TLS, java.net.SocketException("closed"))
                }
            }
        }
        assertEquals(ProbeVerdict.SUCCESS, result.verdict)
        assertEquals(listOf(ProbeAttemptEvent.STARTED, ProbeAttemptEvent.CANCELLED), events)
    }

    @Test fun deadlineCancellationCannotTurnIntoATlsErrorFromClosingTheSocket() = runBlocking {
        kotlinx.coroutines.supervisorScope {
            val started = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val attempt = async {
                LatencyTester.awaitProbeIo(close = { closed.complete(Unit) }) {
                    started.complete(Unit)
                    // Simulate a blocking TLS read unblocked by close at the deadline.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        closed.await()
                        throw SSLHandshakeException("socket closed")
                    }
                }
            }
            started.await()
            attempt.cancel(CancellationException("deadline"))
            assertTrue(runCatching { attempt.await() }.exceptionOrNull() is CancellationException)
            assertTrue(closed.isCompleted)
        }
    }

    @Test fun genuineTlsFailureStillReachesTheClassifierBeforeDeadline() = runBlocking {
        val error = SSLHandshakeException("certificate")
        val result = runCatching { LatencyTester.awaitProbeIo(close = {}) { throw error } }
        val received = checkNotNull(result.exceptionOrNull())
        assertTrue(received is SSLHandshakeException)
        assertEquals(error.message, received.message)
        assertEquals(ProbeVerdict.TARGET, ProbeStage.TLS.classify(received))
    }

    @Test fun authenticationFailureDoesNotProbeSecondTarget() = runBlocking {
        ServerSocket(0).use { server ->
            val t = thread(isDaemon = true) {
                server.accept().use { socket ->
                    socket.getInputStream().read()
                    socket.getOutputStream().write(byteArrayOf(5, -1))
                }
            }
            val result = LatencyTester.probeActive(SocksCredentials(server.localPort, "u", "p"), 1000)
            assertEquals(ProbeVerdict.LOCAL, result.verdict)
            assertEquals(ProbeStage.LOCAL, result.stage)
            t.join(1500)
        }
    }

    @Test fun timeoutDependsOnStageAndTlsOrHttpErrorsAreInconclusive() {
        val timeout = SocketTimeoutException()
        assertEquals(ProbeVerdict.LOCAL, ProbeStage.LOCAL.classify(timeout))
        assertEquals(ProbeVerdict.TRANSPORT, ProbeStage.CONNECT.classify(timeout))
        assertEquals(ProbeVerdict.TRANSPORT, ProbeStage.TLS.classify(timeout))
        assertEquals(ProbeVerdict.TARGET, ProbeStage.TLS.classify(SSLHandshakeException("test")))
        assertEquals(ProbeVerdict.TARGET, ProbeStage.HTTP.classify(IllegalStateException("HTTP 200")))
    }

    @Test fun oneTargetErrorPreventsTransportDiagnosisInEitherOrder() = runBlocking {
        val transport = ActiveProbe.failure(ProbeStage.CONNECT, SocketTimeoutException())
        val targetErrors = listOf(
            ActiveProbe.failure(ProbeStage.HTTP, IllegalStateException()),
            ActiveProbe.failure(ProbeStage.TLS, SSLHandshakeException("test")),
            ActiveProbe.failure(ProbeStage.CONNECT, UnknownHostException()),
        )
        for (target in targetErrors) {
            for ((primary, secondary) in listOf(target to transport, transport to target)) {
                assertEquals(ProbeVerdict.TARGET, LatencyTester.probeEndpoints { url ->
                    if (url == LatencyTester.TEST_URL) primary else secondary
                }.verdict)
            }
        }
    }

    @Test fun secondaryCanSucceedWhilePrimaryIsPendingAndCancelsIt() = runBlocking {
        val primaryStarted = CompletableDeferred<Unit>()
        val primaryClosed = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val events = mutableListOf<Pair<ProbeDestination, ProbeAttemptEvent>>()
        val response = withTimeout(3_000) {
            LatencyTester.probeEndpoints(secondaryDelayMs = 50, onAttempt = { target, event ->
                events.add(target to event)
            }) { url ->
                calls.add(url)
                if (url == LatencyTester.TEST_URL) {
                    try {
                        primaryStarted.complete(Unit)
                        awaitCancellation()
                    } finally {
                        primaryClosed.complete(Unit)
                    }
                } else {
                    primaryStarted.await()
                    ActiveProbe.success(25L)
                }
            }
        }
        assertEquals(25L, response.result.getOrThrow())
        assertEquals(ProbeDestination.SECONDARY, response.destination)
        assertEquals(2, calls.size)
        assertEquals(1, calls.count { it == LatencyTester.TEST_URL })
        assertEquals(listOf(
            ProbeDestination.PRIMARY to ProbeAttemptEvent.STARTED,
            ProbeDestination.SECONDARY to ProbeAttemptEvent.STARTED,
            ProbeDestination.SECONDARY to ProbeAttemptEvent.SUCCESS,
            ProbeDestination.PRIMARY to ProbeAttemptEvent.CANCELLED,
        ), events)
        assertTrue(primaryClosed.isCompleted)
    }

    @Test fun twoTransportTimeoutsReturnOneSecondaryFailure() = runBlocking {
        val primaryError = SocketTimeoutException()
        val secondaryError = SocketTimeoutException()
        val events = mutableListOf<Pair<ProbeDestination, ProbeAttemptEvent>>()
        val calls = mutableListOf<ProbeDestination>()
        val result = withTimeout(2_000) {
            LatencyTester.probeEndpoints(secondaryDelayMs = 60_000, onAttempt = { target, event ->
                events.add(target to event)
            }) { url ->
                val primary = url == LatencyTester.TEST_URL
                calls.add(if (primary) ProbeDestination.PRIMARY else ProbeDestination.SECONDARY)
                ActiveProbe.failure(ProbeStage.CONNECT, if (primary) primaryError else secondaryError)
            }
        }
        assertEquals(ProbeVerdict.TRANSPORT, result.verdict)
        assertEquals(ProbeDestination.SECONDARY, result.destination)
        assertSame(secondaryError, result.result.exceptionOrNull())
        assertEquals(listOf(ProbeDestination.PRIMARY, ProbeDestination.SECONDARY), calls)
        assertEquals(listOf(
            ProbeDestination.PRIMARY to ProbeAttemptEvent.STARTED,
            ProbeDestination.PRIMARY to ProbeAttemptEvent.TIMEOUT,
            ProbeDestination.SECONDARY to ProbeAttemptEvent.STARTED,
            ProbeDestination.SECONDARY to ProbeAttemptEvent.TIMEOUT,
        ), events)
    }

    @Test fun acceptedStopCancelsBothAttemptsWithoutPublishingOrRetrying() = runBlocking {
        withTimeout(3_000) {
            val monitorScope = this
            val commands = TunnelCommands(this)
            val monitorJob = CompletableDeferred<kotlinx.coroutines.Job>()
            val bothStarted = CompletableDeferred<Unit>()
            val calls = mutableListOf<ProbeDestination>()
            val events = mutableListOf<Pair<ProbeDestination, ProbeAttemptEvent>>()
            val cancelled = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            var publications = 0
            assertTrue(commands.submit { id ->
                monitorJob.complete(monitorScope.launch {
                    try {
                        LatencyTester.probeEndpoints(secondaryDelayMs = 0, onAttempt = { target, event ->
                            events.add(target to event)
                        }) { url ->
                            calls.add(if (url == LatencyTester.TEST_URL) ProbeDestination.PRIMARY else ProbeDestination.SECONDARY)
                            if (calls.size == 2) bothStarted.complete(Unit)
                            awaitCancellation()
                        }
                        commands.commit(id) { publications++ }
                    } catch (e: CancellationException) {
                        cancelled.complete(Unit)
                        throw e
                    }
                })
            })
            val monitor = monitorJob.await()
            bothStarted.await()
            assertTrue(commands.submit(onAccepted = { monitor.cancel() }) { stopped.complete(Unit) })
            stopped.await()
            monitor.join()
            assertTrue(monitor.isCancelled)
            assertTrue(cancelled.isCompleted)
            assertEquals(0, publications)
            assertEquals(listOf(ProbeDestination.PRIMARY, ProbeDestination.SECONDARY), calls)
            assertEquals(listOf(
                ProbeDestination.PRIMARY to ProbeAttemptEvent.STARTED,
                ProbeDestination.SECONDARY to ProbeAttemptEvent.STARTED,
            ), events.take(2))
            assertEquals(4, events.size)
            assertEquals(setOf(
                ProbeDestination.PRIMARY to ProbeAttemptEvent.CANCELLED,
                ProbeDestination.SECONDARY to ProbeAttemptEvent.CANCELLED,
            ), events.drop(2).toSet())
        }
    }

    @Test fun secondaryFailureWaitsForPrimaryInsteadOfReportingTransportFailureEarly() = runBlocking {
        val secondaryReturned = CompletableDeferred<Unit>()
        val primaryResult = CompletableDeferred<ActiveProbe>()
        withTimeout(3_000) {
            val round = async {
                LatencyTester.probeEndpoints(secondaryDelayMs = 1) { url ->
                    if (url == LatencyTester.TEST_URL) primaryResult.await()
                    else {
                        secondaryReturned.complete(Unit)
                        ActiveProbe.failure(ProbeStage.CONNECT, SocketTimeoutException())
                    }
                }
            }
            secondaryReturned.await()
            assertFalse(round.isCompleted)
            primaryResult.complete(ActiveProbe.success(30L))
            assertEquals(ProbeVerdict.SUCCESS, round.await().verdict)
        }
    }

    @Test fun cancellingRoundClosesBothSocksSockets() = runBlocking {
        ServerSocket(0).use { server ->
            val connected = List(2) { CompletableDeferred<Unit>() }
            val closed = List(2) { CompletableDeferred<Int>() }
            repeat(2) { index ->
                thread(isDaemon = true) {
                    runCatching {
                        server.accept().use { socket ->
                            socket.soTimeout = 5_000
                            val input = DataInputStream(socket.getInputStream())
                            input.readFully(ByteArray(3))
                            connected[index].complete(Unit)
                            closed[index].complete(input.read())
                        }
                    }.onFailure {
                        connected[index].completeExceptionally(it)
                        closed[index].completeExceptionally(it)
                    }
                }
            }
            withTimeout(4_000) {
                val round = async { LatencyTester.probeActive(SocksCredentials(server.localPort, "u", "p"), 10_000) }
                connected.forEach { it.await() }
                round.cancelAndJoin()
                closed.forEach { assertEquals(-1, it.await()) }
            }
        }
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNotAFailedProbe() {
        runBlocking<Unit> { LatencyTester.probeEndpoints { throw CancellationException() } }
    }

    @Test fun probeEndpointsRoundRetainsBothOutcomesAndTimeoutVerdictsByStage() = runBlocking {
        val cases = listOf(
            Triple(ProbeStage.LOCAL, ProbeVerdict.LOCAL, ProbeAttemptEvent.TIMEOUT),
            Triple(ProbeStage.CONNECT, ProbeVerdict.TRANSPORT, ProbeAttemptEvent.TIMEOUT),
            Triple(ProbeStage.TLS, ProbeVerdict.TRANSPORT, ProbeAttemptEvent.TIMEOUT),
            Triple(ProbeStage.HTTP, ProbeVerdict.TARGET, ProbeAttemptEvent.TIMEOUT),
        )
        for ((stage, expectedVerdict, expectedEvent) in cases) {
            val outcome = ActiveProbe.failure(stage, SocketTimeoutException("secret-host-detail"))
                .toAttemptOutcome(ProbeDestination.PRIMARY)
            assertEquals(expectedVerdict, outcome.verdict)
            assertEquals(stage, outcome.stage)
            assertTrue(outcome.timedOut)
            assertFalse(outcome.cancelled)
            assertEquals(expectedEvent, outcome.attemptEvent())
        }

        var now = 1000L
        val round = LatencyTester.probeEndpointsRound(
            secondaryDelayMs = 0,
            nowElapsedMs = { now.also { now += 25L } },
        ) { url ->
            if (url == LatencyTester.TEST_URL) {
                ActiveProbe.failure(ProbeStage.HTTP, IllegalStateException("HTTP 403"))
            } else {
                ActiveProbe.failure(ProbeStage.CONNECT, SocketTimeoutException())
            }
        }
        assertEquals(ProbeVerdict.TARGET, round.probe.verdict)
        assertEquals(ProbeVerdict.TARGET, round.primary?.verdict)
        assertEquals(ProbeStage.HTTP, round.primary?.stage)
        assertFalse(round.primary?.timedOut == true)
        assertEquals(ProbeVerdict.TRANSPORT, round.secondary?.verdict)
        assertEquals(ProbeStage.CONNECT, round.secondary?.stage)
        assertTrue(round.secondary?.timedOut == true)
        assertEquals(25L, round.durationMs)
    }

    @Test fun earlyLocalFailureSkipsSecondaryInProbeRound() = runBlocking {
        val calls = mutableListOf<String>()
        val round = LatencyTester.probeEndpointsRound(secondaryDelayMs = 750L) { url ->
            calls.add(url)
            ActiveProbe.failure(ProbeStage.LOCAL, SocketTimeoutException())
        }
        assertEquals(listOf(LatencyTester.TEST_URL), calls)
        assertEquals(ProbeVerdict.LOCAL, round.probe.verdict)
        assertEquals(ProbeVerdict.LOCAL, round.primary?.verdict)
        assertTrue(round.primary?.timedOut == true)
        assertNull(round.secondary)
    }

    @Test fun defaultSecondaryDelayIs750MsAndPriority204CancelsOtherTarget() = runBlocking {
        val calls = mutableListOf<String>()
        val fastSuccess = LatencyTester.probeEndpointsRound { url ->
            calls.add(url)
            ActiveProbe.success(15L)
        }
        assertEquals(listOf(LatencyTester.TEST_URL), calls)
        assertEquals(ProbeVerdict.SUCCESS, fastSuccess.probe.verdict)
        assertEquals(15L, fastSuccess.primary?.latencyMs)
        assertNull(fastSuccess.secondary)

        val secondaryStarted = CompletableDeferred<Unit>()
        val round = LatencyTester.probeEndpointsRound(secondaryDelayMs = 0) { url ->
            if (url == LatencyTester.TEST_URL) {
                secondaryStarted.await()
                awaitCancellation()
            } else {
                secondaryStarted.complete(Unit)
                ActiveProbe.success(33L)
            }
        }
        assertEquals(ProbeVerdict.SUCCESS, round.probe.verdict)
        assertEquals(ProbeDestination.SECONDARY, round.probe.destination)
        assertTrue(round.primary?.cancelled == true)
        assertNull(round.primary?.verdict)
        assertEquals(ProbeVerdict.SUCCESS, round.secondary?.verdict)
        assertEquals(33L, round.secondary?.latencyMs)
    }

    @Test fun chunksRequireCrlfAtEveryBoundary() {
        val body = "1\r\nx\r\n0\r\nTrailer: ok\r\n\r\n"
        assertArrayEquals(byteArrayOf(120), Socks5Client.readChunkedBody(body.byteInputStream(), 1))
        for (i in body.indices.filter { body[it] == '\r' }) {
            assertThrows(IllegalStateException::class.java) {
                Socks5Client.readChunkedBody(body.removeRange(i, i + 1).byteInputStream(), 1)
            }
        }
    }
}
