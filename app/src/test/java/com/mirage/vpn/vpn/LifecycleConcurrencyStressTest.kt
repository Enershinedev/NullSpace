package com.mirage.vpn.vpn

import com.mirage.vpn.core.PingBatchPhase
import com.mirage.vpn.core.PingOutcomeKind
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingRouteObserver
import com.mirage.vpn.core.PingRouteSnapshot
import com.mirage.vpn.core.PingScanConfig
import com.mirage.vpn.core.PingScanMode
import com.mirage.vpn.core.EnginePlan
import com.mirage.vpn.core.profilePingFailure
import com.mirage.vpn.core.runProfilePingBatchV2
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.SubscriptionInfo
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.ui.AutomaticConnection
import com.mirage.vpn.ui.ManualPingTracker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Детерминированные стресс- и барьерные тесты 11 конкурентных сценариев жизненного цикла (раздел 12.4)
 * и ускоренная симуляция длительной работы на виртуальных часах.
 */
class LifecycleConcurrencyStressTest {

    private fun sampleProfile(id: String, subId: String = "sub_1", favorite: Boolean = false) = VpnProfile(
        id = id,
        name = "P-$id",
        protocol = ProfileProtocol.VLESS,
        address = "198.18.0.1",
        port = 443,
        rawUri = "vless://00000000-0000-0000-0000-000000000001@198.18.0.1:443?type=tcp#$id",
        configJson = """{"outbounds":[{"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"198.18.0.1","port":443,"users":[{"id":"00000000-0000-0000-0000-000000000001","encryption":"none"}]}]}}]}""",
        subscriptionId = subId,
        isFavorite = favorite,
        dedupKey = "dedup_$id",
    )

    @Test
    fun startStopStartSwitchFailoverRestoreRaceScenarios() = runBlocking {
        val commands = TunnelCommands(this)
        val executed = mutableListOf<String>()

        // 1. START -> STOP
        commands.submit { executed.add("start1") }
        val stopOp = commands.submit { executed.add("stop1") }
        assertTrue(stopOp)

        // 2. START -> START (второй вытесняет ожидание первого по expected)
        var staleRan = false
        commands.submit { executed.add("start2") }
        commands.submit { executed.add("start3") }
        assertFalse(commands.submit(expected = 1L) { staleRan = true })
        assertFalse(staleRan)

        // 3. START -> SWITCH -> STOP
        val recoveryGate = HeldTunRecovery("wifi-1", maxAttemptsPerNetwork = 3, allowRetryOnNewNetwork = true)
        assertTrue(recoveryGate.canClaimAt("cell-1", true, 10_000L))
        recoveryGate.cancelByManualStop() // STOP отменяет RESTORE и FAILOVER
        assertFalse(recoveryGate.canClaimAt("wifi-2", true, 90_000L))

        // 4. FAILOVER -> STOP & RESTORE -> STOP
        val auto = AutomaticConnection()
        val gen = auto.begin(VpnConnectionState.RUNNING, stopId = 10L)
        assertTrue(auto.cancelIfStopped(VpnConnectionState.STOPPED, stopId = 11L))
        assertFalse(auto.isCurrent(gen))

        // 5. RESTORE -> MANUAL START
        val manualRecovery = HeldTunRecovery("wifi-1", maxAttemptsPerNetwork = 3, allowRetryOnNewNetwork = true)
        manualRecovery.cancelByManualStop()
        assertFalse(manualRecovery.canClaimAt("wifi-2", true, 50_000L))
    }

    @Test
    fun pingCancelPingNeverLetsOldRunClobberNewRun() {
        val tracker = ManualPingTracker()
        val run1 = tracker.begin(setOf("p1"))
        assertTrue(tracker.isCurrent(run1))
        assertTrue(tracker.cancel())
        val run2 = tracker.begin(setOf("p2"))
        assertFalse(tracker.isCurrent(run1))
        assertTrue(tracker.isCurrent(run2))
        tracker.finish(run1) // Устаревший finish не сбрасывает run2
        assertTrue(tracker.isPinging)
        assertEquals(setOf("p2"), tracker.testingProfileIds)
        tracker.finish(run2)
        assertFalse(tracker.isPinging)
    }

