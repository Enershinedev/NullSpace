package com.mirage.vpn.vpn

import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import java.util.Locale
import java.util.Random
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Этап 06 · SELECT-RANK:
 * - зафиксированные эталонные решения ранжирования (до настройки весов);
 * - контракт SelectionReason / SelectionDecision / hasSufficientHistory;
 * - сравнение (a) minPing vs (b) формула 1.1.0 vs (c) confidence-weighted shrinkage
 *   на раздельных обучающей и независимой отложенной выборках (фиксированные seed,
 *   отличные от BASELINE 1202026L);
 * - анализ чувствительности порога гистерезиса DEFAULT_SWITCH_HYSTERESIS.
 */
class ServerQualityRankingTest {

    private companion object {
        const val BASE_NOW_MS = 1_760_000_000_000L
        const val TRAIN_SEED = 20260601L
        const val HOLDOUT_SEED = 20260699L
        const val UNSTABLE_SEED = 20260777L
        const val TRAP_SEED = 20260888L
        const val TAG = "[SELECT_RANK]"
    }

    private fun profile(
        id: String,
        latencyMs: Long? = 60L,
        status: PingStatus = PingStatus.REACHABLE,
        network: PingNetworkType? = PingNetworkType.WIFI,
        measuredAtMs: Long = BASE_NOW_MS - 1_000L,
        groupId: String = "g1",
        protocol: ProfileProtocol = ProfileProtocol.VLESS,
        hy2ViaXray: Boolean? = true,
        favorite: Boolean = false,
        config: String = "{\"k\":\"$id\"}",
    ) = VpnProfile(
        id = id,
        name = "Node $id",
        protocol = protocol,
        address = "$id.example.invalid",
        port = 443,
        rawUri = "",
        configJson = config,
        subscriptionId = groupId,
        latencyMs = latencyMs,
        pingStatus = status,
        pingMeasurement = if (status == PingStatus.UNTESTED) null else PingMeasurement(
            measuredAtMs = measuredAtMs,
            networkType = network,
            engine = if (protocol == ProfileProtocol.HYSTERIA2 && hy2ViaXray == false) PingEngine.NATIVE_HY2 else PingEngine.XRAY,
            hy2ViaXray = hy2ViaXray,
        ),
        isFavorite = favorite,
    )

    // ------------------------------------------------------------------------
    // 1. Зафиксированные эталонные решения и контракт SelectionDecision
    // ------------------------------------------------------------------------

    @Test
    fun reference_fastFlaky20msLosesToStable60ms() {
        val scorer = ServerQualityScorer()
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BASE_NOW_MS)
        val fastFlaky = profile("fast_flaky", latencyMs = 20L)
        val stable = profile("stable_60", latencyMs = 60L)

        repeat(8) { i ->
            val at = BASE_NOW_MS - (8 - i) * 600_000L
            scorer.recordProbe(stable, true, PingNetworkType.WIFI, PingEngine.XRAY, 60L, at)
            scorer.recordProbe(fastFlaky, true, PingNetworkType.WIFI, PingEngine.XRAY, 20L, at)
            if (i % 2 == 0) {
                scorer.recordDrop(fastFlaky, true, PingNetworkType.WIFI, PingEngine.XRAY, at + 1_000L)
            }
        }

