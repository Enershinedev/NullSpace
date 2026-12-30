package com.mirage.vpn.data

import com.mirage.vpn.core.ProfileConfigException
import com.mirage.vpn.parser.DeepLinkParser
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.ShareLinkParsers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException

/**
 * Regressions for Block 4 (Security, Storage Durability & R8 Classification):
 * - BUILD-01: R8-safe throwable classification by real exception types (not obfuscated simpleName).
 * - SEC-01: Deep link confirmation preview never exposes credentials/tokens/base64 payloads.
 * - SEC-03: AndroidManifest wires data_extraction_rules.xml excluding cloud-backup & device-transfer.
 * - SEC-04: safeUiErrorMessage blocks raw JSONException/secret leaks into UI Snackbars.
 * - SEC-06: Subscription refresh preserves favorites/customName/selection on credential rotation
 *   via unique endpoint fallback and stays within updated group before jumping to another group.
 */
class SecurityAndStorageRegressionTest {

    @Test
    fun build01_classifyFailureCodeUsesRealTypesIndependentOfClassName() {
        assertEquals("CONFIG_INVALID", LogSanitizer.classifyFailureCode(ProfileConfigException("bad")))
        assertEquals("CONFIG_INVALID", LogSanitizer.classifyFailureCode(JSONException("Value {\"uuid\":\"secret\"}")))
        assertEquals("TIMEOUT", LogSanitizer.classifyFailureCode(SocketTimeoutException("read")))
        assertEquals("TIMEOUT", LogSanitizer.classifyFailureCode(TimeoutException("op")))

        val coroTimeout = runCatching {
            runBlocking { withTimeout(1L) { kotlinx.coroutines.delay(500L) } }
        }.exceptionOrNull()
        assertTrue(coroTimeout is TimeoutCancellationException)
        assertEquals("TIMEOUT", LogSanitizer.classifyFailureCode(coroTimeout))
    }

    @Test
    fun sec04_safeUiErrorMessageNeverExposesJsonOrSecrets() {
        val jsonErr = JSONException("Unterminated object at character 12 of {\"password\":\"super-secret-pass\"}")
        val msg = LogSanitizer.safeUiErrorMessage(jsonErr, "Ошибка")
        assertEquals("Ошибка формата данных", msg)
        assertFalse(msg.contains("super-secret-pass"))

        val uriErr = IllegalStateException("Failed for vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443?pbk=secret")
        assertEquals("Сбой операции", LogSanitizer.safeUiErrorMessage(uriErr, "Сбой операции"))

        val cleanUserErr = IllegalArgumentException("Сервер уже удалён")
        assertEquals("Сервер уже удалён", LogSanitizer.safeUiErrorMessage(cleanUserErr, "Ошибка"))
    }

    @Test
    fun sec01_deepLinkConfirmationPreviewNeverLeaksCredentialsOrBase64() {
        val vlessSecret = "11111111-2222-3333-4444-555555555555"
        val vless = DeepLinkParser.parseForConfirmation(
            "vless://$vlessSecret@vpn.example.com:443?security=reality&pbk=SUPERSECRETKEY#Node",
        )
        assertNotNull(vless)
        assertEquals("vless", vless!!.scheme)
        assertTrue(vless.targetSummary.contains("vpn.example.com"))
        assertFalse(vless.targetSummary.contains(vlessSecret))
        assertFalse(vless.targetSummary.contains("SUPERSECRETKEY"))

        val subToken = "top-secret-token-999"
        val sub = DeepLinkParser.parseForConfirmation(
            "nullspace://import?url=https%3A%2F%2Fsub.example.org%2Fapi%2F$subToken%3Fkey%3D123",
        )
        assertNotNull(sub)
        assertTrue(sub!!.targetSummary.contains("https://sub.example.org"))
        assertFalse(sub.targetSummary.contains(subToken))

        val vmessSecret = "eyJ2IjoiMiIsInBzIjoiVGVzdCIsImFkZCI6IjEuMi4zLjQiLCJwb3J0IjoiNDQzIiwiaWQiOiJzZWNyZXQtdXVpZCJ9"
        val vmess = DeepLinkParser.parseForConfirmation("vmess://$vmessSecret")
        assertNotNull(vmess)
        assertEquals("Профиль VMESS", vmess!!.targetSummary)
        assertFalse(vmess.targetSummary.contains(vmessSecret))
    }

