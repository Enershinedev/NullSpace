package com.mirage.vpn.core

import com.mirage.vpn.data.SocksCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.SocketTimeoutException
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

    @Test fun oneTargetErrorPreventsTransportDiagnosisInEitherOrder() {
        val target = ActiveProbe.failure(ProbeStage.HTTP, IllegalStateException())
        val transport = ActiveProbe.failure(ProbeStage.CONNECT, SocketTimeoutException())
        for (pair in listOf(listOf(target, transport), listOf(transport, target))) {
            var index = 0
            assertEquals(ProbeVerdict.TARGET, LatencyTester.probeEndpoints { pair[index++] }.verdict)
        }
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNotAFailedProbe() {
        LatencyTester.probeEndpoints { throw CancellationException() }
    }
}
