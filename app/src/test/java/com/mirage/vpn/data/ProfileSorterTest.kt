package com.mirage.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileSorterTest {

    private fun node(
        id: String,
        name: String,
        order: Int,
        status: PingStatus,
        latency: Long? = null,
    ) = VpnProfile(
        id = id,
        name = name,
        protocol = ProfileProtocol.VLESS,
        address = "1.1.1.1",
        port = 443,
        rawUri = "",
        configJson = "{}",
        latencyMs = latency,
        pingStatus = status,
        originalOrder = order,
    )

    @Test
    fun favoritesStayFirstWithinEachSubscriptionAndRespectEverySortMode() {
        val rows = listOf(
            node("a", "Zeta", 0, PingStatus.INCONCLUSIVE).copy(isFavorite = true),
            node("b", "Alpha", 1, PingStatus.REACHABLE, 10L),
            node("c", "Beta", 2, PingStatus.REACHABLE, 50L).copy(isFavorite = true),
            node("d", "Delta", 3, PingStatus.REACHABLE, 5L),
        )
        val expected = mapOf(
            ServerSortMode.DEFAULT to listOf("a", "c", "b", "d"),
            ServerSortMode.PING_ASC to listOf("c", "a", "d", "b"),
            ServerSortMode.AVAILABLE_FIRST to listOf("c", "a", "b", "d"),
            ServerSortMode.NAME_ASC to listOf("c", "a", "b", "d"),
        )
        for (mode in ServerSortMode.entries) {
            val ordered = ProfileSorter.sort(rows, mode)
            assertEquals(expected.getValue(mode), ordered.map { it.id })
            assertEquals(ordered.take(2), ProfileSorter.sort(rows.filter { it.isFavorite }, mode))
        }
        val unstarred = rows.map { it.copy(isFavorite = false) }
        assertEquals(unstarred, ProfileSorter.sort(unstarred, ServerSortMode.DEFAULT))
    }

    @Test
    fun sortModes_orderCorrectly() {
        val list = listOf(
            node("a", "Zeta", 0, PingStatus.INCONCLUSIVE, null),
            node("b", "Alpha", 1, PingStatus.REACHABLE, 250L),
            node("c", "Gamma", 2, PingStatus.UNTESTED, null),
            node("d", "Beta", 3, PingStatus.REACHABLE, 90L),
        )

        assertEquals(listOf("a", "b", "c", "d"), ProfileSorter.sort(list, ServerSortMode.DEFAULT).map { it.id })
        assertEquals(listOf("d", "b", "c", "a"), ProfileSorter.sort(list, ServerSortMode.PING_ASC).map { it.id })
        assertEquals(listOf("b", "d", "c", "a"), ProfileSorter.sort(list, ServerSortMode.AVAILABLE_FIRST).map { it.id })
        assertEquals(listOf("b", "d", "c", "a"), ProfileSorter.sort(list, ServerSortMode.NAME_ASC).map { it.id })
    }
}
