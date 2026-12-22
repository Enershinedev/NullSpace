package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.StrategyId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchLedgerTest {

    private fun key(id: String) = CandidateKey("fp_$id", StrategyId.BASE, EngineKind.XRAY)

    @Test
    fun probeBudgetsEnforce2m30mAndScreenOff15mSlidingWindows() {
        var ledger = SearchLedger()
        var now = 1_000L
        repeat(6) { i ->
            assertTrue(ledger.canLaunchProbe(now, screenOffOrPowerSave = false))
            ledger = ledger.recordProbeLaunch(key("p$i"), now)
            now += 1_000L
        }
        // 6 probes launched at 1000..6000 -> 7th blocked until 1000 + 120_000 = 121_000.
        assertFalse(ledger.canLaunchProbe(120_999L, screenOffOrPowerSave = false))
        assertEquals(121_000L, ledger.nextProbeAllowedAt(120_999L, screenOffOrPowerSave = false))
        assertTrue(ledger.canLaunchProbe(121_000L, screenOffOrPowerSave = false))

        // Screen off / power save enforces 4 per 15m (900_000 ms).
        var screenOffLedger = SearchLedger()
        repeat(4) { i ->
            screenOffLedger = screenOffLedger.recordProbeLaunch(key("s$i"), 10_000L + i * 1_000L)
        }
        assertFalse(screenOffLedger.canLaunchProbe(909_999L, screenOffOrPowerSave = true))
        assertEquals(910_000L, screenOffLedger.nextProbeAllowedAt(909_999L, screenOffOrPowerSave = true))
        assertTrue(screenOffLedger.canLaunchProbe(910_000L, screenOffOrPowerSave = true))

        // 18 per 30m (1_800_000 ms).
        var longLedger = SearchLedger()
        for (i in 0 until 18) {
            longLedger = longLedger.recordProbeLaunch(key("l$i"), 5_000L + i * 60_000L)
        }
        assertFalse(longLedger.canLaunchProbe(1_804_999L, screenOffOrPowerSave = false))
        assertEquals(1_805_000L, longLedger.nextProbeAllowedAt(1_804_999L, screenOffOrPowerSave = false))
        assertTrue(longLedger.canLaunchProbe(1_805_000L, screenOffOrPowerSave = false))
    }

    @Test
    fun switchBudgetsBlockProbesUntilSwitchSlotRecovers() {
        var ledger = SearchLedger()
        ledger = ledger.recordSwitchAdmitted(10_000L)
        // Minimum 15s spacing.
        assertFalse(ledger.canSwitch(24_999L))
        assertFalse(ledger.canLaunchProbe(24_999L, screenOffOrPowerSave = false))
        assertTrue(ledger.canSwitch(25_000L))

        ledger = ledger.recordSwitchAdmitted(25_000L)
        // 2 switches in 120s -> blocked until 10_000 + 120_000 = 130_000.
        assertFalse(ledger.canSwitch(129_999L))
        assertFalse(ledger.canLaunchProbe(129_999L, screenOffOrPowerSave = false))
        assertEquals(130_000L, ledger.nextSwitchAllowedAt(129_999L))
        assertTrue(ledger.canSwitch(130_000L))

        // 4 switches in 30m -> blocked until 10_000 + 1_800_000 = 1_810_000.
        ledger = ledger.recordSwitchAdmitted(130_000L)
        ledger = ledger.recordSwitchAdmitted(145_000L)
        assertFalse(ledger.canSwitch(1_809_999L))
        assertEquals(1_810_000L, ledger.nextSwitchAllowedAt(1_809_999L))
        assertTrue(ledger.canSwitch(1_810_000L))
    }

    @Test
    fun keyCooldownsNonPenalizedOutcomesAndNetworkResetWorkAsSpecified() {
        val k1 = key("1")
        val k2 = key("2")
        var ledger = SearchLedger()

        // TRANSPORT: 60s -> 300s -> 900s.
        ledger = ledger.recordProbeLaunch(k1, 1_000L).recordOutcome(k1, AdaptiveOutcome.TRANSPORT, 1_000L)
        assertTrue(ledger.isBlocked(k1, 60_999L))
        assertFalse(ledger.isBlocked(k1, 61_000L))

        ledger = ledger.recordOutcome(k1, AdaptiveOutcome.TRANSPORT, 61_000L)
        assertTrue(ledger.isBlocked(k1, 360_999L))
        assertFalse(ledger.isBlocked(k1, 361_000L))

        ledger = ledger.recordOutcome(k1, AdaptiveOutcome.TRANSPORT, 361_000L)
        assertTrue(ledger.isBlocked(k1, 1_260_999L))
        assertFalse(ledger.isBlocked(k1, 1_261_000L))

        // STALE / BUSY / cancelledByWinner clear attemptedThisPass without penalty.
        ledger = ledger.recordProbeLaunch(k2, 2_000L).recordOutcome(k2, AdaptiveOutcome.BUSY, 2_000L)
        assertFalse(ledger.isAttemptedThisPass(k2))
        assertFalse(ledger.isBlocked(k2, 2_000L))

        // REJECTED survives network change; network-scoped penalties and budgets behave per 7.3.8.
        ledger = ledger.recordOutcome(k2, AdaptiveOutcome.REJECTED, 3_000L)
        val afterNetChange = ledger.onNetworkChanged()
        assertFalse(afterNetChange.isBlocked(k1, 362_000L))
        assertTrue(afterNetChange.isBlocked(k2, 9_999_999L))
        assertEquals(ledger.probeStarts, afterNetChange.probeStarts)

        // Library change invalidates rejected fingerprint.
        val afterLibChange = afterNetChange.onLibraryChanged(setOf(k2.fingerprint))
        assertFalse(afterLibChange.isBlocked(k2, 9_999_999L))
    }

    @Test
    fun waveBackoffScheduleRespectsJitterAndScreenOffFloor() {
        var ledger = SearchLedger()
        val expected = listOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 300_000L)
        for (base in expected) {
            ledger = ledger.recordEmptyWave(nowElapsedMs = 1_000L, screenOffOrPowerSave = false, jitterFraction = 0.0)
            assertEquals(1_000L + base, ledger.nextWaveAtElapsedMs)
        }
        val withJitter = SearchLedger().recordEmptyWave(1_000L, screenOffOrPowerSave = false, jitterFraction = 1.0)
        assertEquals(1_000L + 5_500L, withJitter.nextWaveAtElapsedMs)

        val screenOff = SearchLedger().recordEmptyWave(1_000L, screenOffOrPowerSave = true, jitterFraction = 0.0)
        assertEquals(1_000L + 60_000L, screenOff.nextWaveAtElapsedMs)
    }
}