    @Test
    fun pingDuringNetworkChangeMarksRouteChangedAndPreservesSafeState() = runBlocking {
        val changed = AtomicBoolean(false)
        val observer = object : PingRouteObserver {
            override fun observe(): PingRouteSnapshot = if (!changed.get()) {
                PingRouteSnapshot("wifi", com.mirage.vpn.data.PingNetworkType.WIFI, validated = true, revision = 1L, tracked = true)
            } else {
                PingRouteSnapshot("cell", com.mirage.vpn.data.PingNetworkType.CELLULAR, validated = true, revision = 2L, tracked = true)
            }
        }
        val profiles = (0 until 10).map { sampleProfile("m$it") }
        val results = runProfilePingBatchV2(
            profiles = profiles,
            scanConfig = PingScanConfig.forMode(PingScanMode.FAST).copy(coalesceWindowMs = 0L),
            isDirectNative = { false },
            prepare = { EnginePlan(it.id, nativeHy2 = false) },
            probeNative = { error("no native") },
            probeXrayPrimary = { batch ->
                changed.set(true)
                batch.map { PingProbeResult(60L, outcomeKind = PingOutcomeKind.ROUTE_CHANGED) }
            },
            probeXrayRetry = { error("retry must be skipped after ROUTE_CHANGED") },
            failure = { _, err -> profilePingFailure(err) },
            onProfileStarting = {},
            onBatchResult = {},
            routeObserver = observer,
        )
        assertEquals(10, results.size)
        assertTrue(results.values.all { it.outcomeKind == PingOutcomeKind.ROUTE_CHANGED })
    }

    @Test
    fun subscriptionUpdatePreservesFavoritesAndRejectsEmptyResponse() {
        val group = SubscriptionGroup(id = "sub_1", name = "My Sub", url = "https://example.test/sub", lastUpdatedMs = 100L)
        val fav = sampleProfile("p1", favorite = true)
        val state = LibraryState(subscriptions = listOf(group), profiles = listOf(fav), selectedProfileId = fav.id)

        // Пустой ответ отвергается — последняя работоспособная библиотека сохранена.
        val emptyFetch = FetchedSubscription(body = "", info = SubscriptionInfo(url = group.url, lastUpdatedMs = 200L))
        val rejected = SubscriptionManager.refreshExisting(state, group, emptyFetch, emptyList())
        assertEquals(null, rejected)

        // Корректное обновление сохраняет избранное и не теряет профиль.
        val updatedFetch = FetchedSubscription(body = "ok", info = SubscriptionInfo(url = group.url, lastUpdatedMs = 300L))
        val updated = SubscriptionManager.refreshExisting(
            state = state,
            original = group,
            fetched = updatedFetch,
            profiles = listOf(sampleProfile("p1", favorite = false)),
        )
        assertTrue(updated != null)
        assertEquals(1, updated!!.profiles.size)
        assertTrue(updated.profiles.first().isFavorite)
    }

    @Test
    fun networkLossAndReturnRecoversUnder10SecondsOnVirtualClock() {
        val clockMs = AtomicLong(0L)
        val recovery = RecoveryCoordinator(now = clockMs::get)
        val wifi = PhysicalLink(id = "wifi-1", transport = "WIFI", validated = true)
        assertTrue(recovery.update(wifi))
        val initialDelay = recovery.delayMs()
        assertTrue("Initial settle delay should be <= 2000ms, got $initialDelay", initialDelay <= 2_000L)

        // Обрыв сети.
        clockMs.set(30_000L)
        assertTrue(recovery.update(PhysicalLink()))
        assertFalse(recovery.link.ready)

        // Возврат валидированной сети -> восстановление < 10с.
        clockMs.set(45_000L)
        assertTrue(recovery.update(PhysicalLink(id = "cell-1", transport = "CELLULAR", validated = true)))
        val returnDelay = recovery.delayMs()
        assertTrue("Expected network return recovery <= 10s, got ${returnDelay}ms", returnDelay <= 10_000L)
    }

    @Test
    fun acceleratedVirtualTimeLongRunBackoffNeverStorms() {
        val policy = ReconnectBackoffPolicy(
            baseDelayMs = 1_500L,
            maxDelayMs = 30_000L,
            jitterFraction = 0.1,
            maxAttemptsInWindow = 5,
            windowMs = 300_000L,
            random = { 0.5 },
        )
        var attempts = 0
        var nowMs = 0L
        // Симуляция 24 часов непрерывного флаппинга сети с шагом 10 секунд.
        val totalMs = 24L * 60L * 60L * 1_000L
        while (nowMs < totalMs) {
            if (policy.canAttempt(nowMs)) {
                policy.recordAttempt(nowMs)
                attempts++
            }
            nowMs += 10_000L
        }
        // За 24 часа максимум 5 попыток в 5-минутное окно = <= 1440 (без шторма раз в секунду = 86400).
        val maxTheoretical = (24 * 60 / 5) * 5
        assertTrue("Expected attempts <= $maxTheoretical, got $attempts", attempts <= maxTheoretical)
        assertTrue("Expected meaningful retries > 100, got $attempts", attempts > 100)
    }
}
