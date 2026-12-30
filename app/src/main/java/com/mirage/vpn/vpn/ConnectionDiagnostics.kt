package com.mirage.vpn.vpn

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.ConnectionHealth
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Единая модель состояния диагностики соединения NullSpace 1.1.0.
 * Дополняет [ConnectionHealth], различая деградацию задержки и частичную работу (204 OK, payload stall).
 */
enum class ConnectionDiagnosticState(val titleRu: String) {
    HEALTHY("Соединение стабильно"),
    DEGRADED("Соединение нестабильно"),
    PARTIAL("Частичная передача данных"),
    UNREACHABLE("Нет связи через VPN"),
    NO_INTERNET("Нет доступа в интернет"),
    RECOVERING("Восстановление соединения"),
    UNKNOWN("Состояние не определено"),
}

enum class DiagnosticCheckStatus { OK, DEGRADED, FAILED, UNKNOWN }

data class ConnectionDiagnosticReport(
    val state: ConnectionDiagnosticState = ConnectionDiagnosticState.UNKNOWN,
    val physicalNetwork: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN,
    val localSocks: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN,
    val vpnCore: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN,
    val hevBridge: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN,
    val dns: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN,
    val connect: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN,
    val tls: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN,
    val http: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN,
    val payload: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN,
    val transferStalled: Boolean = false,
    val routeStable: Boolean = true,
    val summary: String = ConnectionDiagnosticState.UNKNOWN.titleRu,
    val measuredAtMs: Long = 0L,
)

internal data class DiagnosticInputs(
    val health: ConnectionHealth,
    val link: PhysicalLink,
    val lastProbe: ActiveProbe? = null,
    val localFault: Fault? = null,
    val rttDegraded: Boolean = false,
    val partialConnectivity: Boolean = false,
    val transferStalled: Boolean = false,
    val routeStable: Boolean = true,
    val payloadProbeResult: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN,
    val measuredAtMs: Long = 0L,
)

internal object ConnectionDiagnostics {

    // Only an admitted round may refine a healthy snapshot. Never carry a
    // partial verdict into a new operation, local failure or offline state.
    fun forSnapshot(health: ConnectionHealth, lastRound: ConnectionDiagnosticState): ConnectionDiagnosticState =
        when (health) {
            ConnectionHealth.OFFLINE -> ConnectionDiagnosticState.NO_INTERNET
            ConnectionHealth.RECONNECTING, ConnectionHealth.SWITCHING -> ConnectionDiagnosticState.RECOVERING
            ConnectionHealth.UNVERIFIED, ConnectionHealth.CHECKING -> ConnectionDiagnosticState.UNKNOWN
            ConnectionHealth.HEALTHY, ConnectionHealth.RESTORED -> when (lastRound) {
                ConnectionDiagnosticState.PARTIAL, ConnectionDiagnosticState.DEGRADED -> lastRound
                else -> ConnectionDiagnosticState.HEALTHY
            }
            ConnectionHealth.PROBE_ERROR -> if (lastRound == ConnectionDiagnosticState.NO_INTERNET) lastRound
                else ConnectionDiagnosticState.DEGRADED
            else -> ConnectionDiagnosticState.UNREACHABLE
        }

