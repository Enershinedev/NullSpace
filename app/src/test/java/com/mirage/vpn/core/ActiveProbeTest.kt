package com.mirage.vpn.core

import com.mirage.vpn.data.SocksCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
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
        val response = withTimeout(3_000) {
            LatencyTester.probeEndpoints(secondaryDelayMs = 50) { url ->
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
        assertTrue(primaryClosed.isCompleted)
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
}