    @Test
    fun sec03_manifestWiresDataExtractionRulesExcludingAllDomains() {
        val root = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val manifest = File(root, "AndroidManifest.xml").readText()
        assertTrue(manifest.contains("""android:allowBackup="false""""))
        assertTrue(manifest.contains("""android:dataExtractionRules="@xml/data_extraction_rules""""))

        val rulesFile = File(root, "res/xml/data_extraction_rules.xml")
        assertTrue("data_extraction_rules.xml must exist", rulesFile.isFile)
        val rulesXml = rulesFile.readText()
        assertTrue(rulesXml.contains("<cloud-backup>"))
        assertTrue(rulesXml.contains("<device-transfer>"))
        assertTrue(rulesXml.contains("""<exclude domain="file" path="." />"""))
        assertTrue(rulesXml.contains("""<exclude domain="sharedpref" path="." />"""))
    }

    @Test
    fun sec06_subscriptionRefreshPreservesUserMetadataOnCredentialRotationAndStaysInGroup() {
        val sub1Url = "https://one.example/sub"
        val sub2Url = "https://two.example/sub"
        val p1 = ShareLinkParsers.parseUri("vless://11111111-1111-1111-1111-111111111111@node1.example:443?security=tls#S1", 0)!!
        val p2 = ShareLinkParsers.parseUri("vless://22222222-2222-2222-2222-222222222222@node2.example:443?security=tls#S2", 0)!!

        var state = LibraryState(emptyList(), emptyList(), null)
        state = SubscriptionManager.upsertUrlSubscription(state, FetchedSubscription("", SubscriptionInfo(url = sub1Url)), listOf(p1)).first
        state = SubscriptionManager.upsertUrlSubscription(state, FetchedSubscription("", SubscriptionInfo(url = sub2Url)), listOf(p2)).first

        val sub2Id = state.subscriptions.last().id
        val s2Profile = state.profiles.first { it.subscriptionId == sub2Id }
        state = state.copy(selectedProfileId = s2Profile.id)
        state = SubscriptionManager.toggleProfileFavorite(state, s2Profile.id)
        state = SubscriptionManager.renameProfile(state, s2Profile.id, "My Fast Node")

        // Rotate UUID on the same unique endpoint (protocol, address, port).
        val p2Rotated = ShareLinkParsers.parseUri("vless://99999999-9999-9999-9999-999999999999@node2.example:443?security=tls#S2-New", 0)!!
        val refreshed = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("", SubscriptionInfo(url = sub2Url)),
            listOf(p2Rotated),
        ).first

        val updatedNode = refreshed.profiles.first { it.subscriptionId == sub2Id }
        assertTrue("Favorite must survive credential rotation on unique endpoint", updatedNode.isFavorite)
        assertEquals("Custom name must survive credential rotation", "My Fast Node", updatedNode.name)
        assertTrue(updatedNode.customName)
        assertEquals("Selected profile must stay on rotated node", updatedNode.id, refreshed.selectedProfileId)

        // When the selected node is completely removed and replaced by a new host in the subscription,
        // 1.2.0 contract clears selection instead of silently switching to an unrelated host.
        val p2Replaced = ShareLinkParsers.parseUri("vless://aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa@node3.example:443?security=tls#S2-BrandNew", 0)!!
        val replaced = SubscriptionManager.upsertUrlSubscription(
            refreshed,
            FetchedSubscription("", SubscriptionInfo(url = sub2Url)),
            listOf(p2Replaced),
        ).first
        val newSub2Node = replaced.profiles.first { it.subscriptionId == sub2Id }
        assertNull("Removed selected host must not silently pick another node", replaced.selectedProfileId)
        assertFalse(newSub2Node.isFavorite)
        assertNull(newSub2Node.pingMeasurement)
    }
}
