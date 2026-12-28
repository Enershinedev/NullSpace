package com.mirage.vpn.ui

import com.mirage.vpn.data.*
import com.mirage.vpn.parser.*
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class RefreshPerformanceTest {
    @Test fun labelReuseDependsOnLiveIdentityAndLocaleAndNeverCachesErrors() {
        val labels = SplitLabelCache()
        var calls = 0
        fun get(uid: Int = 1, activity: String? = "A", version: Long = 1, time: Long = 1, lang: String = "ru") =
            labels.label("pkg", uid, activity, version, time, lang) { "name" + ++calls }
        assertEquals(get(), get())
        get(uid = 2)
        get(activity = null)
        get(version = 2)
        get(time = 2)
        get(lang = "en")
        assertEquals(6, calls)
        assertNotEquals(get(time = 0), get(time = 0))
        assertEquals("fallback", labels.label("fallback", 1, null, 2, 1, "ru") { error("missing") })
        assertEquals("ok", labels.label("fallback", 1, null, 2, 1, "ru") { "ok" })
    }

    @Test fun persistedIdsKeepThePreviousLowercaseHexEncoding() {
        fun legacy(input: String) = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
        repeat(64) {
            val seed = "hy2://demo@node$it.example.org:443"
            assertEquals(legacy("$seed#$it"), ShareLinkParsers.stableId(seed, it))
            val key = ShareLinkParsers.canonicalDedupKey("$seed#Label", "")
            assertEquals(legacy(seed), key)
            assertEquals(legacy("group|$key|$it"), ShareLinkParsers.scopedProfileId("group", key, it))
        }
    }

    @Test fun oneBadProfileStillRejectsEntireRefresh() {
        val profiles = SubscriptionParser.parse("hy2://demo@example.org:443")
        val fetched = FetchedSubscription("", SubscriptionInfo(url = "https://example.org/a"))
        val state = SubscriptionManager.upsertUrlSubscription(
            LibraryState(emptyList(), emptyList(), null), fetched, profiles,
        ).first
        assertNull(SubscriptionManager.refreshExisting(state, state.subscriptions.single(), fetched,
            profiles + profiles.single().copy(configJson = "{}")))
    }
}
