package com.mirage.vpn.ui

import com.mirage.vpn.data.*
import com.mirage.vpn.ui.NullSpaceTab.*
import org.junit.Assert.*
import org.junit.Test

class ProfileNavigationTest {
    private val names = mapOf("g1" to "Север", "g2" to "Запад")
    private val a = VpnProfile("a", "Первый", ProfileProtocol.VLESS, "one.invalid", 443, "", "{}",
        subscriptionId = "g1", latencyMs = 18, isFavorite = true)
    private val b = VpnProfile("b", "Второй", ProfileProtocol.HYSTERIA2, "two.invalid", 443, "", "{}",
        subscriptionId = "g2")
    private val profiles = listOf(a, b)

    @Test fun onlyRootDestinationsAreTabs() {
        assertEquals(listOf(HOME, LIBRARY, SETTINGS), bottomTabs)
        assertEquals(HOME, PICKER.backTarget(HOME, false))
        assertEquals(HOME, SETTINGS.backTarget(HOME, false))
        assertEquals(HOME, LIBRARY.backTarget(HOME, false))
        assertEquals(PICKER, LIBRARY.backTarget(HOME, true))
        assertEquals(LIBRARY, LOGS.backTarget(LIBRARY, true))
        assertEquals(SETTINGS, LOGS.backTarget(SETTINGS, false))
    }

    @Test fun restoredRoutesIncludeLegacyLogsOrigin() {
        assertEquals(LIBRARY, restoredTab("SERVERS"))
        assertEquals(LIBRARY, LOGS.backTarget(NullSpaceTab.valueOf("SERVERS"), false))
        assertEquals(HOME, restoredTab(null))
        assertEquals(HOME, restoredTab("unknown"))
        for (route in listOf(HOME, PICKER, LIBRARY, LOGS, SETTINGS)) {
            assertEquals(route, restoredTab(route.name))
        }
    }

    @Test fun searchIncludesAddressAndGroupAndIgnoresCaseAndOuterWhitespace() {
        fun search(text: String) = profiles.matchingProfiles(names, text, null, false, false).values.flatten()
        assertEquals(listOf(a), search(" ПЕРВ "))
        assertEquals(listOf(b), search("two.INV"))
        assertEquals(listOf(a), search("север"))
        assertEquals(emptyList<VpnProfile>(), search("missing"))
        assertEquals(profiles, search(""))
    }

    @Test fun combinedFiltersAreAnIntersectionAndResetIsComplete() {
        val search = ProfileSearch("в", ProfileProtocol.VLESS, favorites = true, reachable = true)
        fun matches() = profiles.matchingProfiles(names, search.query, search.protocol,
            search.favorites, search.reachable)
        assertEquals(mapOf("g1" to listOf(a)), matches())
        search.protocol = b.protocol
        assertTrue(matches().isEmpty())
        search.clear()
        assertFalse(search.filtering)
        assertEquals(profiles, matches().values.flatten())
    }

    @Test fun clearingCategoriesAndProtocolKeepsSearchText() {
        val search = ProfileSearch("Запад", ProfileProtocol.VLESS, favorites = true, reachable = true)
        search.clearFilters()
        assertEquals("Запад", search.query)
        assertTrue(search.filtering)
        assertFalse(search.favorites)
        assertFalse(search.reachable)
        assertNull(search.protocol)
    }

    @Test fun selectedOutlineAndLiveIndicatorAreIndependent() {
        val vpn = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = b.id,
            updatedAtMs = 1000, socksPort = 1080)
        val selected = vpn.profileRole(a.id, a.id, 1000)
        assertTrue(selected.chosen)
        assertFalse(selected.inTunnel)
        val live = vpn.profileRole(b.id, a.id, 1000)
        assertTrue(live.inTunnel)
        assertFalse(live.chosen)
        val both = vpn.profileRole(b.id, b.id, 1000)
        assertTrue(both.chosen && both.inTunnel)
        val held = vpn.copy(trafficHeld = true).profileRole(b.id, b.id, 1000)
        assertTrue(held.chosen)
        assertFalse(held.inTunnel)
    }

    @Test fun onlyConfirmedSessionGetsTunnelCaption() {
        val vpn = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = b.id,
            updatedAtMs = 1000, socksPort = 1080)
        assertNull(vpn.profileRole(a.id, null, 1000).caption)
        assertEquals("В туннеле", vpn.profileRole(b.id, null, 1000).caption)
        assertNull(vpn.copy(state = VpnConnectionState.STOPPED).profileRole(b.id, null, 1000).caption)
        assertNotEquals("В туннеле", vpn.copy(trafficHeld = true).profileRole(b.id, null, 1000).caption)
        assertNotEquals("В туннеле", vpn.copy(socksPort = 0).profileRole(b.id, null, 1000).caption)
        assertNotEquals("В туннеле", vpn.profileRole(b.id, null, 1000 + LIVE_STATE_FRESH_MS + 1).caption)
        assertNotEquals("В туннеле", vpn.copy(health = ConnectionHealth.CHECKING).profileRole(b.id, null, 1000).caption)
    }
}
