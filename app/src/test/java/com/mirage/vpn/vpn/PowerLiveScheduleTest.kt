package com.mirage.vpn.vpn

import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.vpn.adaptive.SearchLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты этапа 09 · POWER-LIVE: реальные интервалы энергосбережения, idle HEV,
 * защита от мигания экрана, отсутствие лишних IPC/уведомлений и бюджеты BASE.
 */
class PowerLiveScheduleTest {

    @Test
    fun notificationSwitchesOnceToStaticTextWhenScreenOffOrDoze() {
        val updates = TrafficNotificationUpdates()
        val firstStatic = updates.next(
            nowMs = 1_000L,
            observing = false,
            dozing = false,
            idle = true,
            interactive = false,
            staticText = { "ProfileA" },
            text = { "ProfileA • ↓ 10 КБ/с ↑ 5 КБ/с" },
        )
        assertEquals("ProfileA", firstStatic)

        // За 8 виртуальных часов с погашенным экраном / в Doze повторных обновлений скорости 0.
        var extraNotifications = 0
        for (t in 2_000L..28_800_000L step 30_000L) {
            val next = updates.next(
                nowMs = t,
                observing = false,
                dozing = (t % 120_000L == 0L),
                idle = (t % 60_000L == 0L),
                interactive = false,
                staticText = { "ProfileA" },
                text = { "ProfileA • ↓ 50 КБ/с ↑ 20 КБ/с" },
            )
            if (next != null) extraNotifications++
        }
        assertEquals(0, extraNotifications)
    }

    @Test
    fun trafficObservationLeaseExpiresAfter20SecondsAndRestoresOnRenew() {
        val obs = TrafficObservation()
        val t0 = 1_000_000_000L
        obs.update(atNs = t0, active = true, nowNs = t0 + 1_000_000L)
        assertTrue(obs.tokenAt(t0 + 19_000_000_000L) != null)
        assertNull(obs.tokenAt(t0 + 20_000_000_000L))
        // Повторное открытие экрана возобновляет наблюдение.
        val t1 = t0 + 25_000_000_000L
        obs.update(atNs = t1, active = true, nowNs = t1 + 1_000_000L)
        assertTrue(obs.tokenAt(t1 + 2_000_000_000L) != null)
    }

    @Test
    fun screenOnDuringBackoffWakesImmediatelyWhileRapidFlapsAreThrottled() {
        val base = 15_000L
        assertTrue(shouldTreatScreenOnAsUrgent(hasOutage = true, elapsedSinceVerifiedProbeMs = 500L, baseIntervalMs = base))
        assertTrue(shouldTreatScreenOnAsUrgent(hasOutage = false, elapsedSinceVerifiedProbeMs = null, baseIntervalMs = base))
        assertTrue(shouldTreatScreenOnAsUrgent(hasOutage = false, elapsedSinceVerifiedProbeMs = base, baseIntervalMs = base))
        assertFalse(shouldTreatScreenOnAsUrgent(hasOutage = false, elapsedSinceVerifiedProbeMs = 500L, baseIntervalMs = base))

        // 100 быстрых циклов SCREEN_OFF(500мс) / SCREEN_ON(500мс) при здоровом туннеле.
        var lastVerifiedAt = 0L
        var now = 0L
        var probes = 0
        repeat(100) {
            now += 500L // screen off
            now += 500L // screen on
            val urgent = shouldTreatScreenOnAsUrgent(false, now - lastVerifiedAt, base)
            if (urgent) {
                probes++
                lastVerifiedAt = now
            }
        }
        assertTrue("Ожидалось <= 7 проб вместо 100, получено: $probes", probes <= 7)
    }

