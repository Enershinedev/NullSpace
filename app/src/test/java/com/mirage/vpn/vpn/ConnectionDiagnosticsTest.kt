package com.mirage.vpn.vpn

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.data.ConnectionHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class ConnectionDiagnosticsTest {

    @Test fun physicalLossOverridesPartialAndOptionalStateRoundTrips() {
        val partial = ConnectionDiagnosticState.PARTIAL
        assertEquals(ConnectionDiagnosticState.NO_INTERNET, ConnectionDiagnostics.forSnapshot(ConnectionHealth.OFFLINE, partial))
        assertEquals(partial, ConnectionDiagnostics.forSnapshot(ConnectionHealth.HEALTHY, partial))
        val snapshot = com.mirage.vpn.data.VpnStatusSnapshot(
            state = com.mirage.vpn.data.VpnConnectionState.RUNNING, diagnosticStateName = partial.name,
        )
        val json = com.mirage.vpn.data.LibraryJsonCodec.serializeVpnState(snapshot)
        assertEquals(partial.name, com.mirage.vpn.data.LibraryJsonCodec.parseVpnState(json).diagnosticStateName)
        json.remove("diagnosticState")
        assertEquals(null, com.mirage.vpn.data.LibraryJsonCodec.parseVpnState(json).diagnosticStateName)
        val raw = com.mirage.vpn.data.VpnIpc.RawVpnSnapshotFields("RUNNING", diagnosticStateName = partial.name)
        assertEquals(partial.name, com.mirage.vpn.data.VpnIpc.parseSnapshotFields(raw)?.snapshot?.diagnosticStateName)
    }

    @Test fun uidStallAloneCannotConfirmPayloadFailure() {
        val result = ConnectionDiagnostics.evaluate(DiagnosticInputs(
            ConnectionHealth.HEALTHY, readyWifi, ActiveProbe.success(50), transferStalled = true,
        ))
        assertEquals(ConnectionDiagnosticState.DEGRADED, result.state)
    }

    private val readyWifi = PhysicalLink(id = "wifi-1", transport = "WIFI", validated = true)

    @Test
    fun evaluatesAllSevenDiagnosticStatesCorrectly() {
        // HEALTHY
        val healthy = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(
                health = ConnectionHealth.HEALTHY,
                link = readyWifi,
                lastProbe = ActiveProbe.success(42L),
            ),
        )
        assertEquals(ConnectionDiagnosticState.HEALTHY, healthy.state)
        assertEquals(DiagnosticCheckStatus.OK, healthy.physicalNetwork)
        assertEquals(DiagnosticCheckStatus.OK, healthy.http)

        // DEGRADED (RTT rise)
        val degraded = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(
                health = ConnectionHealth.HEALTHY,
                link = readyWifi,
                lastProbe = ActiveProbe.success(900L),
                rttDegraded = true,
            ),
        )
        assertEquals(ConnectionDiagnosticState.DEGRADED, degraded.state)
        assertEquals(DiagnosticCheckStatus.DEGRADED, degraded.http)

        // PARTIAL (204 ok + stall)
        val partial = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(
                health = ConnectionHealth.HEALTHY,
                link = readyWifi,
                lastProbe = ActiveProbe.success(60L),
                partialConnectivity = true,
                transferStalled = true,
            ),
        )
        assertEquals(ConnectionDiagnosticState.PARTIAL, partial.state)
        assertEquals(DiagnosticCheckStatus.DEGRADED, partial.payload)

        // UNREACHABLE
        val unreachable = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(
                health = ConnectionHealth.PATH_UNAVAILABLE,
                link = readyWifi,
                lastProbe = ActiveProbe.failure(ProbeStage.CONNECT, IOException("refused")),
            ),
        )
        assertEquals(ConnectionDiagnosticState.UNREACHABLE, unreachable.state)
        assertEquals(DiagnosticCheckStatus.FAILED, unreachable.connect)

        // NO_INTERNET
        val noNet = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(
                health = ConnectionHealth.OFFLINE,
                link = PhysicalLink(),
            ),
        )
        assertEquals(ConnectionDiagnosticState.NO_INTERNET, noNet.state)
        assertEquals(DiagnosticCheckStatus.FAILED, noNet.physicalNetwork)

        // RECOVERING
        val recovering = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(
                health = ConnectionHealth.RECONNECTING,
                link = readyWifi,
            ),
        )
        assertEquals(ConnectionDiagnosticState.RECOVERING, recovering.state)

        // UNKNOWN
        val unknown = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(
                health = ConnectionHealth.CHECKING,
                link = readyWifi,
            ),
        )
        assertEquals(ConnectionDiagnosticState.UNKNOWN, unknown.state)
    }

    @Test
    fun distinguishesDnsTlsAndLocalCoreFailures() {
        val dnsReport = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(
                health = ConnectionHealth.PROBE_ERROR,
                link = readyWifi,
                lastProbe = ActiveProbe.failure(ProbeStage.CONNECT, UnknownHostException("nxdomain")),
            ),
        )
        assertEquals(DiagnosticCheckStatus.FAILED, dnsReport.dns)
        assertTrue(dnsReport.summary.contains("DNS"))

        val tlsReport = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(
                health = ConnectionHealth.PROBE_ERROR,
                link = readyWifi,
                lastProbe = ActiveProbe.failure(ProbeStage.TLS, SSLException("handshake fail")),
            ),
        )
        assertEquals(DiagnosticCheckStatus.FAILED, tlsReport.tls)
        assertTrue(tlsReport.summary.contains("TLS"))

        val hevReport = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(
                health = ConnectionHealth.LOCAL_ERROR,
                link = readyWifi,
                localFault = Fault.HEV,
            ),
        )
        assertEquals(DiagnosticCheckStatus.FAILED, hevReport.hevBridge)
        assertEquals(ConnectionDiagnosticState.UNREACHABLE, hevReport.state)
    }
}
