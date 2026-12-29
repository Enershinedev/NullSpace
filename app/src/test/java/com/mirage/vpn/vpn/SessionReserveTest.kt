package com.mirage.vpn.vpn

import com.mirage.vpn.data.*
import org.junit.Assert.*
import org.junit.Test

class SessionReserveTest {
    private val context = FailoverPingContext(PingNetworkType.WIFI, true, 10_000)
    private fun node(id: String, ms: Long) = VpnProfile(
        id, id, ProfileProtocol.VLESS, "$id.example.org", 443, "", "{}",
        latencyMs = ms, subscriptionId = "g", pingStatus = PingStatus.REACHABLE,
        pingMeasurement = PingMeasurement(9_000, PingNetworkType.WIFI),
    )
    private val root = node("root", 10)
    private val pool = listOf(root, node("a", 20), node("b", 30), node("c", 40), node("d", 50),
        node("foreign", 1).copy(subscriptionId = "another"),
        node("duplicate", 2).copy(address = root.address),
        node("alias", 21).copy(address = "A.example.org"))
    private val plan = SessionReserve.plan(pool, root, context, null)

    @Test fun serviceRejectsMovedCandidateEvenAfterSelectionWasCommitted() {
        val candidate = AutomaticCandidate(root, false, NetworkMeasurementBoundary(context))
        val digest = root.connectionConfigDigest(true)
        val fields = VpnIpc.toAutomaticStartFields(
            automaticExpectation = AutomaticStartExpectation.fromCandidate(candidate, digest),
        )!!
        val decoded = VpnIpc.parseAutomaticExpectationFields(fields)!!
        fun verify(p: VpnProfile) = AutomaticStartVerification.verifyForServiceStart(
            listOf(p), AppSettings(selectedProfileId = p.id, hy2ViaXray = true), p.id, digest,
            expectation = decoded, currentNetworkType = context.networkType, checkCurrentNetwork = true,
            nowMs = context.nowMs,
        )
        assertTrue(verify(root) is CandidateVerificationResult.Valid)
        assertTrue(verify(root.copy(subscriptionId = "other")) is CandidateVerificationResult.Rejected)
    }

    @Test fun automaticCommitRejectsChangedGroupEvenWithIdenticalConfig() {
        val boundary = NetworkMeasurementBoundary(context)
        val candidate = AutomaticCandidate(root, false, boundary)
        val updated = root.copy(subscriptionId = "other")
        val result = AutomaticStartVerification.verifyForSelection(
            listOf(updated), AppSettings(hy2ViaXray = true), candidate, boundary,
        )
        assertTrue(result is CandidateVerificationResult.Rejected)
    }

    @Test fun newMeasurementsCanRefillAnInitiallyEmptyReserve() {
        val empty = SessionReserve.plan(listOf(root), root, context, null)
        val later = context.copy(nowMs = context.nowMs + FailoverSelector.PING_FRESH_MS)
        val refreshed = node("new", 40).copy(pingMeasurement = PingMeasurement(later.nowMs - 1, later.networkType))
        assertEquals(refreshed, empty.next(listOf(root, refreshed), root.id, emptySet(), later))
    }

    @Test fun lateRefreshCannotReintroduceOldSlotsOrForeignNodes() {
        val later = context.copy(nowMs = context.nowMs + FailoverSelector.PING_FRESH_MS)
        fun fresh(id: String) = node(id, 1).copy(pingMeasurement = PingMeasurement(later.nowMs, later.networkType))
        val renewed = pool.take(2) + listOf(fresh("ab").copy(address = root.address),
            fresh("foreign").copy(subscriptionId = "other"), fresh("next"), fresh("last"), fresh("extra"))
        assertEquals("next", plan.next(renewed, "a", emptySet(), later)?.id)
        assertEquals("last", plan.next(renewed, "next", emptySet(), later)?.id)
        assertNull(plan.next(renewed, "last", emptySet(), later))
    }

    @Test fun staysInGroupDeduplicatesAndNeverCyclesAfterRecovery() {
        val group = FailoverSelector.inSelectedGroup(pool, root.id)
        assertTrue(group.isNotEmpty() && group.all { it.subscriptionId == "g" })
        assertTrue(FailoverSelector.inSelectedGroup(pool, "deleted").isEmpty())
        fun next(active: String) = plan.next(pool, active, emptySet(), context)?.id
        assertEquals("a", next("root"))
        assertEquals("b", next("a"))
        assertEquals("c", next("b"))
        assertNull(next("c"))
        assertNull(next("foreign"))
        assertNull(plan.next(pool, root.id, setOf("a", "b", "c"), context))
    }