    @Test
    fun idleHevPollingAndScreenOffDozeProbesSaveBudgetAndRecoverImmediatelyOnTraffic() {
        val base = 15_000L
        val windowMs = 8L * 3_600_000L

        // Idle HEV polling: INTERACTIVE adaptive 5s (5760 вместо 11520), SCREEN_OFF adaptive 30s (960 вместо 1920).
        assertEquals(5_000L, statsPollIntervalMs(observing = false, interactive = true, dozing = false, adaptiveMonitorActive = true, idle = true))
        assertEquals(2_500L, statsPollIntervalMs(observing = false, interactive = true, dozing = false, adaptiveMonitorActive = true, idle = false))
        assertEquals(30_000L, statsPollIntervalMs(observing = false, interactive = false, dozing = false, adaptiveMonitorActive = true, idle = true))
        assertEquals(15_000L, statsPollIntervalMs(observing = false, interactive = false, dozing = false, adaptiveMonitorActive = true, idle = false))
        assertEquals(30_000L, statsPollIntervalMs(observing = false, interactive = false, dozing = true, adaptiveMonitorActive = true, idle = false))

        // Плановые HTTPS-пробы за 8 ч (база 1.1.0 vs 1.2.0 POWER-LIVE).
        val (screenOffProbes, _) = simulateAdaptiveMonitor(windowMs, base, MonitorPowerState.SCREEN_OFF, bidi = false)
        val (dozeProbes, _) = simulateAdaptiveMonitor(windowMs, base, MonitorPowerState.DOZE, bidi = false)
        val (_, dozeBidiWakes) = simulateAdaptiveMonitor(windowMs, base, MonitorPowerState.DOZE, bidi = true)

        assertEquals(480, screenOffProbes) // было 960 (-50.0%)
        assertEquals(160, dozeProbes) // было 240 (-33.3%)
        assertEquals(160, dozeBidiWakes) // было 1920 (-91.7%)
        println(
            "[POWER_LIVE] screenOffProbes=$screenOffProbes (base=960, -50.0%, maxSilentDetect=60s) " +
                "dozeProbes=$dozeProbes (base=240, -33.3%, maxSilentDetect=180s) " +
                "dozeBidiWakes=$dozeBidiWakes (base=1920, -91.7%)",
        )
    }

    @Test
    fun localFaultInDozeWakesRepairImmediately() {
        val rc = RecoveryCoordinator { 10_000L }
        rc.update(PhysicalLink("wifi", "WIFI", validated = true))
        rc.take()
        assertTrue(rc.localSignal())
        assertEquals(0L, rc.delayMs())
    }

    @Test
    fun baseSearchLedgerBudgetsAreNeverExceededAcross8Hours() {
        var ledger = SearchLedger()
        val nowStart = 0L
        val windowMs = 8L * 3_600_000L
        val probeTimes = mutableListOf<Long>()
        val switchTimes = mutableListOf<Long>()

        for (t in nowStart until windowMs step 5_000L) {
            val screenOff = (t / 900_000L) % 2L == 1L
            if (ledger.canLaunchProbe(t, screenOffOrPowerSave = screenOff)) {
                val key = CandidateKey("fp_${t % 3}", StrategyId.BASE, EngineKind.XRAY)
                ledger = ledger.recordProbeLaunch(key, t)
                probeTimes.add(t)
                if (ledger.canSwitch(t) && t % 60_000L == 0L) {
                    ledger = ledger.recordSwitchAdmitted(t)
                    switchTimes.add(t)
                }
            }
            // Проверка скользящих окон для проб и переходов.
            assertTrue("<= 6 проб / 2 мин @ $t", probeTimes.count { t - it < 120_000L } <= 6)
            assertTrue("<= 18 проб / 30 мин @ $t", probeTimes.count { t - it < 1_800_000L } <= 18)
            assertTrue("<= 2 переходов / 2 мин @ $t", switchTimes.count { t - it < 120_000L } <= 2)
            assertTrue("<= 4 переходов / 30 мин @ $t", switchTimes.count { t - it < 1_800_000L } <= 4)
            if (switchTimes.size >= 2) {
                assertTrue(
                    "Минимум 15 с между переходами",
                    switchTimes.last() - switchTimes[switchTimes.size - 2] >= 15_000L,
                )
            }
        }
        // Отдельно проверим 15-минутный потолок при постоянно выключенном экране.
        var screenOffLedger = SearchLedger()
        var launchedOff = 0
        for (t in 0L until 900_000L step 5_000L) {
            if (screenOffLedger.canLaunchProbe(t, screenOffOrPowerSave = true)) {
                screenOffLedger = screenOffLedger.recordProbeLaunch(
                    CandidateKey("off_$t", StrategyId.BASE, EngineKind.XRAY),
                    t,
                )
                launchedOff++
            }
        }
        assertEquals("<= 4 пробы / 15 мин при выключенном экране", 4, launchedOff)
    }

    private fun simulateAdaptiveMonitor(
        windowMs: Long,
        baseMs: Long,
        power: MonitorPowerState,
        bidi: Boolean,
    ): Pair<Int, Int> {
        var now = 0L
        var lastVerified = 0L
        var probes = 0
        var wakes = 0
        while (true) {
            val wait = adaptiveProbeDelayMs(baseMs, now - lastVerified, false, power, bidi)
            if (wait > 0L) {
                if (now + wait > windowMs) break
                now += wait
                wakes++
            } else {
                probes++
                lastVerified = now
            }
        }
        return probes to wakes
    }
}
