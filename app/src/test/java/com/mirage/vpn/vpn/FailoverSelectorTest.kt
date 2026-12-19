package com.mirage.vpn.vpn

import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FailoverSelectorTest {

    private fun profile(
        id: String,
        status: PingStatus,
        latency: Long? = null,
        favorite: Boolean = false,
    ) = VpnProfile(
        id = id,
        name = id,
        protocol = ProfileProtocol.VLESS,
        address = "1.1.1.1",
        port = 443,
        rawUri = "",
        configJson = "{}",
        latencyMs = latency,
        pingStatus = status,
        isFavorite = favorite,
    )

    @Test
    fun pickFastestReachable_picksLowestLatencyRespectingExclusions() {
        val list = listOf(
            profile("p1", PingStatus.REACHABLE, 120L),
            profile("p2", PingStatus.REACHABLE, 45L),
            profile("p3", PingStatus.UNREACHABLE, null),
        )
        assertEquals("p2", FailoverSelector.pickFastestReachable(list)?.id)
        assertEquals("p1", FailoverSelector.pickFastestReachable(list, excludeIds = setOf("p2"))?.id)
        assertNull(FailoverSelector.pickFastestReachable(listOf(profile("p3", PingStatus.UNTESTED))))
    }

    @Test
    fun pickNextFailoverCandidate_prefersReachableThenFavoriteUntestedThenUntested() {
        val list = listOf(
            profile("dead", PingStatus.UNREACHABLE),
            profile("untested", PingStatus.UNTESTED),
            profile("fav_untested", PingStatus.UNTESTED, favorite = true),
            profile("fast", PingStatus.REACHABLE, 60L),
        )
        assertEquals("fast", FailoverSelector.pickNextFailoverCandidate(list, emptySet())?.id)
        assertEquals("fav_untested", FailoverSelector.pickNextFailoverCandidate(list, setOf("fast"))?.id)
        assertEquals("untested", FailoverSelector.pickNextFailoverCandidate(list, setOf("fast", "fav_untested"))?.id)
        assertNull(FailoverSelector.pickNextFailoverCandidate(list, setOf("fast", "fav_untested", "untested")))
    }
}