    @Test fun rechecksLibraryAtUseTimeAndRejectsChangedRouteOrExpiredResults() {
        val edited = pool.filterNot { it.id == "a" }.map {
            if (it.id == "b") it.copy(port = 8443) else it
        }
        assertEquals("c", plan.next(edited, root.id, emptySet(), context)?.id)
        assertNull(plan.next(edited, root.id, setOf("c"), context))
        assertNull(plan.next(pool.drop(1), root.id, emptySet(), context))
        assertNull(plan.next(pool, root.id, emptySet(), context.copy(networkType = PingNetworkType.CELLULAR)))
        assertNull(plan.next(pool, root.id, emptySet(), context.copy(nowMs = 10_000 + FailoverSelector.PING_FRESH_MS)))
        assertFalse(plan.accepts(pool[1].copy(pingStatus = PingStatus.INCONCLUSIVE), context))
        assertFalse(plan.accepts(pool[1].copy(subscriptionId = "another"), context))
    }

    @Test fun networkSwitchRefillsFromFreshCandidateOnNewNetworkMeasuredBeforePlan() {
        val lteCandidate = node("lte", 25).copy(
            pingMeasurement = PingMeasurement(9_500L, PingNetworkType.CELLULAR),
        )
        val all = listOf(root, node("wifiOnly", 15), lteCandidate)
        val reserve = SessionReserve.plan(all, root, context, null)
        val lteCtx = context.copy(networkType = PingNetworkType.CELLULAR, nowMs = context.nowMs + 5_000L)
        assertEquals(lteCandidate.id, reserve.next(all, root.id, emptySet(), lteCtx)?.id)
    }

    @Test fun deletedFailedSlotEndpointCannotBeReusedUnderANewId() {
        val b1 = node("b1", 20)
        val reserve = SessionReserve.plan(listOf(root, b1), root, context, null)
        val later = context.copy(nowMs = context.nowMs + 10_000L)
        val b1Reborn = node("b1_reborn", 10).copy(
            address = b1.address.uppercase(),
            port = b1.port,
            pingMeasurement = PingMeasurement(later.nowMs - 1, PingNetworkType.WIFI),
        )
        val b2 = node("b2", 50).copy(
            pingMeasurement = PingMeasurement(later.nowMs - 1, PingNetworkType.WIFI),
        )
        assertEquals("b2", reserve.next(listOf(root, b1Reborn, b2), root.id, setOf("b1"), later)?.id)
    }

    @Test fun changedFailedSlotShouldNotEraseItsOldAddress() {
        val later = context.copy(nowMs = 20_000)
        val moved = node("a", 20).copy(address = "moved.example.org")
        val alias = node("new", 1).copy(address = "a.example.org", pingMeasurement = PingMeasurement(19_000, PingNetworkType.WIFI))
        val safe = node("safe", 50).copy(pingMeasurement = PingMeasurement(19_000, PingNetworkType.WIFI))
        assertEquals("a", plan.next(pool, root.id, emptySet(), context)?.id)
        assertEquals("safe", plan.next(listOf(root, moved, alias, safe), root.id, setOf("a"), later)?.id)
    }

    @Test fun manualStartFailoverSkipsActiveAndTriedAliasesWithoutExcludingOtherPorts() {
        val otherPort = node("otherPort", 80).copy(address = root.address, port = 8443)
        val candidates = pool.take(2) + pool.takeLast(2) + node("dot", 1).copy(address = "A.example.org.") + otherPort
        assertEquals("otherPort", Outage.next(candidates, "a", setOf(root.id), context)?.id)
        assertNull(Outage.next(candidates.dropLast(1), "a", setOf(root.id), context))
    }

    @Test fun changedRouteCannotTriggerManualSessionFailover() {
        val unstable = context.copy(routeStability = com.mirage.vpn.core.PingRouteStability.ROUTE_CHANGED)
        assertNull(Outage.next(pool, root.id, emptySet(), unstable))
    }

    @Test fun networkChangeReranksEvenWhenAnOldSlotHasAlreadyBeenRetested() {
        val cell = context.copy(networkType = PingNetworkType.CELLULAR, nowMs = 20_000)
        val updated = node("a", 400).copy(pingMeasurement = PingMeasurement(19_000, cell.networkType))
        val better = node("cell", 25).copy(pingMeasurement = PingMeasurement(9_000, cell.networkType))
        assertEquals(better, plan.next(listOf(root, updated, better), root.id, emptySet(), cell))
    }
}
