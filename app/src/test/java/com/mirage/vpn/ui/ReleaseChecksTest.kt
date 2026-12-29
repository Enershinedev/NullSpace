package com.mirage.vpn.ui

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReleaseChecksTest {
    private val now = 100_000_000L
    private fun fixture(tag: String = "v1.10.0"): JSONObject {
        val repo = "Enershinedev/NullSpace"
        val apk = JSONObject().put("name", "NullSpace-arm64.apk").put("state", "uploaded")
            .put("browser_download_url", "https://github.com/$repo/releases/download/$tag/NullSpace-arm64.apk")
            .put("size", 123).put("digest", "sha256:" + "a".repeat(64))
        return JSONObject().put("tag_name", tag).put("prerelease", false).put("draft", false)
            .put("url", "https://api.github.com/repos/$repo/releases/123").put("id", 123)
            .put("assets", JSONArray().put(apk)).put("body", "Fix\n" + "z".repeat(500))
    }

    private fun accepted(json: JSONObject = fixture()) =
        ReleaseCache().accept(ReleaseReply(200, json.toString(), "etag"), now)

    @Test fun cancellationClosesBlockedTransportBeforeReadCompletes() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val closed = java.util.concurrent.CountDownLatch(1)
        val job = launch(Dispatchers.IO) {
            withReleaseTransport { handle ->
                handle.register { closed.countDown() }
                started.complete(Unit)
                closed.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        withTimeout(5_000) { started.await() }
        job.cancel()
        assertTrue(closed.await(2, java.util.concurrent.TimeUnit.SECONDS))
        job.join()
    }

    @Test fun failureMessagesDistinguishTransportAndMetadataWithoutEchoingNetworkDetails() {
        val failures = listOf(java.net.UnknownHostException("private"), java.net.SocketTimeoutException("private"),
            javax.net.ssl.SSLException("private"), java.net.ConnectException("private"))
        val reasons = failures.map { ReleaseReply.failed(it).problem() } +
            listOf(200, 304, 302, 403, 503).map { ReleaseReply(it).problem() }
        assertEquals(9, reasons.distinct().size)
        assertTrue(reasons.none { "private" in it })
    }

    @Test fun bothRoutesUseOnlyStaticHeadersAndASafeValidator() {
        val headers = releaseHeaders(null)
        assertEquals(setOf("Accept", "User-Agent"), headers.keys)
        assertEquals(headers, releaseHeaders("etag\r\nExtra: invalid"))
        assertEquals(headers, releaseHeaders("x".repeat(161)))
        assertEquals("W/\"sample\"", releaseHeaders("W/\"sample\"")["If-None-Match"])
    }

    @Test fun comparesStableNumericTagsAndLimitsNotes() {
        val release = accepted().release!!
        assertTrue(release.newerThan("1.9.9"))
        assertFalse(release.newerThan("1.10.0"))
        assertFalse(release.newerThan("2.0.0"))
        assertEquals(240, release.notes.length)
        assertFalse(release.notes.contains('\n'))
        for (tag in listOf("v1.2.0-beta", "v2.0.0-rc.2", "nightly", "v01.0.0", "latest")) {
            assertNull(accepted(fixture(tag)).release)
        }
    }

    @Test fun rejectsDraftsPreviewsForeignOriginsAndUnexpectedAssets() {
        for (flag in listOf("draft", "prerelease")) assertNull(accepted(fixture().put(flag, true)).release)
        assertNull(accepted(fixture().put("url", "https://example.org/releases/123")).release)
        for ((key, value) in listOf("name" to "other.apk", "state" to "open", "digest" to "bad",
            "browser_download_url" to "https://example.org/NullSpace-arm64.apk", "size" to 0)) {
            val json = fixture()
            json.getJSONArray("assets").getJSONObject(0).put(key, value)
            assertNull(accepted(json).release)
        }
    }

    @Test fun cacheRevalidatesWithoutOverwritingLastGoodVersionOnFailure() {
        val cache = accepted()
        assertFalse(cache.due(now + 61_000, manual = false))
        assertTrue(cache.due(now + 61_000, manual = true))
        assertTrue(cache.due(now + 86_400_000, manual = false))
        val next = now + 86_400_000
        assertEquals(0L, ReleaseCache().accept(ReleaseReply(304), next).checked)
        val same = cache.accept(ReleaseReply(304), next)
        assertEquals(next, same.checked)
        assertEquals(cache.release, same.release)
        for (code in listOf(0, 200, 302, 403, 404, 429, 503)) {
            val result = cache.accept(ReleaseReply(code, "broken"), next)
            assertEquals(now, result.checked)
            assertEquals(cache.release, result.release)
            assertFalse(result.due(next + 30_000, manual = true))
            assertEquals(code != 403 && code != 429, result.due(next + 61_000, manual = true))
            assertFalse(result.due(next + 61_000, manual = false))
            assertTrue(result.due(next + 3_600_000, manual = false))
        }
    }
}