        val decision = FailoverSelector.pickFastestReachableWithReason(listOf(fastFlaky, stable), ctx, qualityScorer = scorer)!!
        assertEquals("stable_60", decision.profile.id)
        assertEquals(SelectionReason.STABILITY_OVER_PING, decision.reason)
        assertTrue(decision.hasSufficientHistory)
        assertEquals(decision.profile, FailoverSelector.pickFastestReachable(listOf(fastFlaky, stable), ctx, qualityScorer = scorer))
    }

    @Test
    fun reference_singleSuccessDoesNotOutrankSteadySeriesByScore() {
        val scorer = ServerQualityScorer()
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BASE_NOW_MS)
        val single = profile("single", latencyMs = 60L)
        val steady = profile("steady", latencyMs = 60L)

        scorer.recordProbe(single, true, PingNetworkType.WIFI, PingEngine.XRAY, 60L, BASE_NOW_MS - 10_000L)
        repeat(10) { i ->
            scorer.recordProbe(steady, true, PingNetworkType.WIFI, PingEngine.XRAY, 60L + (i % 2) * 2L, BASE_NOW_MS - (10 - i) * 60_000L)
        }

        val singleScore = scorer.scoreFor(single, true, PingNetworkType.WIFI, nowMs = BASE_NOW_MS)!!
        val steadyScore = scorer.scoreFor(steady, true, PingNetworkType.WIFI, nowMs = BASE_NOW_MS)!!
        assertTrue("Expected steady ($steadyScore) > single ($singleScore)", steadyScore > singleScore)
        assertFalse(scorer.hasSufficientHistory(single, ctx))
        assertTrue(scorer.hasSufficientHistory(steady, ctx))

        // В orderedForFailover и pickNextFailoverCandidate устойчивая серия всегда выше одиночной пробы.
        assertEquals("steady", FailoverSelector.orderedForFailover(listOf(single, steady), pingContext = ctx, qualityScorer = scorer).first().id)

        // Зафиксируем фактическую разницу баллов для отчёта.
        val single58 = single.copy(latencyMs = 58L)
        val pickWithFasterSingle = FailoverSelector.pickFastestReachableWithReason(listOf(single58, steady), ctx, qualityScorer = scorer)!!
        log(
            "CASE_SINGLE_VS_STEADY formula=1.1.0 singleScore=${fmt(singleScore)} steadyScore=${fmt(steadyScore)} " +
                "diff=${fmt(steadyScore - singleScore)} threshold=${ServerQualityScorer.DEFAULT_SWITCH_HYSTERESIS} " +
                "pickWithSingle58=${pickWithFasterSingle.profile.id} reason=${pickWithFasterSingle.reason} " +
                "hasSufficient=${pickWithFasterSingle.hasSufficientHistory}"
        )
    }

    @Test
    fun reference_newcomerBeatsCooldownButDoesNotDisplaceFastStable() {
        val scorer = ServerQualityScorer()
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BASE_NOW_MS)
        val newcomer = profile("newcomer", latencyMs = 35L)
        val inCooldown = profile("cooldown", latencyMs = 20L)
        val fastStable = profile("fast_stable", latencyMs = 30L)

        scorer.recordProbe(inCooldown, true, PingNetworkType.WIFI, PingEngine.XRAY, 20L, BASE_NOW_MS - 10_000L)
        scorer.recordDrop(inCooldown, true, PingNetworkType.WIFI, PingEngine.XRAY, BASE_NOW_MS - 1_000L)
        repeat(8) { i ->
            scorer.recordProbe(fastStable, true, PingNetworkType.WIFI, PingEngine.XRAY, 30L, BASE_NOW_MS - (8 - i) * 60_000L)
        }

        // Новичок не получает штраф хуже сервера в активном cooldown.
        val newcomerScore = scorer.selectionScore(newcomer, ctx)
        val cooldownScore = scorer.selectionScore(inCooldown, ctx)
        assertTrue("Expected newcomer ($newcomerScore) > cooldown ($cooldownScore)", newcomerScore > cooldownScore)
        val vsCooldown = FailoverSelector.pickFastestReachableWithReason(listOf(inCooldown, newcomer), ctx, qualityScorer = scorer)!!
        assertEquals("newcomer", vsCooldown.profile.id)
        assertFalse(vsCooldown.hasSufficientHistory)

        // Новичок не вытесняет устойчивый быстрый сервер.
        val vsStable = FailoverSelector.pickFastestReachableWithReason(listOf(fastStable, newcomer), ctx, qualityScorer = scorer)!!
        assertEquals("fast_stable", vsStable.profile.id)
        assertEquals(SelectionReason.FASTEST_STABLE, vsStable.reason)
        assertTrue(vsStable.hasSufficientHistory)

        // Более быстрый новичок (28 мс vs 30 мс): фиксируем фактическое поведение 1.1.0 при гистерезисе 15.0.
        val slightlyFasterNewcomer = newcomer.copy(latencyMs = 28L)
        val newScore28 = scorer.selectionScore(slightlyFasterNewcomer, ctx)
        val stableScore30 = scorer.selectionScore(fastStable, ctx)
        val vsSlightlyFaster = FailoverSelector.pickFastestReachableWithReason(listOf(fastStable, slightlyFasterNewcomer), ctx, qualityScorer = scorer)!!
        assertTrue("Expected fast_stable score ($stableScore30) > newcomer28 ($newScore28)", stableScore30 > newScore28)
        assertEquals("fast_stable", FailoverSelector.orderedForFailover(listOf(slightlyFasterNewcomer, fastStable), pingContext = ctx, qualityScorer = scorer).first().id)
        log("CASE_NEWCOMER28_VS_STABLE30 formula=1.1.0 newcomer28=${fmt(newScore28)} stable30=${fmt(stableScore30)} diff=${fmt(stableScore30 - newScore28)} pick=${vsSlightlyFaster.profile.id} reason=${vsSlightlyFaster.reason}")
    }

    @Test
    fun reference_onlyEligibleChosenRegardlessOfHistory() {
        val scorer = ServerQualityScorer()
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BASE_NOW_MS)
        val onlyBad = profile("only_bad", latencyMs = 900L)
        repeat(5) { i ->
            scorer.recordDrop(onlyBad, true, PingNetworkType.WIFI, PingEngine.XRAY, BASE_NOW_MS - (5 - i) * 10_000L)
        }

        val withHistory = FailoverSelector.pickFastestReachableWithReason(listOf(onlyBad), ctx, qualityScorer = scorer)!!
        assertEquals("only_bad", withHistory.profile.id)
        assertEquals(SelectionReason.ONLY_ELIGIBLE, withHistory.reason)
        assertTrue(withHistory.hasSufficientHistory)

        val withoutScorer = FailoverSelector.pickFastestReachableWithReason(listOf(onlyBad), ctx, qualityScorer = null)!!
        assertEquals("only_bad", withoutScorer.profile.id)
        assertEquals(SelectionReason.ONLY_ELIGIBLE, withoutScorer.reason)
        assertFalse(withoutScorer.hasSufficientHistory)
    }

    @Test
    fun reference_equalDataPreservesDeterministicOrderAndFavoriteTiebreak() {
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BASE_NOW_MS)
        val a = profile("id_a", latencyMs = 50L)
        val b = profile("id_b", latencyMs = 50L)
        val fav = profile("id_fav", latencyMs = 50L, favorite = true)

        // Полностью равные данные -> первый по индексу.
        val d1 = FailoverSelector.pickFastestReachableWithReason(listOf(b, a), ctx, qualityScorer = null)!!
        assertEquals("id_b", d1.profile.id)
        assertEquals(SelectionReason.LOWEST_PING_NO_HISTORY, d1.reason)
        assertFalse(d1.hasSufficientHistory)

        val d2 = FailoverSelector.pickFastestReachableWithReason(listOf(a, b), ctx, qualityScorer = null)!!
        assertEquals("id_a", d2.profile.id)
        assertEquals(SelectionReason.LOWEST_PING_NO_HISTORY, d2.reason)

        // Равный минимальный пинг, но один в избранном -> FAVORITE_TIEBREAK.
        val dFav = FailoverSelector.pickFastestReachableWithReason(listOf(a, fav, b), ctx, qualityScorer = null)!!
        assertEquals("id_fav", dFav.profile.id)
        assertEquals(SelectionReason.FAVORITE_TIEBREAK, dFav.reason)
        assertFalse(dFav.hasSufficientHistory)

        // Равный пинг и одинаковая история, один favorite -> FAVORITE_TIEBREAK.
        val scorer = ServerQualityScorer()
        repeat(4) { i ->
            val at = BASE_NOW_MS - (4 - i) * 60_000L
            scorer.recordProbe(a, true, PingNetworkType.WIFI, PingEngine.XRAY, 50L, at)
            scorer.recordProbe(fav, true, PingNetworkType.WIFI, PingEngine.XRAY, 50L, at)
        }
        val dFavHist = FailoverSelector.pickFastestReachableWithReason(listOf(a, fav), ctx, qualityScorer = scorer)!!
        assertEquals("id_fav", dFavHist.profile.id)
        assertEquals(SelectionReason.FAVORITE_TIEBREAK, dFavHist.reason)
        assertTrue(dFavHist.hasSufficientHistory)
    }

    @Test
    fun reference_hysteresisBoundaryAt15PlusMinusEpsilon() {
        val scorer = ServerQualityScorer()
        val threshold = ServerQualityScorer.DEFAULT_SWITCH_HYSTERESIS
        assertEquals(15.0, threshold, 0.0)
        assertFalse(scorer.shouldSwitchCandidate(60.0, 60.0 + 14.99))
        assertTrue(scorer.shouldSwitchCandidate(60.0, 60.0 + 15.0))
        assertTrue(scorer.shouldSwitchCandidate(60.0, 60.0 + 15.01))
        assertFalse(scorer.shouldSwitchCandidate(60.0, null))
        assertTrue(scorer.shouldSwitchCandidate(null, 0.0))
    }

    @Test
    fun reference_noHistoryAndNullScorerPickLowestFreshPing() {
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BASE_NOW_MS)
        val slow = profile("slow", latencyMs = 120L)
        val fast = profile("fast", latencyMs = 30L)
        val emptyScorer = ServerQualityScorer()

        val dNull = FailoverSelector.pickFastestReachableWithReason(listOf(slow, fast), ctx, qualityScorer = null)!!
        assertEquals("fast", dNull.profile.id)
        assertEquals(SelectionReason.LOWEST_PING_NO_HISTORY, dNull.reason)
        assertFalse(dNull.hasSufficientHistory)

        val dEmpty = FailoverSelector.pickFastestReachableWithReason(listOf(slow, fast), ctx, qualityScorer = emptyScorer)!!
        assertEquals("fast", dEmpty.profile.id)
        assertEquals(SelectionReason.LOWEST_PING_NO_HISTORY, dEmpty.reason)
        assertFalse(dEmpty.hasSufficientHistory)
    }

    @Test
    fun reference_hardAdmissionEnforcedBeforeRanking() {
        val scorer = ServerQualityScorer()
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BASE_NOW_MS)
        val valid = profile("valid", latencyMs = 90L, groupId = "g1")
        val cfgErr = profile("cfg_err", latencyMs = 5L, status = PingStatus.CONFIG_ERROR, groupId = "g1")
        val wrongGroup = profile("wrong_group", latencyMs = 5L, groupId = "g2")
        val wrongHy2 = profile("wrong_hy2", latencyMs = 5L, groupId = "g1", protocol = ProfileProtocol.HYSTERIA2, hy2ViaXray = false)

        // Дадим идеальную историю всем невалидным кандидатам — они всё равно не должны пройти допуск.
        for (p in listOf(cfgErr, wrongGroup, wrongHy2)) {
            repeat(10) { i ->
                scorer.recordProbe(p, hy2ViaXray = p.pingMeasurement?.hy2ViaXray ?: true, PingNetworkType.WIFI,
                    ServerQualityScorer.defaultEngineFor(p, p.pingMeasurement?.hy2ViaXray ?: true), 5L, BASE_NOW_MS - (10 - i) * 10_000L)
            }
        }
        val scoped = FailoverSelector.inSelectedGroup(listOf(cfgErr, wrongGroup, wrongHy2, valid), "valid")
        val decision = FailoverSelector.pickFastestReachableWithReason(scoped, ctx, qualityScorer = scorer)!!
        assertEquals("valid", decision.profile.id)
        assertEquals(SelectionReason.ONLY_ELIGIBLE, decision.reason)

        // ROUTE_CHANGED всегда возвращает null.
        val changedCtx = ctx.copy(routeStability = PingRouteStability.ROUTE_CHANGED)
        assertNull(FailoverSelector.pickFastestReachableWithReason(scoped, changedCtx, qualityScorer = scorer))
    }

    @Test
    fun reference_hasSufficientHistoryUsesDecayedEvidenceThresholdOfThree() {
        val scorer = ServerQualityScorer()
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BASE_NOW_MS)
        val p = profile("ev")

        assertFalse(scorer.hasSufficientHistory(p, ctx))
        assertFalse(scorer.hasSufficientHistory(p, ctx.copy(networkType = null)))

        // 2 свежих наблюдения < 3.0 -> false.
        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, 50L, BASE_NOW_MS - 2_000L)
        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, 52L, BASE_NOW_MS - 1_000L)
        assertFalse(scorer.hasSufficientHistory(p, ctx))

        // 3-е наблюдение с затуханием 2с и 1с даёт ~2.999976 < 3.0 -> строго false.
        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, 48L, BASE_NOW_MS)
        assertFalse(scorer.hasSufficientHistory(p, ctx))

        // 4-е наблюдение -> ~3.99995 >= 3.0 -> true.
        val pExact = profile("ev_exact")
        scorer.recordProbe(pExact, true, PingNetworkType.WIFI, PingEngine.XRAY, 50L, BASE_NOW_MS)
        scorer.recordProbe(pExact, true, PingNetworkType.WIFI, PingEngine.XRAY, 50L, BASE_NOW_MS)
        scorer.recordProbe(pExact, true, PingNetworkType.WIFI, PingEngine.XRAY, 50L, BASE_NOW_MS)
        assertTrue(scorer.hasSufficientHistory(pExact, ctx))

        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, 49L, BASE_NOW_MS)
        assertTrue(scorer.hasSufficientHistory(p, ctx))

        // Через один half-life (24ч) вес ~4.0 затухает до ~2.0 -> false.
        assertFalse(scorer.hasSufficientHistory(p, ctx.copy(nowMs = BASE_NOW_MS + ServerQualityScorer.HALF_LIFE_MS)))

        // Другая сеть -> false.
        assertFalse(scorer.hasSufficientHistory(p, ctx.copy(networkType = PingNetworkType.CELLULAR)))

        // Изменённый configDigest -> false.
        assertFalse(scorer.hasSufficientHistory(p.copy(configJson = "{\"k\":\"changed\"}"), ctx))

        // Откат часов (updatedAt > nowMs) -> false.
        assertFalse(scorer.hasSufficientHistory(p, ctx.copy(nowMs = BASE_NOW_MS - 1L)))
    }

    // ------------------------------------------------------------------------
    // 2. Сравнение (a) minPing vs (b) 1.1.0 vs (c) confidence-weighted shrinkage
    // ------------------------------------------------------------------------

    private data class Scenario(
        val id: Int,
        val nowMs: Long,
        val ctx: FailoverPingContext,
        val candidates: List<VpnProfile>,
        val scorer: ServerQualityScorer,
        val dropNext10m: Map<String, Boolean>,
        val unstableScenario: Boolean,
        val hasSingleLuckyTrap: Boolean,
    )

    private data class EvalMetrics(
        val name: String,
        val total: Int,
        val stable: Int,
        val unstableTotal: Int,
        val unstableStable: Int,
        val trapTotal: Int,
        val trapAvoided: Int,
        val avgLatencyMs: Double,
    ) {
        val stablePct: Double get() = stable * 100.0 / total.coerceAtLeast(1)
        val unstablePct: Double get() = unstableStable * 100.0 / unstableTotal.coerceAtLeast(1)
        val trapAvoidedPct: Double get() = trapAvoided * 100.0 / trapTotal.coerceAtLeast(1)
    }

    private fun buildScenarios(seed: Long, count: Int, forceUnstableRatio: Double): List<Scenario> {
        val rng = Random(seed)
        val list = ArrayList<Scenario>(count)
        for (s in 0 until count) {
            val nowMs = BASE_NOW_MS + s * 120_000L
            val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = nowMs)
            val scorer = ServerQualityScorer()
            val candidates = ArrayList<VpnProfile>()
            val dropNext = HashMap<String, Boolean>()
            val isUnstable = rng.nextDouble() < forceUnstableRatio
            val addSingleLuckyTrap = isUnstable || (s % 3 == 0)

            // 3 быстрых нестабильных сервера
            for (i in 0 until 3) {
                val id = "s${s}_fast_$i"
                val basePing = 22L + rng.nextInt(38) // 22..59 мс
                val p = profile(id, latencyMs = basePing, measuredAtMs = nowMs - (rng.nextInt(240) + 1) * 1_000L)
                candidates.add(p)
                val histChecks = 6 + rng.nextInt(5)
                val okProb = if (isUnstable) 0.52 else 0.58
                val dropProb = if (isUnstable) 0.65 else 0.52
                for (h in histChecks downTo 1) {
                    val at = nowMs - h * 240_000L
                    if (rng.nextDouble() < okProb) {
                        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, basePing + rng.nextInt(90), at, 200L + rng.nextInt(400))
                    } else {
                        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, null, at)
                        if (rng.nextDouble() < 0.55) {
                            scorer.recordDrop(p, true, PingNetworkType.WIFI, PingEngine.XRAY, at + 5_000L)
                        }
                    }
                }
                dropNext[id] = rng.nextDouble() < dropProb
            }

            // 3 умеренных устойчивых сервера (8..10 подтверждений)
            for (i in 0 until 3) {
                val id = "s${s}_steady_$i"
                val basePing = 55L + rng.nextInt(50) // 55..104 мс
                val p = profile(id, latencyMs = basePing, measuredAtMs = nowMs - (rng.nextInt(240) + 1) * 1_000L)
                candidates.add(p)
                val histChecks = 8 + rng.nextInt(3)
                for (h in histChecks downTo 1) {
                    val at = nowMs - h * 180_000L
                    if (rng.nextDouble() < 0.96) {
                        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, basePing + rng.nextInt(18), at, 180L + rng.nextInt(220))
                    } else {
                        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, null, at)
                    }
                }
                dropNext[id] = rng.nextDouble() < 0.08
            }

            // 1 ложно-удачная одиночная проба (1 случайный успех при сопоставимом/чуть более низком пинге!)
            if (addSingleLuckyTrap) {
                val id = "s${s}_trap_single"
                val trapPing = 42L + rng.nextInt(20) // 42..61 мс (быстрее steady)
                val p = profile(id, latencyMs = trapPing, measuredAtMs = nowMs - 30_000L)
                candidates.add(p)
                scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, trapPing, nowMs - 60_000L)
                dropNext[id] = rng.nextDouble() < 0.58
            }

            // 1 новичок без истории
            val newId = "s${s}_newcomer"
            val newPing = 50L + rng.nextInt(55)
            candidates.add(profile(newId, latencyMs = newPing, measuredAtMs = nowMs - 45_000L))
            dropNext[newId] = rng.nextDouble() < 0.35

            // Стабильно детерминированно перемешиваем порядок кандидатов.
            candidates.shuffle(rng)

            list.add(Scenario(s, nowMs, ctx, candidates, scorer, dropNext, isUnstable, addSingleLuckyTrap))
        }
        return list
    }

    /**
     * Кандидат confidence-weighted shrinkage:
     * положительные/исторические не-ping компоненты сжимаются к нейтральному априорному prior
     * с весом confidence = effectiveEvidence / (effectiveEvidence + k),
     * где effectiveEvidence = successesAt + failuresAt + dropsAt.
     * Штрафы за обрывы и cooldown НЕ уменьшаются confidence.
     */
    private fun confidenceWeightedScore(
        profile: VpnProfile,
        ctx: FailoverPingContext,
        scorer: ServerQualityScorer,
        k: Double,
        priorNonLatency: Double,
    ): Double {
        val hy2 = ctx.hy2ViaXray ?: true
        val engine = ServerQualityScorer.defaultEngineFor(profile, hy2)
        val digest = profile.connectionConfigDigest(hy2)
        val hash = ServerQualityScorer.hashKey(profile.id, digest)
        val rec = scorer.snapshot().firstOrNull {
            it.profileKeyHash == hash && it.networkType == ctx.networkType && it.engine == engine && it.configDigest == digest
        } ?: return scorer.selectionScore(profile, ctx)

        val ageMs = (ctx.nowMs - rec.updatedAtMs).coerceAtLeast(0L)
        if (rec.updatedAtMs <= 0L || rec.updatedAtMs > ctx.nowMs || ageMs >= ServerQualityScorer.TTL_MS) {
            return scorer.selectionScore(profile, ctx)
        }
        val decay = 0.5.pow(ageMs.toDouble() / ServerQualityScorer.HALF_LIFE_MS.toDouble())
        val successes = rec.successWeight * decay
        val failures = rec.failureWeight * decay
        val drops = if (rec.dropWeight == 0.0) 0.0 else rec.dropWeight * decay

        val effectiveLatency = rec.emaLatencyMs ?: profile.latencyMs?.toDouble()
        val latencyScore = if (effectiveLatency != null) {
            45.0 * (1.0 - (effectiveLatency / 2_000.0).coerceIn(0.0, 1.0))
        } else {
            20.0
        }
        val jitterScore = 15.0 - (rec.latencyJitterMs / 400.0).coerceIn(0.0, 1.0) * 15.0
        val checkReliability = 25.0 * (successes + 1.0) / (successes + failures + 2.0)
        val recoveryScore = if (rec.recoveryAttempts > 0) {
            10.0 * (rec.recoverySuccesses.toDouble() / rec.recoveryAttempts.toDouble())
        } else {
            6.0
        }
        val connectScore = rec.recentConnectMs?.let {
            5.0 * (1.0 - (it / 5_000.0).coerceIn(0.0, 1.0))
        } ?: 2.5

        val effectiveEvidence = successes + failures + drops
        val confidence = effectiveEvidence / (effectiveEvidence + k)
        val rawNonLatency = jitterScore + checkReliability + recoveryScore + connectScore
        val shrunkNonLatency = priorNonLatency + confidence * (rawNonLatency - priorNonLatency)

        val dropPenalty = (drops * 8.0).coerceAtMost(30.0)
        val cooldownPenalty = if (rec.cooldownUntilMs > ctx.nowMs) {
            val remainingRatio = ((rec.cooldownUntilMs - ctx.nowMs).toDouble() / ServerQualityScorer.COOLDOWN_DURATION_MS.toDouble()).coerceIn(0.0, 1.0)
            20.0 * remainingRatio
        } else {
            0.0
        }
        val favoriteBonus = if (profile.isFavorite) 5.0 else 0.0
        val raw = (latencyScore + shrunkNonLatency) * (0.8 + 0.2 * decay)
        return (raw + favoriteBonus - dropPenalty - cooldownPenalty).coerceIn(0.0, 100.0)
    }

    private fun evaluate(
        name: String,
        scenarios: List<Scenario>,
        hysteresis: Double = ServerQualityScorer.DEFAULT_SWITCH_HYSTERESIS,
        scoreFn: ((VpnProfile, Scenario) -> Double)?,
    ): EvalMetrics {
        var stable = 0
        var unstableTotal = 0
        var unstableStable = 0
        var trapTotal = 0
        var trapAvoided = 0
        var latencySum = 0L

        for (sc in scenarios) {
            val fastest = sc.candidates.minBy { it.latencyMs!! }
            val picked = if (scoreFn == null) {
                fastest
            } else {
                val scores = sc.candidates.associate { it.id to scoreFn(it, sc) }
                val best = sc.candidates.maxBy { scores.getValue(it.id) }
                if (sc.scorer.shouldSwitchCandidate(scores[fastest.id], scores[best.id], hysteresis)) best else fastest
            }
            val isOk = !(sc.dropNext10m[picked.id] ?: true)
            if (isOk) stable++
            if (sc.unstableScenario) {
                unstableTotal++
                if (isOk) unstableStable++
            }
            if (sc.hasSingleLuckyTrap) {
                trapTotal++
                if (!picked.id.contains("trap_single")) trapAvoided++
            }
            latencySum += picked.latencyMs ?: 0L
        }

        return EvalMetrics(
            name = name,
            total = scenarios.size,
            stable = stable,
            unstableTotal = unstableTotal,
            unstableStable = unstableStable,
            trapTotal = trapTotal,
            trapAvoided = trapAvoided,
            avgLatencyMs = latencySum.toDouble() / scenarios.size.coerceAtLeast(1),
        )
    }

    @Test
    fun benchmark_compareMinPingVs110VsConfidenceWeightedOnHoldout() {
        val train = buildScenarios(TRAIN_SEED, count = 160, forceUnstableRatio = 0.5)
        val holdout = buildScenarios(HOLDOUT_SEED, count = 180, forceUnstableRatio = 0.5)
        val unstableOnly = buildScenarios(UNSTABLE_SEED, count = 160, forceUnstableRatio = 1.0)

        // 1) Подбор K и prior на ОБУЧАЮЩЕЙ выборке (отложенная не используется для подбора!).
        val ks = listOf(2.0, 3.0, 4.0)
        val priors = listOf(36.0, 32.0, 28.0)
        var bestK = 3.0
        var bestPrior = 36.0
        var bestTrainScore = -1.0

        val trainBase = evaluate("train_1.1.0", train) { p, sc -> sc.scorer.selectionScore(p, sc.ctx) }
        log("TRAIN base=1.1.0 stable=${trainBase.stable}/${trainBase.total} (${fmt(trainBase.stablePct)}%) unstable=${trainBase.unstableStable}/${trainBase.unstableTotal} (${fmt(trainBase.unstablePct)}%) trapAvoided=${trainBase.trapAvoided}/${trainBase.trapTotal} avgMs=${fmt(trainBase.avgLatencyMs)}")

        for (prior in priors) {
            for (k in ks) {
                val m = evaluate("train_cw_k${k}_p${prior}", train) { p, sc ->
                    confidenceWeightedScore(p, sc.ctx, sc.scorer, k, prior)
                }
                log("TRAIN cand k=$k prior=$prior stable=${m.stable}/${m.total} (${fmt(m.stablePct)}%) unstable=${m.unstableStable}/${m.unstableTotal} (${fmt(m.unstablePct)}%) trapAvoided=${m.trapAvoided}/${m.trapTotal} avgMs=${fmt(m.avgLatencyMs)}")
                if (m.stablePct > bestTrainScore) {
                    bestTrainScore = m.stablePct
                    bestK = k
                    bestPrior = prior
                }
            }
        }

        // 2) Финальное сравнение на НЕЗАВИСИМОЙ отложенной выборке (180 сценариев).
        val hMinPing = evaluate("holdout_minPing", holdout, scoreFn = null)
        val h110 = evaluate("holdout_1.1.0", holdout) { p, sc -> sc.scorer.selectionScore(p, sc.ctx) }
        val hCand = evaluate("holdout_cw_k${bestK}_p${bestPrior}", holdout) { p, sc ->
            confidenceWeightedScore(p, sc.ctx, sc.scorer, bestK, bestPrior)
        }
        val hCandNeutralPrior = evaluate("holdout_cw_k3.0_p36.0", holdout) { p, sc ->
            confidenceWeightedScore(p, sc.ctx, sc.scorer, 3.0, 36.0)
        }

        for (m in listOf(hMinPing, h110, hCandNeutralPrior, hCand)) {
            log("HOLDOUT name=${m.name} stable=${m.stable}/${m.total} (${fmt(m.stablePct)}%) unstable=${m.unstableStable}/${m.unstableTotal} (${fmt(m.unstablePct)}%) trapAvoided=${m.trapAvoided}/${m.trapTotal} (${fmt(m.trapAvoidedPct)}%) avgMs=${fmt(m.avgLatencyMs)}")
        }

        // 3) Отдельная нестабильная выборка (160 сценариев).
        val uMinPing = evaluate("unstable_minPing", unstableOnly, scoreFn = null)
        val u110 = evaluate("unstable_1.1.0", unstableOnly) { p, sc -> sc.scorer.selectionScore(p, sc.ctx) }
        val uCand = evaluate("unstable_cw_k${bestK}_p${bestPrior}", unstableOnly) { p, sc ->
            confidenceWeightedScore(p, sc.ctx, sc.scorer, bestK, bestPrior)
        }
        for (m in listOf(uMinPing, u110, uCand)) {
            log("UNSTABLE name=${m.name} stable=${m.stable}/${m.total} (${fmt(m.stablePct)}%) trapAvoided=${m.trapAvoided}/${m.trapTotal} (${fmt(m.trapAvoidedPct)}%) avgMs=${fmt(m.avgLatencyMs)}")
        }

        // 3b) Отдельная когорта, где ложно-удачная одиночная проба (1 успех) реально имеет минимальный пинг против steady (8..10 успехов).
        val trapCohort = buildTrapCohort(TRAP_SEED, count = 160)
        val tMinPing = evaluate("trap_minPing", trapCohort, scoreFn = null)
        val t110 = evaluate("trap_1.1.0", trapCohort) { p, sc -> sc.scorer.selectionScore(p, sc.ctx) }
        val tCand = evaluate("trap_cw_k${bestK}_p${bestPrior}", trapCohort) { p, sc ->
            confidenceWeightedScore(p, sc.ctx, sc.scorer, bestK, bestPrior)
        }
        val t110OrderedAvoided = trapCohort.count { sc ->
            !FailoverSelector.orderedForFailover(sc.candidates, pingContext = sc.ctx, qualityScorer = sc.scorer).first().id.contains("trap_single")
        }
        for (m in listOf(tMinPing, t110, tCand)) {
            log("TRAP_COHORT name=${m.name} stable=${m.stable}/${m.total} (${fmt(m.stablePct)}%) trapAvoided=${m.trapAvoided}/${m.trapTotal} (${fmt(m.trapAvoidedPct)}%) avgMs=${fmt(m.avgLatencyMs)}")
        }
        log("TRAP_COHORT orderedForFailover_1.1.0 trapAvoided=$t110OrderedAvoided/${trapCohort.size} (${fmt(t110OrderedAvoided * 100.0 / trapCohort.size)}%)")

        // 4) Чувствительность порога гистерезиса DEFAULT_SWITCH_HYSTERESIS.
        val thresholds = listOf(10.0, 12.0, 15.0, 18.0, 20.0)
        for (t in thresholds) {
            val m110 = evaluate("hyst_1.1.0_$t", holdout, hysteresis = t) { p, sc -> sc.scorer.selectionScore(p, sc.ctx) }
            val mCand = evaluate("hyst_cw_$t", holdout, hysteresis = t) { p, sc ->
                confidenceWeightedScore(p, sc.ctx, sc.scorer, bestK, bestPrior)
            }
            log("HYSTERESIS threshold=$t | 1.1.0 stable=${m110.stable}/${m110.total} (${fmt(m110.stablePct)}%) trapAvoided=${m110.trapAvoided}/${m110.trapTotal} avgMs=${fmt(m110.avgLatencyMs)} | cw(k=$bestK,p=$bestPrior) stable=${mCand.stable}/${mCand.total} (${fmt(mCand.stablePct)}%) trapAvoided=${mCand.trapAvoided}/${mCand.trapTotal} avgMs=${fmt(mCand.avgLatencyMs)}")
        }

        // 5) Замер кейса «1 успех vs 10 успехов» при равном (60/60) и чуть более быстром (58/60) пинге для лучшего кандидата.
        val caseScorer = ServerQualityScorer()
        val caseCtx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BASE_NOW_MS)
        val single = profile("single", latencyMs = 58L)
        val steady = profile("steady", latencyMs = 60L)
        caseScorer.recordProbe(single, true, PingNetworkType.WIFI, PingEngine.XRAY, 58L, BASE_NOW_MS - 10_000L)
        repeat(10) { i ->
            caseScorer.recordProbe(steady, true, PingNetworkType.WIFI, PingEngine.XRAY, 60L + (i % 2) * 2L, BASE_NOW_MS - (10 - i) * 60_000L)
        }
        val s110Single = caseScorer.selectionScore(single, caseCtx)
        val s110Steady = caseScorer.selectionScore(steady, caseCtx)
        val sCwSingle = confidenceWeightedScore(single, caseCtx, caseScorer, bestK, bestPrior)
        val sCwSteady = confidenceWeightedScore(steady, caseCtx, caseScorer, bestK, bestPrior)
        log("CASE_SINGLE58_VS_STEADY60 1.1.0: single=${fmt(s110Single)} steady=${fmt(s110Steady)} diff=${fmt(s110Steady - s110Single)} | cw(k=$bestK,p=$bestPrior): single=${fmt(sCwSingle)} steady=${fmt(sCwSteady)} diff=${fmt(sCwSteady - sCwSingle)}")

        // Также проверим ключевой тест 1.1.0: recentDropCannotOutrankFreshUnscoredSuccess для лучшего кандидата.
        val dropScorer = ServerQualityScorer()
        val dropCtx = FailoverPingContext(PingNetworkType.WIFI, true, 10_000L)
        val flakyDrop = profile("flaky_d", latencyMs = 15L, measuredAtMs = 9_000L)
        val freshUnscored = profile("fresh_u", latencyMs = 25L, measuredAtMs = 9_000L)
        dropScorer.recordDrop(flakyDrop, true, PingNetworkType.WIFI, PingEngine.XRAY, 9_500L)
        val dFlaky = confidenceWeightedScore(flakyDrop, dropCtx, dropScorer, bestK, bestPrior)
        val dFresh = confidenceWeightedScore(freshUnscored, dropCtx, dropScorer, bestK, bestPrior)
        log("GUARD_RECENT_DROP cw(k=$bestK,p=$bestPrior): flaky=$dFlaky fresh=$dFresh diff=${fmt(dFresh - dFlaky)} ok=${dFresh - dFlaky >= 15.0}")

        // Инварианты самого теста: 1.1.0 должна существенно превосходить простой минимум пинга на отложенной выборке.
        assertTrue(h110.stable >= hMinPing.stable)
        assertTrue(u110.stable >= uMinPing.stable)
    }

    private fun buildTrapCohort(seed: Long, count: Int): List<Scenario> {
        val rng = Random(seed)
        val list = ArrayList<Scenario>(count)
        for (s in 0 until count) {
            val nowMs = BASE_NOW_MS + s * 120_000L
            val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = nowMs)
            val scorer = ServerQualityScorer()
            val candidates = ArrayList<VpnProfile>()
            val dropNext = HashMap<String, Boolean>()

            val trapPing = 35L + rng.nextInt(15) // 35..49 мс (минимальный пинг)
            val trap = profile("s${s}_trap_single", latencyMs = trapPing, measuredAtMs = nowMs - 20_000L)
            scorer.recordProbe(trap, true, PingNetworkType.WIFI, PingEngine.XRAY, trapPing, nowMs - 40_000L)
            candidates.add(trap)
            dropNext[trap.id] = rng.nextDouble() < 0.60

            for (i in 0 until 2) {
                val id = "s${s}_steady_$i"
                val basePing = 52L + rng.nextInt(30) // 52..81 мс
                val p = profile(id, latencyMs = basePing, measuredAtMs = nowMs - 30_000L)
                val checks = 8 + rng.nextInt(3)
                for (h in checks downTo 1) {
                    val at = nowMs - h * 180_000L
                    if (rng.nextDouble() < 0.96) {
                        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, basePing + rng.nextInt(12), at, 200L)
                    } else {
                        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, null, at)
                    }
                }
                candidates.add(p)
                dropNext[id] = rng.nextDouble() < 0.08
            }
            candidates.shuffle(rng)
            list.add(Scenario(s, nowMs, ctx, candidates, scorer, dropNext, unstableScenario = true, hasSingleLuckyTrap = true))
        }
        return list
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)

    private fun log(msg: String) {
        println("$TAG $msg")
    }
}
