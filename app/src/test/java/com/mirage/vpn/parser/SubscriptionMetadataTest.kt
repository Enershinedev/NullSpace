package com.mirage.vpn.parser

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class SubscriptionMetadataTest {
    private val url = "https://example.org/sub"
    private fun parse(vararg headers: Pair<String, String>) = SubscriptionMetadata.parse(url, mapOf(*headers), 42)
    private fun encode(value: String) = Base64.getEncoder().encodeToString(value.toByteArray())

    @Test fun usageIsCaseInsensitiveAndZeroIsDifferentFromMissing() {
        val info = parse("SuBsCrIpTiOn-UsErInFo" to "UPLOAD=0; download = 3221225472;total=107374182400;expire=1893456000")
        assertEquals(0L, info.uploadBytes)
        assertEquals(3221225472L, info.downloadBytes)
        assertEquals(107374182400L, info.totalBytes)
        assertEquals(1893456000L, info.expireEpochSec)
        assertNull(parse().downloadBytes)
        assertNull(parse("subscription-userinfo" to "download=0").uploadBytes)
    }

    @Test fun invalidFieldsNeverInvalidateValidSiblings() {
        for (bad in listOf("-1", "1.5", "+3", "x", "9223372036854775808", "", "9".repeat(900))) {
            val info = parse("subscription-userinfo" to "download=2;upload=$bad;expire=$bad;total=$bad")
            assertEquals(2L, info.downloadBytes)
            assertNull(info.uploadBytes)
            assertEquals(0L, info.totalBytes)
            assertEquals(0L, info.expireEpochSec)
        }
        assertEquals(0L, parse("subscription-userinfo" to "expire=1893456000000").expireEpochSec)
        assertEquals(0, parse("Profile-Update-Interval" to "9999999999999").updateIntervalHours)
    }

    @Test fun plainTextAndPrefixesAreNotInterchangeable() {
        for (value in listOf("News", "Test", "Привет + 10% & 🛰️", "Plus+Plan", "100%20OK", "<b>буквы</b>")) {
            assertEquals(value, parse("ANNOUNCE" to value).provider.announcement)
        }
        assertEquals("A+B C", parse("profile-title" to "A+B%20C").title)
        val message = "Новости 🔔\r\n\r\nВторая строка + %20"
        val encoded = encode(message)
        for (value in listOf(message, "BASE64:$encoded", encoded, encoded.trimEnd('=').replace('+', '-').replace('/', '_'))) {
            assertEquals(message.replace("\r\n", "\n"), parse("Announce" to value).provider.announcement)
        }
        assertEquals("Hello", parse("announce" to "SGVsbG8=").provider.announcement)
    }

    @Test fun boundAndSanitizeUntrustedText() {
        for (bad in listOf("base64:/w==", "base64:????", "x".repeat(4097), "a".repeat(20000), "base64:" + encode("Я".repeat(4097)))) {
            assertEquals("", parse("announce" to bad).provider.announcement)
        }
        assertEquals("abc", parse("announce" to "ab\u202Ec\u0000").provider.announcement)
        assertTrue(parse("profile-title" to "n".repeat(257)).title.isEmpty())
    }

    @Test fun filenameIsOnlyAFallbackAndUtf8TakesPriority() {
        val field = "Content-Disposition" to "attachment; filename=\"fallback\"; filename*=UTF-8''%D0%9C%D0%B8%D1%80"
        assertEquals("Мир", parse(field).title)
        assertEquals("Сеть", parse(field, "Profile-Title" to "base64:" + encode("Сеть")).title)
        assertEquals("Файл + 2", parse("content-disposition" to "attachment; filename=\"Файл + 2\"").title)
    }

    @Test fun validateLinksWithoutOpeningThem() {
        val details = parse("Announce-Url" to "https://example.org/news", "SUPPORT-URL" to "HTTPS://example.org/help",
            "Profile-Web-Page-Url" to "https://example.org:8443/path?q=a%20b").provider
        assertEquals("https://example.org/news", details.announcementUrl)
        assertEquals("https://example.org/help", details.supportUrl)
        assertEquals("https://example.org:8443/path?q=a%20b", details.webPageUrl)
        for (uri in listOf("javascript:alert(1)", "file:///test", "content://example.org", "intent://x", "data:text/html,z",
            "tg://test", "http://example.org", "https:///x", "https://user@example.org", "https://evil\\@example.org",
            "https://example.org:99999/", "https://example.org/\n", "https://example.org/" + "a".repeat(2048))) {
            assertNull(uri, SubscriptionMetadata.safeLink(uri))
        }
    }

    @Test fun commentsInPlainOrEncodedBodyRespectHttpPrecedenceAndStayOutOfServers() {
        val content = "#profile-title: Body\n// announce: Сеть\n#profile-update-interval: 12\nhy2://demo@example.org:443"
        for (body in listOf(content, encode(content))) {
            var requests = 0
            val result = SubscriptionFetcher.fetchAndParse(url, fetcher = { _, _ ->
                requests++
                FetchedSubscription(body, parse("Profile-Title" to "HTTP"))
            })
            assertEquals(1, requests)
            assertEquals(1, result.profiles.size)
            assertEquals("HTTP", result.fetched.info.title)
            assertEquals("Сеть", result.fetched.info.provider.announcement)
            assertEquals(12, result.fetched.info.updateIntervalHours)
        }
        assertTrue(SubscriptionMetadata.comments(List(10) { "#" } + "#announce: late").isEmpty())
    }
}
