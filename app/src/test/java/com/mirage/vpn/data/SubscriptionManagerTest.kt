package com.mirage.vpn.data

import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.ShareLinkParsers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionManagerTest {

    private fun makeProfile(rawUri: String, index: Int): VpnProfile =
        ShareLinkParsers.parseUri(rawUri, index)!!.let {
            it.copy(dedupKey = ShareLinkParsers.canonicalDedupKey(it.rawUri, it.configJson))
        }

    @Test
    fun delayedRefreshCannotRecreateDeletedGroupOrReplaceNewerVersion() {
        val empty = LibraryState(emptyList(), emptyList(), null)
        val fetched = FetchedSubscription("", SubscriptionInfo(url = "https://example.org/sub", lastUpdatedMs = 10))
        val profiles = listOf(makeProfile("hy2://pass@example.org:443", 0))
        val state = SubscriptionManager.upsertUrlSubscription(empty, fetched, profiles).first
        val group = state.subscriptions.single()
        assertNull(SubscriptionManager.refreshExisting(empty, group, fetched, profiles))
        val newer = state.copy(subscriptions = listOf(group.copy(lastUpdatedMs = 20)))
        assertNull(SubscriptionManager.refreshExisting(newer, group, fetched, profiles))
        val renamed = SubscriptionManager.renameSubscription(state, group.id, "Custom")
        val merged = SubscriptionManager.refreshExisting(renamed, group, fetched, profiles)
        assertEquals("Custom", merged?.subscriptions?.single()?.name)
    }

    @Test
    fun addingSecondSubscription_doesNotOverwriteFirst_andRefreshPreservesState() {
        val sub1Url = "https://one.example/sub"
        val sub2Url = "https://two.example/sub"

        val p1 = makeProfile("vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443?security=tls#S1-A", 0)
        val p2 = makeProfile("vless://22222222-2222-2222-2222-222222222222@2.2.2.2:443?security=tls#S2-A", 0)

        var state = LibraryState(emptyList(), emptyList(), null)
        state = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("raw", SubscriptionInfo(url = sub1Url, title = "Sub One")),
            listOf(p1),
        ).first

        state = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("raw", SubscriptionInfo(url = sub2Url, title = "Sub Two")),
            listOf(p2),
        ).first

        assertEquals(2, state.subscriptions.size)
        assertEquals(2, state.profiles.size)

        val sub1Id = state.subscriptions[0].id
        val sub1ProfileId = state.profiles.first { it.subscriptionId == sub1Id }.id

        state = SubscriptionManager.toggleProfileFavorite(state, sub1ProfileId)
        state = SubscriptionManager.toggleSubscriptionCollapsed(state, sub1Id)
        state = SubscriptionManager.setSubscriptionSortMode(state, sub1Id, ServerSortMode.PING_ASC)
        state = SubscriptionManager.renameSubscription(state, sub1Id, "My Custom Sub 1")

        // Refresh Sub One with new server + renamed S1-A (same URI without fragment -> same dedupKey)
        val p1Renamed = makeProfile("vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443?security=tls#S1-A-New", 0)
        val p1Extra = makeProfile("vless://33333333-3333-3333-3333-333333333333@3.3.3.3:443?security=tls#S1-B", 1)

        val (refreshed, wasUpdated) = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("raw", SubscriptionInfo(url = sub1Url, title = "Server Title Ignored")),
            listOf(p1Renamed, p1Extra),
        )
        assertTrue(wasUpdated)
        assertEquals(2, refreshed.subscriptions.size)
        assertEquals(3, refreshed.profiles.size)

        val sub1After = refreshed.subscriptions.first { it.id == sub1Id }
        assertEquals("My Custom Sub 1", sub1After.name)
        assertTrue(sub1After.isCollapsed)
        assertEquals(ServerSortMode.PING_ASC, sub1After.sortMode)

        val sub1Profiles = refreshed.profiles.filter { it.subscriptionId == sub1Id }
        assertTrue(sub1Profiles.first { it.name == "S1-A-New" }.isFavorite)
        assertFalse(sub1Profiles.first { it.name == "S1-B" }.isFavorite)
    }

    @Test
    fun addManualKeys_deduplicatesAndDoesNotTouchSubscriptions() {
        val subUrl = "https://one.example/sub"
        val subProfile = makeProfile("vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443?security=tls#SubNode", 0)
        var state = SubscriptionManager.upsertUrlSubscription(
            LibraryState(emptyList(), emptyList(), null),
            FetchedSubscription("raw", SubscriptionInfo(url = subUrl, title = "Sub")),
            listOf(subProfile),
        ).first

        val k1 = makeProfile("hy2://pass@9.9.9.9:443?sni=hy.test#Manual1", 0)
        val k1Dup = makeProfile("hy2://pass@9.9.9.9:443?sni=hy.test#Manual1Renamed", 1)
        val k2 = makeProfile("hy2://pass2@8.8.8.8:443?sni=hy2.test#Manual2", 2)

        val (afterAdd, added, skipped) = SubscriptionManager.addManualKeys(state, listOf(k1, k1Dup, k2))
        assertEquals(2, added)
        assertEquals(1, skipped)
        assertEquals(2, afterAdd.subscriptions.size)
        assertEquals(3, afterAdd.profiles.size)

        val (_, added2, skipped2) = SubscriptionManager.addManualKeys(afterAdd, listOf(k1))
        assertEquals(0, added2)
        assertEquals(1, skipped2)
    }

    @Test
    fun favoriteSubscriptionsPinnedOnTop_andPingResultsApplyCleanly() {
        val s1 = SubscriptionGroup(id = "s1", name = "First", isFavorite = false)
        val s2 = SubscriptionGroup(id = "s2", name = "Second", isFavorite = true)
        val s3 = SubscriptionGroup(id = "s3", name = "Third", isFavorite = false)
        val ordered = SubscriptionManager.orderedSubscriptions(listOf(s1, s2, s3))
        assertEquals(listOf("s2", "s1", "s3"), ordered.map { it.id })

        val p = makeProfile("vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443?security=tls#N", 0)
        val state = LibraryState(listOf(s1), listOf(p), p.id)
        val tested = mapOf(p.id to p)
        val failed = SubscriptionManager.applyPingResults(state, mapOf(p.id to PingProbeResult(null, "timeout")), tested)
        assertEquals(PingStatus.INCONCLUSIVE, failed.profiles[0].pingStatus)
        assertNull(failed.profiles[0].latencyMs)
        assertEquals("timeout", failed.profiles[0].lastPingError)

        val ok = SubscriptionManager.applyPingResults(failed, mapOf(p.id to PingProbeResult(85L, null)), tested)
        assertEquals(PingStatus.REACHABLE, ok.profiles[0].pingStatus)
        assertEquals(85L, ok.profiles[0].latencyMs)
        assertNull(ok.profiles[0].lastPingError)
    }

    @Test fun delayedPingCannotReplaceNewerMeasurementsOrApplyToChangedProfile() {
        val p = makeProfile("hy2://pass@example.org:443", 0)
        val tested = mapOf(p.id to p)
        val measurement = PingMeasurement(1_000, PingNetworkType.WIFI, PingEngine.NATIVE_HY2, false)
        val ping = mapOf(p.id to PingProbeResult(90, measurement = measurement))
        val state = LibraryState(emptyList(), listOf(p), p.id)
        val measured = SubscriptionManager.applyPingResults(state, ping, tested)
        assertEquals(measurement, measured.profiles.single().pingMeasurement)

        val deleted = LibraryState(emptyList(), emptyList(), null)
        assertEquals(deleted, SubscriptionManager.applyPingResults(deleted, ping, tested))
        val future = p.copy(pingMeasurement = measurement.copy(measuredAtMs = Long.MAX_VALUE))
        assertEquals(measured, SubscriptionManager.applyPingResults(state.copy(profiles = listOf(future)), ping, tested))

        val older = mapOf(p.id to PingProbeResult(5, measurement = measurement.copy(measuredAtMs = 900)))
        assertEquals(measured, SubscriptionManager.applyPingResults(measured, older, tested))
        val changed = state.copy(profiles = listOf(p.copy(configJson = "{}")))
        assertEquals(changed, SubscriptionManager.applyPingResults(changed, ping, tested))
    }

    @Test fun applyPingResultsRejectsFutureTimestampAndEqualTimestampOverwrite() {
        val p = makeProfile("hy2://pass@example.org:443", 0)
        val tested = mapOf(p.id to p)
        val baseMeasurement = PingMeasurement(10_000L, PingNetworkType.WIFI, PingEngine.NATIVE_HY2, false)
        val state = LibraryState(emptyList(), listOf(p), p.id)
        val measured = SubscriptionManager.applyPingResults(
            state,
            mapOf(p.id to PingProbeResult(90L, measurement = baseMeasurement)),
            tested,
        )
        // Будущая метка времени не должна перезаписывать статус, задержку или ошибку.
        val futureIncoming = mapOf(
            p.id to PingProbeResult(
                delayMs = 5L,
                measurement = baseMeasurement.copy(measuredAtMs = System.currentTimeMillis() + 60_000L),
            ),
        )
        assertEquals(measured, SubscriptionManager.applyPingResults(measured, futureIncoming, tested))

        // При равном времени устаревшая операция не должна перетирать более новую.
        val sameTimeStale = mapOf(
            p.id to PingProbeResult(
                delayMs = null,
                error = "stale timeout",
                measurement = baseMeasurement,
            ),
        )
        assertEquals(measured, SubscriptionManager.applyPingResults(measured, sameTimeStale, tested))

        // Недостоверный результат со сменившегося маршрута отвергается.
        val routeChanged = mapOf(
            p.id to PingProbeResult(
                delayMs = 12L,
                measurement = baseMeasurement.copy(measuredAtMs = 20_000L, networkType = null),
                routeStability = com.mirage.vpn.core.PingRouteStability.ROUTE_CHANGED,
            ),
        )
        assertEquals(measured, SubscriptionManager.applyPingResults(measured, routeChanged, tested, nowMs = 30_000L))

        // Несовместимый режим Hy2 отвергается при проверке expectedHy2ViaXray.
        val wrongHy2Mode = mapOf(
            p.id to PingProbeResult(
                delayMs = 15L,
                measurement = baseMeasurement.copy(measuredAtMs = 25_000L, hy2ViaXray = true),
            ),
        )
        assertEquals(
            measured,
            SubscriptionManager.applyPingResults(measured, wrongHy2Mode, tested, expectedHy2ViaXray = false, nowMs = 30_000L),
        )

        // Старая ошибочная метка из будущего НЕ блокирует исправление корректным замером.
        val corruptedOld = state.copy(
            profiles = listOf(p.copy(pingMeasurement = baseMeasurement.copy(measuredAtMs = Long.MAX_VALUE))),
        )
        val validFix = mapOf(
            p.id to PingProbeResult(
                delayMs = 70L,
                measurement = baseMeasurement.copy(measuredAtMs = 28_000L, hy2ViaXray = false),
            ),
        )
        val fixed = SubscriptionManager.applyPingResults(corruptedOld, validFix, tested, expectedHy2ViaXray = false, nowMs = 30_000L)
        assertEquals(70L, fixed.profiles.single().latencyMs)
        assertEquals(28_000L, fixed.profiles.single().pingMeasurement?.measuredAtMs)
    }

    @Test fun subscriptionRefreshRetainsPingOnlyForUnchangedConfiguration() {
        val empty = LibraryState(emptyList(), emptyList(), null)
        val fetched = FetchedSubscription("", SubscriptionInfo(url = "https://example.org/sub"))
        val raw = makeProfile("hy2://pass@example.org:443", 0)
        val added = SubscriptionManager.upsertUrlSubscription(empty, fetched, listOf(raw)).first
        val p = added.profiles.single()
        val measurement = PingMeasurement(1_000, PingNetworkType.ETHERNET)
        val verified = p.copy(latencyMs = 50, pingStatus = PingStatus.REACHABLE, pingMeasurement = measurement, isFavorite = true)
        val state = added.copy(profiles = listOf(verified))
        val renamed = SubscriptionManager.upsertUrlSubscription(state, fetched, listOf(raw.copy(name = "Renamed"))).first
        assertEquals(measurement, renamed.profiles.single().pingMeasurement)
        val changed = SubscriptionManager.upsertUrlSubscription(state, fetched, listOf(raw.copy(configJson = "{}"))).first
        assertEquals(p.id, changed.profiles.single().id)
        assertTrue(changed.profiles.single().isFavorite)
        assertNull(changed.profiles.single().pingMeasurement)
        assertNull(changed.profiles.single().latencyMs)
        assertEquals(PingStatus.UNTESTED, changed.profiles.single().pingStatus)
    }
}
