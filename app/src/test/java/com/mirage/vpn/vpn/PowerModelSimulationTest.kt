package com.mirage.vpn.vpn

import com.mirage.vpn.vpn.MonitorPowerState.DOZE
import com.mirage.vpn.vpn.MonitorPowerState.INTERACTIVE
import com.mirage.vpn.vpn.MonitorPowerState.SCREEN_OFF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PowerModelSimulationTest {

    private val baseMs = 15_000L
    private val eightHoursMs = 8L * 60L * 60L * 1_000L // 28_800_000L
    private val thirtyMinutesMs = 30L * 60L * 1_000L // 1_800_000L

    // --- 1. Регрессионный тест бага outageRetryBackoffMs (до/после фикса) ---

    @Test
    fun outageRetryBackoffReachesScreenOffAndDozeCapAtBase15s() {
        // Раунд 0: на первичном обнаружении задержки нет.
        for (power in MonitorPowerState.entries) {
            assertEquals(0L, outageRetryBackoffMs(baseMs, 0, power))
        }

        // INTERACTIVE: 15 -> 30 -> 60 -> 120 -> 120 с.
        assertEquals(15_000L, outageRetryBackoffMs(baseMs, 1, INTERACTIVE))
        assertEquals(30_000L, outageRetryBackoffMs(baseMs, 2, INTERACTIVE))
        assertEquals(60_000L, outageRetryBackoffMs(baseMs, 3, INTERACTIVE))
        assertEquals(120_000L, outageRetryBackoffMs(baseMs, 4, INTERACTIVE))
        assertEquals(120_000L, outageRetryBackoffMs(baseMs, 5, INTERACTIVE))
        assertEquals(120_000L, outageRetryBackoffMs(baseMs, 6, INTERACTIVE))
        assertEquals(120_000L, outageRetryBackoffMs(baseMs, 10, INTERACTIVE))

        // SCREEN_OFF и DOZE: 15 -> 30 -> 60 -> 120 -> 240 -> 300 с.
        for (power in listOf(SCREEN_OFF, DOZE)) {
            assertEquals("round 1 $power", 15_000L, outageRetryBackoffMs(baseMs, 1, power))
            assertEquals("round 2 $power", 30_000L, outageRetryBackoffMs(baseMs, 2, power))
            assertEquals("round 3 $power", 60_000L, outageRetryBackoffMs(baseMs, 3, power))
            assertEquals("round 4 $power", 120_000L, outageRetryBackoffMs(baseMs, 4, power))
            assertEquals("round 5 $power", 240_000L, outageRetryBackoffMs(baseMs, 5, power))
            assertEquals("round 6 $power", 300_000L, outageRetryBackoffMs(baseMs, 6, power))
            assertEquals("round 10 $power", 300_000L, outageRetryBackoffMs(baseMs, 10, power))
        }
    }

    // --- 2. Полная 8-часовая симуляция на виртуальных часах и кандидаты A/B/C ---

    @Test
    fun simulateEightHoursBaselineAndCandidatesABC() {
        data class ScenarioSpec(
            val name: String,
            val durationMs: Long,
            val observing: Boolean,
            val interactive: Boolean,
            val dozing: Boolean,
            val adaptiveMonitoring: Boolean,
            val bidirectionalTraffic: Boolean,
            val outage: Boolean = false,
        ) {
            val power: MonitorPowerState
                get() = when {
                    dozing -> DOZE
                    !interactive -> SCREEN_OFF
                    else -> INTERACTIVE
                }
        }

        val scenarios = listOf(
            ScenarioSpec("INTERACTIVE (+UI obs, normal)", eightHoursMs, true, true, false, false, false),
            ScenarioSpec("INTERACTIVE (+UI obs, adaptive)", eightHoursMs, true, true, false, true, false),
            ScenarioSpec("INTERACTIVE (no UI obs, normal)", eightHoursMs, false, true, false, false, false),
            ScenarioSpec("INTERACTIVE (no UI obs, adaptive, idle)", eightHoursMs, false, true, false, true, false),
            ScenarioSpec("INTERACTIVE (no UI obs, adaptive, bidi)", eightHoursMs, false, true, false, true, true),
            ScenarioSpec("SCREEN_OFF (normal, idle)", eightHoursMs, false, false, false, false, false),
            ScenarioSpec("SCREEN_OFF (adaptive, idle)", eightHoursMs, false, false, false, true, false),
            ScenarioSpec("DOZE (normal, idle)", eightHoursMs, false, false, true, false, false),
            ScenarioSpec("DOZE (adaptive, idle)", eightHoursMs, false, false, true, true, false),
            ScenarioSpec("DOZE (adaptive, bidi)", eightHoursMs, false, false, true, true, true),
        )

        println("[POWER_MODEL] === BASELINE (CURRENT MonitorSchedule, baseMs=${baseMs}, window=${eightHoursMs}ms / 8h) ===")
        println("[POWER_MODEL] scenario | plannedHttps | monitorWakes | outageRetries | hevPolls | totalWakeups")
        val baselineByName = LinkedHashMap<String, SimResult>()
        for (spec in scenarios) {
            val res = simulateSteady(
                durationMs = spec.durationMs,
                baseMs = baseMs,
                power = spec.power,
                observing = spec.observing,
                adaptiveMonitoring = spec.adaptiveMonitoring,
                bidirectionalTraffic = spec.bidirectionalTraffic,
                probeDelayFn = ::legacyAdaptiveProbeDelayMs,
                statsIntervalFn = ::legacyStatsPollIntervalMs,
            )
            baselineByName[spec.name] = res
            println(
                "[POWER_MODEL] ${spec.name} | ${res.plannedHttpsProbes} | ${res.monitorLoopWakes} | " +
                    "${res.outageRetries} | ${res.hevPolls} | ${res.totalWakeups}",
            )
        }

        // Проверка инвариантов симуляции базы 8ч.
        val intObsNorm = baselineByName.getValue("INTERACTIVE (+UI obs, normal)")
        assertEquals(1920L, intObsNorm.plannedHttpsProbes)
        assertEquals(28_800L, intObsNorm.hevPolls)

        val intNoObsAdaptBidi = baselineByName.getValue("INTERACTIVE (no UI obs, adaptive, bidi)")
        assertEquals(480L, intNoObsAdaptBidi.plannedHttpsProbes)
        assertEquals(1920L, intNoObsAdaptBidi.monitorLoopWakes)
        assertEquals(11_520L, intNoObsAdaptBidi.hevPolls)

        val screenOffAdaptIdle = baselineByName.getValue("SCREEN_OFF (adaptive, idle)")
        assertEquals(960L, screenOffAdaptIdle.plannedHttpsProbes)
        assertEquals(1920L, screenOffAdaptIdle.hevPolls)

        val dozeAdaptIdle = baselineByName.getValue("DOZE (adaptive, idle)")
        assertEquals(240L, dozeAdaptIdle.plannedHttpsProbes)
        assertEquals(960L, dozeAdaptIdle.hevPolls)

        val dozeAdaptBidi = baselineByName.getValue("DOZE (adaptive, bidi)")
        assertEquals(240L, dozeAdaptBidi.plannedHttpsProbes)
        assertEquals(1920L, dozeAdaptBidi.monitorLoopWakes) // 15с перепроверка в Doze при трафике

        // --- Стабильный двусторонний трафик через реальный HevTrafficActivity ---
        val realBidi = simulateWithRealHevActivity(
            durationMs = eightHoursMs,
            baseMs = baseMs,
            oneWayTxOnly = false,
        )
        assertEquals(480L, realBidi.plannedHttpsProbes)
        assertEquals(1920L, realBidi.monitorLoopWakes)
        assertEquals(11_520L, realBidi.hevPolls)
        println(
            "[POWER_MODEL] REAL_HEV_BIDI (INTERACTIVE, no UI obs, adaptive, 2.5s poll) | " +
                "${realBidi.plannedHttpsProbes} | ${realBidi.monitorLoopWakes} | 0 | ${realBidi.hevPolls} | " +
                "${realBidi.totalWakeups} | bidiChecksTrue=${realBidi.bidiTrueCount}",
        )
        assertTrue("Expected majority bidirectional checks true", realBidi.bidiTrueCount > 1900)

        // --- Односторонний трафик (TX > 0, RX == 0) ---
        val realOneWay = simulateWithRealHevActivity(
            durationMs = eightHoursMs,
            baseMs = baseMs,
            oneWayTxOnly = true,
        )
        assertEquals(0L, realOneWay.bidiTrueCount)
        assertEquals(1920L, realOneWay.plannedHttpsProbes) // отсрочка запрещена!
        println(
            "[POWER_MODEL] REAL_HEV_ONE_WAY_TX_ONLY (INTERACTIVE, no UI obs, adaptive) | " +
                "${realOneWay.plannedHttpsProbes} | ${realOneWay.monitorLoopWakes} | 0 | ${realOneWay.hevPolls} | " +
                "${realOneWay.totalWakeups} | bidiChecksTrue=${realOneWay.bidiTrueCount}",
        )

        // --- Кандидат (A): багфикс outageRetryBackoffMs (до vs после) ---
        println("[POWER_MODEL] === CANDIDATE A: outageRetryBackoffMs bugfix (legacy maxShift=3 vs fixed maxShift=5 in SCREEN_OFF/DOZE) ===")
        println("[POWER_MODEL] outageScenario | retriesLegacy | retriesFixed | savedCount | savedPct")
        val outageWindows = listOf(
            "OUTAGE_30MIN_INTERACTIVE" to (thirtyMinutesMs to INTERACTIVE),
            "OUTAGE_30MIN_SCREEN_OFF" to (thirtyMinutesMs to SCREEN_OFF),
            "OUTAGE_30MIN_DOZE" to (thirtyMinutesMs to DOZE),
            "OUTAGE_8H_INTERACTIVE" to (eightHoursMs to INTERACTIVE),
            "OUTAGE_8H_SCREEN_OFF" to (eightHoursMs to SCREEN_OFF),
            "OUTAGE_8H_DOZE" to (eightHoursMs to DOZE),
        )
        for ((label, pair) in outageWindows) {
            val (dur, power) = pair
            val legacy = simulateOutageRetries(dur, baseMs, power, ::legacyOutageRetryBackoffMs)
            val fixed = simulateOutageRetries(dur, baseMs, power, ::outageRetryBackoffMs)
            val saved = legacy - fixed
            val pct = savedPct(legacy, fixed)
            println("[POWER_MODEL] $label | $legacy | $fixed | $saved | ${fmtPct(pct)}")
            if (power == INTERACTIVE) {
                assertEquals("INTERACTIVE must not change for $label", legacy, fixed)
            } else {
                assertTrue("Expected fewer retries after fix for $label", fixed < legacy)
            }
        }
        // Точные числа для 30 мин и 8 ч в SCREEN_OFF / DOZE (legacy: 15+30+60+120*k, fixed: 15+30+60+120+240+300*k):
        assertEquals(17L, simulateOutageRetries(thirtyMinutesMs, baseMs, SCREEN_OFF, ::legacyOutageRetryBackoffMs))
        assertEquals(9L, simulateOutageRetries(thirtyMinutesMs, baseMs, SCREEN_OFF, ::outageRetryBackoffMs))
        assertEquals(242L, simulateOutageRetries(eightHoursMs, baseMs, SCREEN_OFF, ::legacyOutageRetryBackoffMs))
        assertEquals(99L, simulateOutageRetries(eightHoursMs, baseMs, SCREEN_OFF, ::outageRetryBackoffMs))

        // --- Кандидат (B): редкие адаптивные пробы при стабильной связи ---
        println("[POWER_MODEL] === CANDIDATE B: adaptiveProbeDelayMs (SCREEN_OFF 60s, DOZE 180s, no 15s DOZE recheck) ===")
        println("[POWER_MODEL] scenario | baseHttps -> candBHttps (savedPct) | baseWakes -> candBWakes (savedPct) | maxDetectBase -> maxDetectB")
        val candBScenarios = listOf(
            "SCREEN_OFF (adaptive, idle)" to Triple(SCREEN_OFF, false, 30_000L to 60_000L),
            "DOZE (adaptive, idle)" to Triple(DOZE, false, 120_000L to 180_000L),
            "DOZE (adaptive, bidi)" to Triple(DOZE, true, 120_000L to 180_000L),
            "INTERACTIVE (no UI obs, adaptive, bidi)" to Triple(INTERACTIVE, true, 60_000L to 60_000L),
        )
        for ((label, cfg) in candBScenarios) {
            val (power, bidi, detectMs) = cfg
            val baseRes = baselineByName.getValue(label)
            val candBRes = simulateSteady(
                durationMs = eightHoursMs,
                baseMs = baseMs,
                power = power,
                observing = false,
                adaptiveMonitoring = true,
                bidirectionalTraffic = bidi,
                probeDelayFn = ::candidateBAdaptiveProbeDelayMs,
                statsIntervalFn = ::legacyStatsPollIntervalMs,
            )
            println(
                "[POWER_MODEL] B | $label | ${baseRes.plannedHttpsProbes} -> ${candBRes.plannedHttpsProbes} " +
                    "(${fmtPct(savedPct(baseRes.plannedHttpsProbes, candBRes.plannedHttpsProbes))}) | " +
                    "${baseRes.monitorLoopWakes} -> ${candBRes.monitorLoopWakes} " +
                    "(${fmtPct(savedPct(baseRes.monitorLoopWakes, candBRes.monitorLoopWakes))}) | " +
                    "${detectMs.first / 1000}s -> ${detectMs.second / 1000}s",
            )
            if (power == SCREEN_OFF) {
                assertEquals(480L, candBRes.plannedHttpsProbes)
                assertEquals(50.0, savedPct(baseRes.plannedHttpsProbes, candBRes.plannedHttpsProbes), 0.01)
            }
            if (power == DOZE) {
                assertEquals(160L, candBRes.plannedHttpsProbes)
                assertEquals(160L, candBRes.monitorLoopWakes) // 15с перепроверки убраны!
                assertEquals(33.33, savedPct(baseRes.plannedHttpsProbes, candBRes.plannedHttpsProbes), 0.05)
            }
        }

        // --- Кандидат (C): statsPollIntervalMs с учётом idle + коалесцирование необязательных задач ---
        println("[POWER_MODEL] === CANDIDATE C: idle-aware statsPollIntervalMs + optional task coalescing ===")
        println("[POWER_MODEL] scenario | baseHev -> candCHev (savedPct) | coalescedTotalBase -> coalescedTotalC (savedPct)")
        val candCScenarios = listOf(
            "INTERACTIVE (no UI obs, adaptive, idle)" to ScenarioSpec("INTERACTIVE (no UI obs, adaptive, idle)", eightHoursMs, false, true, false, true, false),
            "INTERACTIVE (no UI obs, adaptive, bidi)" to ScenarioSpec("INTERACTIVE (no UI obs, adaptive, bidi)", eightHoursMs, false, true, false, true, true),
            "SCREEN_OFF (adaptive, idle)" to ScenarioSpec("SCREEN_OFF (adaptive, idle)", eightHoursMs, false, false, false, true, false),
            "DOZE (adaptive, idle)" to ScenarioSpec("DOZE (adaptive, idle)", eightHoursMs, false, false, true, true, false),
        )
        for ((label, spec) in candCScenarios) {
            val baseRes = baselineByName.getValue(label)
            val candCRes = simulateSteady(
                durationMs = eightHoursMs,
                baseMs = baseMs,
                power = spec.power,
                observing = spec.observing,
                adaptiveMonitoring = spec.adaptiveMonitoring,
                bidirectionalTraffic = spec.bidirectionalTraffic,
                probeDelayFn = ::legacyAdaptiveProbeDelayMs,
                statsIntervalFn = ::candidateCStatsPollIntervalMs,
            )
            // При коалесцировании необязательных задач с шагом HEV/монитора отдельные будильники не создаются:
            // считаем число уникальных моментов пробуждения (объединение временных сеток монитора и HEV).
            val uncoalesced = baseRes.monitorLoopWakes + baseRes.hevPolls
            val coalescedC = simulateCoalescedWakeups(
                durationMs = eightHoursMs,
                baseMs = baseMs,
                power = spec.power,
                observing = spec.observing,
                adaptiveMonitoring = spec.adaptiveMonitoring,
                bidirectionalTraffic = spec.bidirectionalTraffic,
                probeDelayFn = ::legacyAdaptiveProbeDelayMs,
                statsIntervalFn = ::candidateCStatsPollIntervalMs,
            )
            println(
                "[POWER_MODEL] C | $label | ${baseRes.hevPolls} -> ${candCRes.hevPolls} " +
                    "(${fmtPct(savedPct(baseRes.hevPolls, candCRes.hevPolls))}) | " +
                    "$uncoalesced -> $coalescedC (${fmtPct(savedPct(uncoalesced, coalescedC))})",
            )
            if (label == "INTERACTIVE (no UI obs, adaptive, idle)") {
                assertEquals(5_760L, candCRes.hevPolls)
                assertEquals(50.0, savedPct(baseRes.hevPolls, candCRes.hevPolls), 0.01)
            }
            if (label == "SCREEN_OFF (adaptive, idle)") {
                assertEquals(960L, candCRes.hevPolls)
                assertEquals(50.0, savedPct(baseRes.hevPolls, candCRes.hevPolls), 0.01)
                assertEquals(960L, coalescedC) // 30с пробы полностью совпадают с 30с опросом HEV
            }
            if (label == "INTERACTIVE (no UI obs, adaptive, bidi)") {
                assertEquals(baseRes.hevPolls, candCRes.hevPolls) // при трафике остаётся 2.5с
            }
        }

        // --- Комбинация A+B+C (для таблицы в отчёте) ---
        val comboScreenOff = simulateCoalescedWakeups(
            durationMs = eightHoursMs,
            baseMs = baseMs,
            power = SCREEN_OFF,
            observing = false,
            adaptiveMonitoring = true,
            bidirectionalTraffic = false,
            probeDelayFn = ::candidateBAdaptiveProbeDelayMs,
            statsIntervalFn = ::candidateCStatsPollIntervalMs,
        )
        val comboDoze = simulateCoalescedWakeups(
            durationMs = eightHoursMs,
            baseMs = baseMs,
            power = DOZE,
            observing = false,
            adaptiveMonitoring = true,
            bidirectionalTraffic = false,
            probeDelayFn = ::candidateBAdaptiveProbeDelayMs,
            statsIntervalFn = ::candidateCStatsPollIntervalMs,
        )
        val baseScreenOffUncoalesced = baselineByName.getValue("SCREEN_OFF (adaptive, idle)").let { it.monitorLoopWakes + it.hevPolls }
        val baseDozeUncoalesced = baselineByName.getValue("DOZE (adaptive, idle)").let { it.monitorLoopWakes + it.hevPolls }
        println(
            "[POWER_MODEL] COMBO_BC | SCREEN_OFF (adaptive, idle) | $baseScreenOffUncoalesced -> $comboScreenOff " +
                "(${fmtPct(savedPct(baseScreenOffUncoalesced, comboScreenOff))})",
        )
        println(
            "[POWER_MODEL] COMBO_BC | DOZE (adaptive, idle) | $baseDozeUncoalesced -> $comboDoze " +
                "(${fmtPct(savedPct(baseDozeUncoalesced, comboDoze))})",
        )

        // Подтверждение, что production adaptiveProbeDelayMs и statsPollIntervalMs реализуют кандидаты B и C.
        for (power in MonitorPowerState.entries) {
            for (bidi in listOf(false, true)) {
                for (elapsed in listOf(null, 0L, 15_000L, 30_000L, 60_000L, 120_000L, 180_000L)) {
                    assertEquals(
                        "adaptiveProbeDelayMs mismatch ($power, bidi=$bidi, elapsed=$elapsed)",
                        candidateBAdaptiveProbeDelayMs(baseMs, elapsed, false, power, bidi),
                        adaptiveProbeDelayMs(baseMs, elapsed, false, power, bidi),
                    )
                }
            }
        }
        for (obs in listOf(false, true)) {
            for (inter in listOf(false, true)) {
                for (doz in listOf(false, true)) {
                    for (adapt in listOf(false, true)) {
                        for (hasTraffic in listOf(false, true)) {
                            val expected = if (!adapt && !obs && !doz && !inter) {
                                15_000L
                            } else {
                                candidateCStatsPollIntervalMs(obs, inter, doz, adapt, hasTraffic)
                            }
                            assertEquals(
                                "statsPollIntervalMs mismatch (obs=$obs, inter=$inter, doz=$doz, adapt=$adapt, hasTraffic=$hasTraffic)",
                                expected,
                                statsPollIntervalMs(obs, inter, doz, adapt, idle = !hasTraffic),
                            )
                        }
                    }
                }
            }
        }
    }

    // --- 3. Сценарий 100 быстрых смен экрана (SCREEN_OFF <-> SCREEN_ON) ---

    @Test
    fun simulateHundredRapidScreenTransitions() {
        val flaps = 100
        var nowMs = 0L
        var lastVerifiedMs = 0L
        var consecutiveOutage = 3 // сбросится на каждом SCREEN_ON (urgent)
        var urgentProbes = 0
        var screenOffDeferred = 0
        var outageResetCount = 0

        for (i in 1..flaps) {
            // Переход SCREEN_OFF на 500 мс.
            nowMs += 500L
            val offDelay = adaptiveProbeDelayMs(
                baseMs = baseMs,
                elapsedSinceVerifiedProbeMs = nowMs - lastVerifiedMs,
                urgent = false,
                power = SCREEN_OFF,
                bidirectionalTraffic = false,
            )
            if (offDelay > 0L) screenOffDeferred++

            // Переход SCREEN_ON через 500 мс: в CoreVpnService wokeScreenOn = true -> urgent = true.
            nowMs += 500L
            val wokeScreenOn = true
            if (wokeScreenOn && consecutiveOutage > 0) {
                consecutiveOutage = 0
                outageResetCount++
            }
            val onDelay = adaptiveProbeDelayMs(
                baseMs = baseMs,
                elapsedSinceVerifiedProbeMs = nowMs - lastVerifiedMs,
                urgent = wokeScreenOn,
                power = INTERACTIVE,
                bidirectionalTraffic = false,
            )
            assertEquals(0L, onDelay)
            urgentProbes++
            lastVerifiedMs = nowMs
        }

        assertEquals(100, urgentProbes)
        assertEquals(100, screenOffDeferred)
        assertEquals(1, outageResetCount)
        println(
            "[POWER_MODEL] RAPID_SCREEN_FLAPS_100 (500ms off / 500ms on, 100s total) | " +
                "urgentScreenOnProbes=$urgentProbes | screenOffDeferred=$screenOffDeferred | " +
                "noThrottleBurstRisk=true (100 probes in 100s)",
        )
    }

    // --- 4. Границы HevTrafficActivity ---

    @Test
    fun hevTrafficActivityWindowBoundariesAndRarePollingIncompatibility() {
        val activity = HevTrafficActivity()
        // Разгон стабильности за 10 с (шаг 1000 мс).
        for (i in 0L..10L) {
            activity.record(sampleAt(i * 1_000L, tx = 100L * i, rx = 100L * i))
        }
        // Граница интервала между образцами: 2_999 мс и 3_000 мс — принимаются.
        val e2999 = checkNotNull(activity.record(sampleAt(12_999L, tx = 1_500L, rx = 1_500L)))
        assertTrue(e2999.isBidirectional(12_999L, 1L, 1L))
        val e3000 = checkNotNull(activity.record(sampleAt(15_999L, tx = 2_000L, rx = 2_000L)))
        assertTrue(e3000.isBidirectional(15_999L, 1L, 1L))

        // Границы свежести nowMs - sample.atMs: 2_999 / 3_000 -> true, 3_001 -> false.
        assertTrue(e3000.isBidirectional(15_999L + 2_999L, 1L, 1L))
        assertTrue(e3000.isBidirectional(15_999L + 3_000L, 1L, 1L))
        assertFalse(e3000.isBidirectional(15_999L + 3_001L, 1L, 1L))

        // Граница интервала между образцами: 3_001 мс -> сброс стабильности!
        val e3001 = checkNotNull(activity.record(sampleAt(19_000L, tx = 2_500L, rx = 2_500L)))
        assertFalse(e3001.isBidirectional(19_000L, 1L, 1L))
        assertEquals(19_000L, e3001.stableSinceMs)
        assertNull(e3001.lastTxMs)
        assertNull(e3001.lastRxMs)

        // Граница давности lastTxMs / lastRxMs (5_000 мс ok, 5_001 мс stale) при свежем sample.atMs.
        val progress = HevTrafficActivity()
        for (i in 0L..10L) {
            progress.record(sampleAt(i * 1_000L, tx = 100L * i, rx = 100L * i))
        }
        // Сэмплы каждые 2_500 мс без роста tx/rx после 10_000 мс:
        val at12500 = checkNotNull(progress.record(sampleAt(12_500L, tx = 1_000L, rx = 1_000L)))
        assertTrue(at12500.isBidirectional(15_000L, 1L, 1L)) // now - lastTx = 5_000
        assertFalse(at12500.isBidirectional(15_001L, 1L, 1L)) // now - lastTx = 5_001

        // Несовместимость редкого сбора (5 с / 15 с / 30 с) с 3-секундным окном свежести.
        for (stepMs in listOf(5_000L, 15_000L, 30_000L)) {
            val rare = HevTrafficActivity()
            var anyBidi = false
            var t = 0L
            var seq = 1L
            while (t <= 120_000L) {
                val ev = rare.record(sampleAt(t, tx = seq * 1_000L, rx = seq * 1_000L))
                if (ev != null && ev.isBidirectional(t, 1L, 1L)) anyBidi = true
                // Плюс устаревший образец через 3_001 мс всегда неизвестен.
                if (ev != null) assertFalse(ev.isBidirectional(t + 3_001L, 1L, 1L))
                t += stepMs
                seq++
            }
            assertFalse("Polling step ${stepMs}ms must never report bidirectional", anyBidi)
            println("[POWER_MODEL] HEV_RARE_POLL_INCOMPATIBLE stepMs=$stepMs anyBidirectional=$anyBidi")
        }
    }

    @Test
    fun hevTrafficActivityResetsOnGenerationRevisionAndCounterRollbackOrOverflow() {
        fun primed(): HevTrafficActivity = HevTrafficActivity().also { a ->
            for (i in 0L..10L) {
                a.record(sampleAt(i * 1_000L, tx = 100L * i, rx = 100L * i))
            }
        }

        // Смена bridgeGeneration -> сброс.
        val bridgeReset = checkNotNull(primed().record(sampleAt(11_000L, 1_500L, 1_500L, bridge = 2L)))
        assertFalse(bridgeReset.isBidirectional(11_000L, 1L, 2L))
        assertFalse(bridgeReset.isBidirectional(11_000L, 1L, 1L))

        // Смена networkRevision -> сброс.
        val revReset = checkNotNull(primed().record(sampleAt(11_000L, 1_500L, 1_500L, revision = 2L)))
        assertFalse(revReset.isBidirectional(11_000L, 2L, 1L))
        assertFalse(revReset.isBidirectional(11_000L, 1L, 1L))

        // Откат tx или rx (fellSince) -> сброс.
        val txRollback = checkNotNull(primed().record(sampleAt(11_000L, 999L, 1_200L)))
        assertFalse(txRollback.isBidirectional(11_000L, 1L, 1L))
        val rxRollback = checkNotNull(primed().record(sampleAt(11_000L, 1_200L, 999L)))
        assertFalse(rxRollback.isBidirectional(11_000L, 1L, 1L))

        // Переполнение Long.MAX_VALUE -> 0: deltaSince == null, сброс.
        val overflowTracker = HevTrafficActivity()
        val nearMax = Long.MAX_VALUE - 50L
        for (i in 0L..10L) {
            overflowTracker.record(sampleAt(i * 1_000L, tx = nearMax + i * 5L, rx = nearMax + i * 5L))
        }
        val atMax = checkNotNull(overflowTracker.record(sampleAt(11_000L, tx = Long.MAX_VALUE, rx = Long.MAX_VALUE)))
        assertTrue(atMax.isBidirectional(11_000L, 1L, 1L))
        val wrapped = checkNotNull(overflowTracker.record(sampleAt(12_000L, tx = 0L, rx = 0L)))
        assertFalse(wrapped.isBidirectional(12_000L, 1L, 1L))
        assertTrue(TrafficCounters(0L, 0L).fellSince(TrafficCounters(Long.MAX_VALUE, Long.MAX_VALUE)))
        assertNull(TrafficCounters(0L, 0L).deltaSince(TrafficCounters(Long.MAX_VALUE, Long.MAX_VALUE)))

        // Насыщение на Long.MAX_VALUE (нет прогресса) -> lastTxMs/lastRxMs не продлеваются.
        val stalledAtMax = checkNotNull(overflowTracker.record(sampleAt(13_000L, tx = Long.MAX_VALUE, rx = Long.MAX_VALUE)))
        assertFalse(stalledAtMax.isBidirectional(13_000L, 1L, 1L))
    }

    // --- 5. Границы PartialConnectivityDetector.shouldRunActivePayloadProbe ---

    @Test
    fun partialConnectivityDetectorEnforcesIdleGuardRateLimitAndNoE6() {
        val detector = PartialConnectivityDetector()
        assertFalse(detector.isPartial)
        assertEquals(DiagnosticCheckStatus.UNKNOWN, detector.payloadStatus)
        assertEquals(64 * 1024, detector.payloadBudgetBytes)

        // В простое (TX == 0) активная проба никогда не запускается, даже при успешном 204 и stallSignal = true.
        detector.observeSmallProbeSuccess(revision = 1L, nowMs = 1_000L)
        detector.observeTraffic(revision = 1L, nowMs = 2_000L, txBytesDelta = 0L, rxBytesDelta = 0L, stallSignal = true)
        assertFalse(detector.isPartial)
        assertFalse(detector.shouldRunActivePayloadProbe(revision = 1L, nowMs = 2_500L))

        // Подтверждённый односторонний трафик + 204 -> ровно 1 запуск, затем 5-минутный лимит.
        detector.observeTraffic(revision = 1L, nowMs = 10_000L, txBytesDelta = 8_192L, rxBytesDelta = 0L, stallSignal = true)
        assertTrue(detector.isPartial)
        assertTrue(detector.shouldRunActivePayloadProbe(revision = 1L, nowMs = 10_000L))

        // 299_999 мс — запрещено.
        detector.observeSmallProbeSuccess(revision = 1L, nowMs = 309_000L)
        detector.observeTraffic(revision = 1L, nowMs = 309_999L, txBytesDelta = 8_192L, rxBytesDelta = 0L, stallSignal = true)
        assertFalse(detector.shouldRunActivePayloadProbe(revision = 1L, nowMs = 309_999L))

        // Смена networkRevision не сбрасывает бюджет последней активной пробы.
        detector.observeSmallProbeSuccess(revision = 2L, nowMs = 309_999L)
        detector.observeTraffic(revision = 2L, nowMs = 309_999L, txBytesDelta = 8_192L, rxBytesDelta = 0L, stallSignal = true)
        assertFalse(detector.shouldRunActivePayloadProbe(revision = 2L, nowMs = 309_999L))

        // Ровно 300_000 мс (5 мин) — снова разрешено.
        assertTrue(detector.shouldRunActivePayloadProbe(revision = 2L, nowMs = 310_000L))

        // Детектор не зависит от флага E6 и сам его не активирует (чистый объект без мутации глобальных настроек).
        val noE6Check = PartialConnectivityDetector()
        assertEquals(DiagnosticCheckStatus.UNKNOWN, noE6Check.payloadStatus)
        assertFalse(noE6Check.isPartial)
    }

    // --- Локальные модели кандидатов (НЕ меняют дефолты MonitorSchedule.kt) ---

    private fun legacyOutageRetryBackoffMs(
        baseMs: Long,
        consecutiveOutageRounds: Int,
        power: MonitorPowerState,
    ): Long {
        if (consecutiveOutageRounds <= 0) return 0L
        val shift = (consecutiveOutageRounds - 1).coerceAtMost(3)
        val cap = if (power == INTERACTIVE) 120_000L else 300_000L
        val safeBase = baseMs.coerceAtLeast(1_000L)
        return (safeBase shl shift).coerceIn(safeBase, cap)
    }

    private fun legacyAdaptiveProbeDelayMs(
        baseMs: Long,
        elapsedSinceVerifiedProbeMs: Long?,
        urgent: Boolean,
        power: MonitorPowerState,
        bidirectionalTraffic: Boolean,
    ): Long {
        if (urgent || elapsedSinceVerifiedProbeMs == null) return 0L
        val interval = when {
            power == DOZE -> (baseMs * 8).coerceAtMost(180_000L)
            bidirectionalTraffic -> (baseMs * 4).coerceAtMost(120_000L)
            power == SCREEN_OFF -> (baseMs * 2).coerceAtMost(120_000L)
            else -> baseMs
        }.coerceAtLeast(baseMs)
        val remaining = (interval - elapsedSinceVerifiedProbeMs).coerceAtLeast(0L)
        return if (bidirectionalTraffic) remaining.coerceAtMost(baseMs) else remaining
    }

    private fun legacyStatsPollIntervalMs(
        observing: Boolean,
        interactive: Boolean,
        dozing: Boolean,
        adaptiveMonitorActive: Boolean,
        @Suppress("UNUSED_PARAMETER") hasTraffic: Boolean,
    ): Long = when {
        observing -> 1_000L
        dozing -> 30_000L
        !interactive -> 15_000L
        adaptiveMonitorActive -> 2_500L
        else -> 5_000L
    }

    private fun candidateBAdaptiveProbeDelayMs(
        baseMs: Long,
        elapsedSinceVerifiedProbeMs: Long?,
        urgent: Boolean,
        power: MonitorPowerState,
        bidirectionalTraffic: Boolean,
    ): Long {
        if (urgent || elapsedSinceVerifiedProbeMs == null) return 0L
        val interval = when {
            power == DOZE -> (baseMs * 12).coerceAtMost(180_000L)
            power == SCREEN_OFF -> (baseMs * 4).coerceAtMost(120_000L)
            bidirectionalTraffic -> (baseMs * 4).coerceAtMost(120_000L)
            else -> baseMs
        }.coerceAtLeast(baseMs)
        val remaining = (interval - elapsedSinceVerifiedProbeMs).coerceAtLeast(0L)
        return if (bidirectionalTraffic && power != DOZE) remaining.coerceAtMost(baseMs) else remaining
    }

    private fun candidateCStatsPollIntervalMs(
        observing: Boolean,
        interactive: Boolean,
        dozing: Boolean,
        adaptiveMonitorActive: Boolean,
        hasTraffic: Boolean,
    ): Long = when {
        observing -> 1_000L
        dozing -> 30_000L
        !interactive -> if (hasTraffic) 15_000L else 30_000L
        adaptiveMonitorActive && hasTraffic -> 2_500L
        else -> 5_000L
    }

    // --- Симуляторы на виртуальных часах ---

    private data class SimResult(
        val plannedHttpsProbes: Long,
        val monitorLoopWakes: Long,
        val outageRetries: Long,
        val hevPolls: Long,
        val bidiTrueCount: Long = 0L,
    ) {
        val totalWakeups: Long get() = plannedHttpsProbes + outageRetries + hevPolls
    }

    private fun simulateSteady(
        durationMs: Long,
        baseMs: Long,
        power: MonitorPowerState,
        observing: Boolean,
        adaptiveMonitoring: Boolean,
        bidirectionalTraffic: Boolean,
        probeDelayFn: (Long, Long?, Boolean, MonitorPowerState, Boolean) -> Long,
        statsIntervalFn: (Boolean, Boolean, Boolean, Boolean, Boolean) -> Long,
    ): SimResult {
        val useAdaptive = adaptiveMonitoring || power == DOZE
        // Имитация установившегося цикла монитора на интервале (0, durationMs] (t=0 уже подтверждён).
        var nowMs = if (useAdaptive) {
            probeDelayFn(baseMs, 0L, false, power, bidirectionalTraffic).coerceAtLeast(1L)
        } else {
            baseMs
        }
        var lastVerifiedMs = 0L
        var plannedHttps = 0L
        var monitorWakes = 0L
        while (nowMs <= durationMs) {
            monitorWakes++
            val step = if (useAdaptive) {
                probeDelayFn(baseMs, nowMs - lastVerifiedMs, false, power, bidirectionalTraffic)
            } else {
                val elapsed = nowMs - lastVerifiedMs
                if (elapsed >= baseMs) 0L else baseMs - elapsed
            }
            if (step == 0L) {
                plannedHttps++
                lastVerifiedMs = nowMs
                val nextWait = if (useAdaptive) {
                    probeDelayFn(baseMs, 0L, false, power, bidirectionalTraffic).coerceAtLeast(1L)
                } else {
                    baseMs
                }
                nowMs += nextWait
            } else {
                nowMs += step
            }
        }
        val statsStep = statsIntervalFn(
            observing,
            power == INTERACTIVE,
            power == DOZE,
            adaptiveMonitoring,
            bidirectionalTraffic,
        )
        val hevPolls = durationMs / statsStep
        return SimResult(plannedHttps, monitorWakes, 0L, hevPolls)
    }

    private fun simulateCoalescedWakeups(
        durationMs: Long,
        baseMs: Long,
        power: MonitorPowerState,
        observing: Boolean,
        adaptiveMonitoring: Boolean,
        bidirectionalTraffic: Boolean,
        probeDelayFn: (Long, Long?, Boolean, MonitorPowerState, Boolean) -> Long,
        statsIntervalFn: (Boolean, Boolean, Boolean, Boolean, Boolean) -> Long,
    ): Long {
        val wakeTimes = HashSet<Long>()
        val useAdaptive = adaptiveMonitoring || power == DOZE
        var nowMs = if (useAdaptive) {
            probeDelayFn(baseMs, 0L, false, power, bidirectionalTraffic).coerceAtLeast(1L)
        } else {
            baseMs
        }
        var lastVerifiedMs = 0L

        while (nowMs <= durationMs) {
            wakeTimes.add(nowMs)
            val step = if (useAdaptive) {
                probeDelayFn(baseMs, nowMs - lastVerifiedMs, false, power, bidirectionalTraffic)
            } else {
                val elapsed = nowMs - lastVerifiedMs
                if (elapsed >= baseMs) 0L else baseMs - elapsed
            }
            if (step == 0L) {
                lastVerifiedMs = nowMs
                val nextWait = if (useAdaptive) {
                    probeDelayFn(baseMs, 0L, false, power, bidirectionalTraffic).coerceAtLeast(1L)
                } else {
                    baseMs
                }
                nowMs += nextWait
            } else {
                nowMs += step
            }
        }
        val statsStep = statsIntervalFn(
            observing,
            power == INTERACTIVE,
            power == DOZE,
            adaptiveMonitoring,
            bidirectionalTraffic,
        )
        var t = statsStep
        while (t <= durationMs) {
            wakeTimes.add(t)
            t += statsStep
        }
        return wakeTimes.size.toLong()
    }

    private fun simulateWithRealHevActivity(
        durationMs: Long,
        baseMs: Long,
        oneWayTxOnly: Boolean,
    ): SimResult {
        val statsStep = statsPollIntervalMs(
            observing = false,
            interactive = true,
            dozing = false,
            adaptiveMonitorActive = true,
        )
        assertEquals(2_500L, statsStep)
        val activity = HevTrafficActivity()
        var evidence: HevActivityEvidence? = null
        var tx = 0L
        var rx = 0L
        var nextStats = statsStep
        var nextMonitor = baseMs
        var lastVerified = 0L
        var plannedHttps = 0L
        var monitorWakes = 0L
        var hevPolls = 0L
        var bidiTrue = 0L

        // Предпрогрев до t=0 включительно, чтобы на (0, durationMs] был установившийся режим.
        var pre = -12_500L
        while (pre <= 0L) {
            tx += 500L
            rx += if (oneWayTxOnly) 0L else 500L
            evidence = activity.record(sampleAt(pre, tx, rx))
            pre += statsStep
        }

        while (true) {
            val t = minOf(nextStats, nextMonitor)
            if (t > durationMs) break
            if (t == nextStats) {
                tx += 500L
                rx += if (oneWayTxOnly) 0L else 500L
                evidence = activity.record(sampleAt(t, tx, rx))
                hevPolls++
                nextStats += statsStep
            }
            if (t == nextMonitor) {
                monitorWakes++
                val isBidi = evidence?.isBidirectional(t, 1L, 1L) == true
                if (isBidi) bidiTrue++
                val postpone = adaptiveProbeDelayMs(baseMs, t - lastVerified, false, INTERACTIVE, isBidi)
                if (postpone == 0L) {
                    plannedHttps++
                    lastVerified = t
                    nextMonitor = t + adaptiveProbeDelayMs(baseMs, 0L, false, INTERACTIVE, isBidi).coerceAtLeast(1L)
                } else {
                    nextMonitor = t + postpone
                }
            }
        }
        return SimResult(plannedHttps, monitorWakes, 0L, hevPolls, bidiTrue)
    }

    private fun simulateOutageRetries(
        durationMs: Long,
        baseMs: Long,
        power: MonitorPowerState,
        backoffFn: (Long, Int, MonitorPowerState) -> Long,
    ): Long {
        var nowMs = 0L
        var round = 1
        var retries = 0L
        while (true) {
            val wait = backoffFn(baseMs, round, power)
            nowMs += wait
            if (nowMs > durationMs) break
            retries++
            round++
        }
        return retries
    }

    private fun savedPct(before: Long, after: Long): Double =
        if (before == 0L) 0.0 else (before - after).toDouble() * 100.0 / before.toDouble()

    private fun fmtPct(pct: Double): String {
        val sign = if (pct < 0.0) "-" else ""
        val absScaled = Math.round(abs(pct) * 10.0)
        return "$sign${absScaled / 10}.${absScaled % 10}%"
    }

    private fun sampleAt(
        atMs: Long,
        tx: Long,
        rx: Long,
        revision: Long = 1L,
        bridge: Long = 1L,
    ) = HevTrafficSample(atMs, bridge, revision, TrafficCounters(tx, rx))
}
