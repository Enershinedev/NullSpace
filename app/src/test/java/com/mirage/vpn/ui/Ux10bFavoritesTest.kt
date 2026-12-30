package com.mirage.vpn.ui

import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ux10bFavoritesTest {
    private val names = mapOf("g1" to "Европа")
    private val fav = VpnProfile(
        id = "p1",
        name = "Хельсинки",
        protocol = ProfileProtocol.VLESS,
        address = "203.0.113.10",
        port = 443,
        rawUri = "",
        configJson = "{}",
        latencyMs = 34L,
        pingStatus = PingStatus.REACHABLE,
        subscriptionId = "g1",
        isFavorite = true,
    )
    private val regular = VpnProfile(
        id = "p2",
        name = "Стокгольм",
        protocol = ProfileProtocol.HYSTERIA2,
        address = "203.0.113.11",
        port = 443,
        rawUri = "",
        configJson = "{}",
        latencyMs = 58L,
        pingStatus = PingStatus.REACHABLE,
        subscriptionId = "g1",
        isFavorite = false,
    )

    @Test
    fun favoritesOnlyFlagTracksOnlyPureFavoritesFilter() {
        val search = ProfileSearch()
        assertFalse(search.isFavoritesOnly)
        assertFalse(search.filtering)

        search.toggleFavoritesFilter()
        assertTrue(search.favorites)
        assertTrue(search.filtering)
        assertTrue(search.isFavoritesOnly)

        search.query = "хел"
        assertFalse(search.isFavoritesOnly)
        search.query = ""
        assertTrue(search.isFavoritesOnly)

        search.protocol = ProfileProtocol.VLESS
        assertFalse(search.isFavoritesOnly)
        search.protocol = null
        assertTrue(search.isFavoritesOnly)

        search.reachable = true
        assertFalse(search.isFavoritesOnly)
        search.reachable = false
        assertTrue(search.isFavoritesOnly)

        search.toggleFavoritesFilter()
        assertFalse(search.favorites)
        assertFalse(search.filtering)
        assertFalse(search.isFavoritesOnly)
    }

    @Test
    fun matchingProfilesFiltersFavoritesWithoutDuplication() {
        val profiles = listOf(fav, regular)

        val onlyFavs = profiles.matchingProfiles(names, "", null, favorites = true, reachable = false)
        assertEquals(mapOf("g1" to listOf(fav)), onlyFavs)

        val noneFavs = listOf(regular).matchingProfiles(names, "", null, favorites = true, reachable = false)
        assertTrue(noneFavs.isEmpty())

        val all = profiles.matchingProfiles(names, "", null, favorites = false, reachable = false)
        assertEquals(listOf(fav, regular), all.values.flatten())
    }

    @Test
    fun emptyStateDistinguishesNoFavoritesFromNoMatches() {
        val noFavoritesList = listOf(regular)
        val withFavoritesList = listOf(fav, regular)

        val pureFavSearch = ProfileSearch(favorites = true)
        assertEquals(
            SearchEmptyState.NONE,
            resolveSearchEmptyState(pureFavSearch, noFavoritesList, empty = false),
        )
        assertEquals(
            SearchEmptyState.NO_FAVORITES,
            resolveSearchEmptyState(pureFavSearch, noFavoritesList, empty = true),
        )
        assertEquals(
            SearchEmptyState.NO_FAVORITES,
            resolveSearchEmptyState(ProfileSearch(query = "   ", favorites = true), noFavoritesList, empty = true),
        )
        assertEquals(
            SearchEmptyState.NO_MATCHES,
            resolveSearchEmptyState(pureFavSearch, withFavoritesList, empty = true),
        )
        assertEquals(
            SearchEmptyState.NO_MATCHES,
            resolveSearchEmptyState(ProfileSearch(query = "oslo", favorites = true), noFavoritesList, empty = true),
        )
        assertEquals(
            SearchEmptyState.NO_MATCHES,
            resolveSearchEmptyState(
                ProfileSearch(protocol = ProfileProtocol.VLESS, favorites = true),
                noFavoritesList,
                empty = true,
            ),
        )
        assertEquals(
            SearchEmptyState.NO_MATCHES,
            resolveSearchEmptyState(
                ProfileSearch(favorites = true, reachable = true),
                noFavoritesList,
                empty = true,
            ),
        )
        assertEquals(
            SearchEmptyState.NO_MATCHES,
            resolveSearchEmptyState(ProfileSearch(query = "missing"), withFavoritesList, empty = true),
        )
        assertEquals(
            SearchEmptyState.NONE,
            resolveSearchEmptyState(ProfileSearch(), emptyList(), empty = true),
        )
    }

    @Test
    fun clearFiltersResetsFavoritesOnlyState() {
        val search = ProfileSearch(query = "Европа", protocol = ProfileProtocol.VLESS, favorites = true, reachable = true)
        search.clearFilters()
        assertFalse(search.favorites)
        assertFalse(search.reachable)
        assertEquals(null, search.protocol)
        assertEquals("Европа", search.query)
        assertTrue(search.filtering)
        assertFalse(search.isFavoritesOnly)
    }
}
