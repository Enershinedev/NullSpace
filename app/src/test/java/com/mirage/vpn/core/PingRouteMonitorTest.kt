package com.mirage.vpn.core

import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.PingNetworkType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PingRouteMonitorTest {

    @Test
    fun distinguishesStableKnownStableUnknownAndProvenRouteChange() {
        var active: PingRouteMonitor.RawRouteState? =
            PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true)
        val monitor = PingRouteMonitor(readActive = { active })

        val s1 = monitor.observe()
        val s2 = monitor.observe()
        assertEquals(PingRouteStability.STABLE_KNOWN, s1.compareWith(s2))
        assertEquals(PingNetworkType.WIFI, s2.type)
        assertEquals(s1.revision, s2.revision)

        // Wi-Fi -> невалидированная мобильная сеть внутри пробы
        monitor.onNetworkLost("wifi-a")
        active = PingRouteMonitor.RawRouteState("cell-unval", null, validated = false)
        monitor.onNetworkAvailable("cell-unval")
        val s3 = monitor.observe()
        assertEquals(PingRouteStability.ROUTE_CHANGED, s1.compareWith(s3))
        assertNull(s3.type)
        assertTrue(s3.revision > s1.revision)

        // Стабильно неизвестный тип (невалидированная сеть без смены) сохраняет ревизию
        val s4 = monitor.observe()
        assertEquals(PingRouteStability.STABLE_UNKNOWN, s3.compareWith(s4))
        assertNull(s4.type)
        assertEquals(s3.revision, s4.revision)
    }

    @Test
    fun detectsWifiAToWifiBAndAToBToAAndValidationLossAndLateCallback() {
        var active: PingRouteMonitor.RawRouteState? =
            PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true)
        val monitor = PingRouteMonitor(readActive = { active })

        val wifiA = monitor.observe()

        // Wi-Fi A -> Wi-Fi B (даже если callback задержался)
        active = PingRouteMonitor.RawRouteState("wifi-b", PingNetworkType.WIFI, validated = true)
        val wifiB = monitor.observe()
        assertEquals(PingRouteStability.ROUTE_CHANGED, wifiA.compareWith(wifiB))
        assertFalse(wifiA.isSameRouteAs(wifiB))
        assertNotEquals(wifiA.ephemeralToken, wifiB.ephemeralToken)

        // Возврат на Wi-Fi A через callback (A -> B -> A): ревизия выросла
        monitor.onNetworkLost("wifi-b")
        active = PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true)
        monitor.onNetworkAvailable("wifi-a")
        monitor.onCapabilitiesChanged("wifi-a", PingNetworkType.WIFI, validated = true)
        val wifiAAgain = monitor.observe()
        assertEquals(PingRouteStability.ROUTE_CHANGED, wifiA.compareWith(wifiAAgain))
        assertTrue(wifiAAgain.revision > wifiA.revision)

        // Потеря валидации на том же Wi-Fi A
        active = PingRouteMonitor.RawRouteState("wifi-a", null, validated = false)
        monitor.onCapabilitiesChanged("wifi-a", null, validated = false)
        val lostValidation = monitor.observe()
        assertEquals(PingRouteStability.ROUTE_CHANGED, wifiAAgain.compareWith(lostValidation))

        // Поздний callback от старой сети после стабилизации сдвигает ревизию
        val beforeLate = monitor.observe()
        monitor.onCapabilitiesChanged("wifi-b", PingNetworkType.WIFI, validated = true)
        val afterLate = monitor.observe()
        assertEquals(PingRouteStability.ROUTE_CHANGED, beforeLate.compareWith(afterLate))
    }

    @Test
    fun measurePingMarksRouteChangeAndPreservesStableUnknownForSocksHttps() = runBlocking {
        var active: PingRouteMonitor.RawRouteState? =
            PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true)
        val monitor = PingRouteMonitor(readActive = { active })

        // Wi-Fi -> невалидированная мобильная сеть внутри SOCKS_HTTPS пробы
        val changed = LatencyTester.measurePing(
            network = monitor,
            engine = PingEngine.NATIVE_HY2,
            hy2ViaXray = false,
            nowMs = { 5_000L },
        ) {
            monitor.onNetworkLost("wifi-a")
            active = PingRouteMonitor.RawRouteState("cell-1", null, validated = false)
            monitor.onNetworkAvailable("cell-1")
            PingProbeResult(42L)
        }
        assertEquals(PingRouteStability.ROUTE_CHANGED, changed.routeStability)
        assertNull(changed.measurement?.networkType)
        assertEquals(PingMethod.SOCKS_HTTPS, changed.measurement?.method)

        // Стабильно неизвестная сеть (без смены внутри пробы)
        val stableUnknown = LatencyTester.measurePing(
            network = monitor,
            engine = PingEngine.NATIVE_HY2,
            hy2ViaXray = false,
            nowMs = { 6_000L },
        ) {
            PingProbeResult(55L)
        }
        assertEquals(PingRouteStability.STABLE_UNKNOWN, stableUnknown.routeStability)
        assertNull(stableUnknown.measurement?.networkType)
        assertEquals(PingMethod.SOCKS_HTTPS, stableUnknown.measurement?.method)
    }
}