    fun evaluate(input: DiagnosticInputs): ConnectionDiagnosticReport {
        val physical = when {
            input.link.id == null -> DiagnosticCheckStatus.FAILED
            input.link.captivePortal -> DiagnosticCheckStatus.FAILED
            !input.link.validated -> DiagnosticCheckStatus.DEGRADED
            !input.routeStable -> DiagnosticCheckStatus.DEGRADED
            else -> DiagnosticCheckStatus.OK
        }

        val coreStatus = when (input.localFault) {
            Fault.XRAY, Fault.HY2 -> DiagnosticCheckStatus.FAILED
            else -> if (input.health == ConnectionHealth.LOCAL_ERROR) DiagnosticCheckStatus.UNKNOWN else DiagnosticCheckStatus.OK
        }
        val socksStatus = when (input.localFault) {
            Fault.SOCKS -> DiagnosticCheckStatus.FAILED
            else -> if (input.lastProbe?.verdict == ProbeVerdict.LOCAL) DiagnosticCheckStatus.FAILED else DiagnosticCheckStatus.OK
        }
        val hevStatus = when (input.localFault) {
            Fault.HEV, Fault.TUN -> DiagnosticCheckStatus.FAILED
            else -> DiagnosticCheckStatus.OK
        }

        val probe = input.lastProbe
        val err = probe?.result?.exceptionOrNull()
        val isDnsFailure = err is UnknownHostException
        val isTlsFailure = err is SSLException || probe?.stage == ProbeStage.TLS && probe.verdict != ProbeVerdict.SUCCESS

        val dnsStatus = when {
            probe == null -> DiagnosticCheckStatus.UNKNOWN
            probe.verdict == ProbeVerdict.SUCCESS -> DiagnosticCheckStatus.OK
            isDnsFailure -> DiagnosticCheckStatus.FAILED
            probe.stage == ProbeStage.CONNECT && probe.verdict == ProbeVerdict.TRANSPORT -> DiagnosticCheckStatus.UNKNOWN
            else -> DiagnosticCheckStatus.UNKNOWN
        }
        val connectStatus = when {
            probe == null -> DiagnosticCheckStatus.UNKNOWN
            probe.verdict == ProbeVerdict.SUCCESS -> DiagnosticCheckStatus.OK
            probe.stage == ProbeStage.CONNECT && !isDnsFailure -> DiagnosticCheckStatus.FAILED
            probe.stage == ProbeStage.TLS || probe.stage == ProbeStage.HTTP -> DiagnosticCheckStatus.OK
            else -> DiagnosticCheckStatus.UNKNOWN
        }
        val tlsStatus = when {
            probe == null -> DiagnosticCheckStatus.UNKNOWN
            probe.verdict == ProbeVerdict.SUCCESS -> DiagnosticCheckStatus.OK
            isTlsFailure -> DiagnosticCheckStatus.FAILED
            probe.stage == ProbeStage.HTTP -> DiagnosticCheckStatus.OK
            else -> DiagnosticCheckStatus.UNKNOWN
        }
        val httpStatus = when {
            probe == null -> DiagnosticCheckStatus.UNKNOWN
            probe.verdict == ProbeVerdict.SUCCESS -> if (input.rttDegraded) DiagnosticCheckStatus.DEGRADED else DiagnosticCheckStatus.OK
            probe.stage == ProbeStage.HTTP -> DiagnosticCheckStatus.FAILED
            else -> DiagnosticCheckStatus.UNKNOWN
        }

        val payloadStatus = when {
            input.payloadProbeResult != DiagnosticCheckStatus.UNKNOWN -> input.payloadProbeResult
            input.partialConnectivity || input.transferStalled -> DiagnosticCheckStatus.DEGRADED
            probe?.verdict == ProbeVerdict.SUCCESS -> DiagnosticCheckStatus.UNKNOWN
            else -> DiagnosticCheckStatus.UNKNOWN
        }

        val state = when {
            input.health == ConnectionHealth.OFFLINE || input.link.id == null -> ConnectionDiagnosticState.NO_INTERNET
            input.health == ConnectionHealth.RECONNECTING || input.health == ConnectionHealth.SWITCHING ->
                ConnectionDiagnosticState.RECOVERING
            input.health == ConnectionHealth.LOCAL_ERROR || input.localFault != null ->
                ConnectionDiagnosticState.UNREACHABLE
            !input.link.validated && (input.health == ConnectionHealth.PROBE_ERROR || input.health == ConnectionHealth.PATH_UNAVAILABLE) ->
                ConnectionDiagnosticState.NO_INTERNET
            input.health == ConnectionHealth.PATH_UNAVAILABLE ||
                input.health == ConnectionHealth.SERVER_DOWN ||
                input.health == ConnectionHealth.EXHAUSTED -> ConnectionDiagnosticState.UNREACHABLE
            input.partialConnectivity ||
                input.payloadProbeResult == DiagnosticCheckStatus.FAILED -> ConnectionDiagnosticState.PARTIAL
            input.health == ConnectionHealth.CHECKING || input.health == ConnectionHealth.UNVERIFIED ->
                ConnectionDiagnosticState.UNKNOWN
            input.rttDegraded || input.transferStalled || !input.routeStable ||
                input.health == ConnectionHealth.PROBE_ERROR -> ConnectionDiagnosticState.DEGRADED
            input.health == ConnectionHealth.HEALTHY || input.health == ConnectionHealth.RESTORED ->
                ConnectionDiagnosticState.HEALTHY
            else -> ConnectionDiagnosticState.UNKNOWN
        }

        val summary = buildSummary(
            state = state,
            isDnsFailure = isDnsFailure,
            isTlsFailure = isTlsFailure,
            localFault = input.localFault,
            rttDegraded = input.rttDegraded,
            routeStable = input.routeStable,
            captivePortal = input.link.captivePortal,
        )
        return ConnectionDiagnosticReport(
            state = state,
            physicalNetwork = physical,
            localSocks = socksStatus,
            vpnCore = coreStatus,
            hevBridge = hevStatus,
            dns = dnsStatus,
            connect = connectStatus,
            tls = tlsStatus,
            http = httpStatus,
            payload = payloadStatus,
            transferStalled = input.transferStalled,
            routeStable = input.routeStable,
            summary = summary,
            measuredAtMs = input.measuredAtMs,
        )
    }

    private fun buildSummary(
        state: ConnectionDiagnosticState,
        isDnsFailure: Boolean,
        isTlsFailure: Boolean,
        localFault: Fault?,
        rttDegraded: Boolean,
        routeStable: Boolean,
        captivePortal: Boolean = false,
    ): String = when {
        localFault == Fault.XRAY || localFault == Fault.HY2 -> "Сбой локального VPN-ядра"
        localFault == Fault.HEV || localFault == Fault.TUN -> "Сбой локального моста TUN/HEV"
        localFault == Fault.SOCKS -> "Локальный SOCKS не отвечает"
        captivePortal -> "Сеть требует авторизации (портал)"
        state == ConnectionDiagnosticState.NO_INTERNET -> state.titleRu
        state == ConnectionDiagnosticState.PARTIAL -> "Короткие запросы проходят, но загрузка данных зависает"
        isDnsFailure -> "Не удалось разрешить адрес (DNS)"
        isTlsFailure -> "Ошибка защищённого соединения (TLS)"
        state == ConnectionDiagnosticState.DEGRADED && !routeStable -> "Нестабильный маршрут сети"
        state == ConnectionDiagnosticState.DEGRADED && rttDegraded -> "Заметно выросла задержка соединения"
        else -> state.titleRu
    }
}
