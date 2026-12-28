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
}
