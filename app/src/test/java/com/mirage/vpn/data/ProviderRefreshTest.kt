package com.mirage.vpn.data

import com.mirage.vpn.parser.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProviderRefreshTest {
    @get:Rule val temp = TemporaryFolder()
    private val url = "https://example.org/a"
    private val body = "hy2://demo@example.org:443#First"
    private val profiles = SubscriptionParser.parse(body)
    private val first = FetchedSubscription(body, SubscriptionMetadata.parse(url, mapOf(
        "profile-title" to "Север", "announce" to "Новости 🛰", "announce-url" to "https://example.org/news",
        "support-url" to "https://example.org/help", "profile-web-page-url" to "https://example.org/home",
        "subscription-userinfo" to "upload=0;download=100;total=500;expire=100",
    ), 10L))

    private fun initial(): LibraryState = SubscriptionManager.upsertUrlSubscription(
        LibraryState(emptyList(), emptyList(), null), first, profiles,
    ).first

    @Test fun diskAndBackupKeepGroupsSeparateUntilDeletion() {
        val dir = temp.newFolder()
        val nb = temp.newFolder()
        val second = first.copy(info = first.info.copy(url = "https://example.org/b", provider = ProviderDetails("Юг")))
        val state = SubscriptionManager.upsertUrlSubscription(initial(), second, profiles).first
        LibraryFileStore(RealLibraryFileOps).editLibrary(dir, nb) { state }
        val (groups, rows, settings) = LibraryFileStore(RealLibraryFileOps).readLibrary(dir, nb)
        assertEquals(state.subscriptions, groups)
        assertEquals(first.info.provider, groups.first().provider)
        assertEquals("Юг", groups.last().provider.announcement)
        assertEquals(0L, groups.first().uploadBytes)
        assertEquals(2, rows.map { it.id }.distinct().size)
        val export = BackupManager.exportToJson(settings, groups, rows)
        assertEquals(groups, BackupManager.parseBackupJson(export).getOrThrow().subscriptions)
        val remaining = SubscriptionManager.deleteSubscription(state, groups.first().id)
        assertEquals(groups.last(), remaining.subscriptions.single())
        assertEquals(groups.last().id, remaining.profiles.single().subscriptionId)
    }

    @Test fun missingOldCountersAndUnsafeBackupFieldsStayUnknown() {
        val json = JSONArray("""[{"id":"old","url":"https://example.org/a","name":"Моя",
            "uploadBytes":0,"downloadBytes":7,"customName":true,"supportUrl":"intent://test"}]""")
        val group = LibraryJsonCodec.parseSubscriptions(json, fromBackup = true).single()
        assertNull(group.uploadBytes)
        assertEquals(7L, group.downloadBytes)
        assertEquals(ProviderDetails(), group.provider)
        assertTrue(group.customName)
        assertEquals(group, LibraryJsonCodec.parseSubscriptions(LibraryJsonCodec.serializeSubscriptions(listOf(group))).single())
    }

    @Test fun tunnelRefreshPreservesSelectionNamesAndMeasurementsAndClearsWithdrawnFields() = runBlocking {
        val start = initial()
        val group = start.subscriptions.single()
        val profile = start.profiles.single().copy(isFavorite = true, latencyMs = 50, pingStatus = PingStatus.REACHABLE,
            pingMeasurement = PingMeasurement(1234, PingNetworkType.WIFI))
        var state = SubscriptionManager.renameSubscription(
            start.copy(profiles = listOf(profile), selectedProfileId = profile.id),
            group.id,
            "Моя",
        )
        val auth = SocksCredentials(12345, "demo", "test")
        val vpn = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, servicePid = 7, socksPort = auth.port)
        suspend fun refresh(get: () -> FetchedSubscription) {
            SubscriptionRefreshCoordinator.run(state.subscriptions.single(), 0, {
                SubscriptionRoute().fetch(vpn, 7, auth, false, { error("direct") }, {
                    FetchedSubscriptionProfiles(get(), profiles, "test")
                })
            }, { 0 }, { canCommit, transform ->
                assertTrue(canCommit())
                val previous = state
                state = transform(state)
                LibraryEdit(previous, state)
            })
        }
        val before = state
        assertTrue(runCatching { refresh { throw java.io.IOException() } }.isFailure)
        assertSame(before, state)
        refresh { first.copy(info = first.info.copy(title = "Другое", expireEpochSec = 2000000000,
            totalBytes = 999, provider = ProviderDetails("Изменения"))) }
        val renewed = state.subscriptions.single()
        assertEquals("Моя", renewed.name)
        assertEquals("Изменения", renewed.provider.announcement)
        assertEquals(2000000000L, renewed.expireEpochSec)
        assertEquals(999L, renewed.totalBytes)
        refresh { FetchedSubscription(body, SubscriptionInfo(url)) }
        val cleared = state.subscriptions.single()
        assertEquals(ProviderDetails(), cleared.provider)
        assertNull(cleared.downloadBytes)
        assertEquals(0L, cleared.expireEpochSec)
        assertEquals("Моя", cleared.name)
        assertEquals(profile, state.profiles.single())
        assertEquals(profile.id, state.selectedProfileId)
    }
}
