package com.mirage.vpn.ui

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.BatchImportResult
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.SubscriptionBatchImporter
import com.mirage.vpn.data.SubscriptionInfo
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.parser.BatchImportParser
import com.mirage.vpn.parser.BatchImportSummary
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.FetchedSubscriptionProfiles
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.parser.SubscriptionFetcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64

class Ux10cBatchImportTest {

    private val validVless1 =
        "vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls&sni=node1.example#Node1"
    private val validVless2 =
        "vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls&sni=node2.example#Node2"

    @Test
    fun parserCollectsFailedLinesSkipsCommentsAndDoesNotLeakSecrets() {
        val badLine = "vless://secret-bad-token@198.51.100.99:70000#Broken"
        val unsupportedLine = "wg://private-wg-secret@198.51.100.50:51820#WireGuard"
        val raw = """
            # комментарий 1
            // комментарий 2
            $validVless1
            $badLine
            $unsupportedLine
        """.trimIndent()

        val parsed = BatchImportParser.parse(raw)
        assertEquals(1, parsed.manualProfiles.size)
        assertEquals(1, parsed.invalidLines)
        assertEquals(1, parsed.unsupportedLines)
        assertEquals(listOf(badLine, unsupportedLine), parsed.failedLines)

        val reason = parsed.firstError.orEmpty()
        assertFalse(reason.contains("secret-bad-token"))
        assertFalse(reason.contains("private-wg-secret"))
        assertFalse(reason.contains("198.51.100"))

        val summary = BatchImportSummary.format(
            addedManual = 1,
            unsupportedCount = parsed.unsupportedLines,
            invalidCount = parsed.invalidLines,
            reason = parsed.firstError,
        )
        assertFalse(summary.contains("secret-bad-token"))
        assertFalse(summary.contains("private-wg-secret"))
        assertFalse(summary.contains("198.51.100"))
    }

    @Test
    fun parserPreservesWholeBrokenJsonAndBase64Blocks() {
        val brokenJson = """{"server":"198.51.100.42:443","auth":"top-secret-hy2"}"""
        val jsonParsed = BatchImportParser.parse(brokenJson)
        assertEquals(0, jsonParsed.manualProfiles.size)
        assertEquals(listOf(brokenJson), jsonParsed.failedLines)
        assertFalse(jsonParsed.firstError.orEmpty().contains("top-secret-hy2"))

        val brokenPayload = "vless://base64-secret-token@198.51.100.77:70000#BadInB64"
        val encodedBroken = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(brokenPayload.toByteArray(StandardCharsets.UTF_8))
        val b64Parsed = BatchImportParser.parse(encodedBroken)
        assertEquals(0, b64Parsed.manualProfiles.size)
        assertEquals(listOf(encodedBroken), b64Parsed.failedLines)
        assertFalse(b64Parsed.firstError.orEmpty().contains("base64-secret-token"))

        // Nested base64 line inside mixed batch: 0 recognized inside -> keeps original base64 line.
        val mixedWithBrokenB64 = "$validVless1\n$encodedBroken"
        val mixedParsed = BatchImportParser.parse(mixedWithBrokenB64)
        assertEquals(1, mixedParsed.manualProfiles.size)
        assertEquals(listOf(encodedBroken), mixedParsed.failedLines)
    }

    @Test
    fun importerTracksFailedUrlsOnlyAndHandlesAbortedByResetAndDuplicates() = runBlocking {
        val okUrl = "https://ok.example/secret-token-ok"
        val emptyUrl = "https://empty.example/secret-token-empty"
        val failUrl = "https://fail.example/secret-token-fail"
        val badLine = "not_a_valid_key_secret"

        val parsedSubProfile = ShareLinkParsers.parseUri(validVless2, 0)!!
            .let { it.copy(dedupKey = ShareLinkParsers.canonicalDedupKey(it.rawUri, it.configJson)) }
        val existingManual = ShareLinkParsers.parseUri(validVless1, 0)!!
            .let { it.copy(dedupKey = ShareLinkParsers.canonicalDedupKey(it.rawUri, it.configJson)) }

        var state = SubscriptionManager.addManualKeys(
            LibraryState(emptyList(), emptyList(), null),
            listOf(existingManual),
        ).first

        val raw = listOf(okUrl, emptyUrl, failUrl, validVless1, badLine).joinToString("\n")
        val result = SubscriptionBatchImporter.run(
            rawInput = raw,
            readSettings = { AppSettings() },
            readSubscriptions = { state.subscriptions },
            fetchUrl = { url ->
                when (url) {
                    okUrl -> FetchedSubscriptionProfiles(
                        FetchedSubscription("", SubscriptionInfo(url = url, title = "OK", lastUpdatedMs = 1L)),
                        listOf(parsedSubProfile),
                        SubscriptionFetcher.DEFAULT_USER_AGENT,
                    )
                    emptyUrl -> FetchedSubscriptionProfiles(
                        FetchedSubscription("", SubscriptionInfo(url = url, title = "Empty", lastUpdatedMs = 1L)),
                        emptyList(),
                        SubscriptionFetcher.DEFAULT_USER_AGENT,
                    )
                    else -> throw IOException("network fail for $failUrl")
                }
            },
            editLibrary = { _, transform -> state = transform(state) },
        )

        assertTrue(result.recognized)
        assertEquals(1, result.addedSubs)
        assertEquals(0, result.addedManual)
        assertEquals(1, result.skippedManual)
        assertEquals(2, result.failedUrls)
        assertEquals(1, result.invalidCount)
        assertEquals(listOf(badLine, emptyUrl, failUrl), result.failedLines)
        assertFalse(result.summary.contains("secret-token"))
        assertFalse(result.summary.contains(badLine))

        // Retry with fixed key (and accidentally re-including already existing manual key) must not duplicate.
        val fixedKey = "vless://33333333-3333-3333-3333-333333333333@198.51.100.3:443?security=tls#Fixed"
        val retryResult = SubscriptionBatchImporter.run(
            rawInput = "$validVless1\n$fixedKey",
            readSettings = { AppSettings() },
            readSubscriptions = { state.subscriptions },
            fetchUrl = { error("no urls expected") },
            editLibrary = { _, transform -> state = transform(state) },
        )
        assertEquals(1, retryResult.addedManual)
        assertEquals(1, retryResult.skippedManual)
        assertTrue(retryResult.failedLines.isEmpty())
        assertEquals(2, state.profiles.count { it.subscriptionId != null && state.subscriptions.first { g -> g.id == it.subscriptionId }.isManual })

        // abortedByReset keeps all non-empty input lines for user retry.
        var generation = 1L
        val resetRaw = "$okUrl\n$fixedKey\n"
        val resetResult = SubscriptionBatchImporter.run(
            rawInput = resetRaw,
            readSettings = { AppSettings(adaptiveResetGeneration = generation) },
            readSubscriptions = { state.subscriptions },
            fetchUrl = { url ->
                generation = 2L
                FetchedSubscriptionProfiles(
                    FetchedSubscription("", SubscriptionInfo(url = url, title = "OK", lastUpdatedMs = 2L)),
                    listOf(parsedSubProfile),
                    SubscriptionFetcher.DEFAULT_USER_AGENT,
                )
            },
            editLibrary = { _, transform -> state = transform(state) },
        )
        assertTrue(resetResult.abortedByReset)
        assertEquals(listOf(okUrl, fixedKey), resetResult.failedLines)
    }

    @Test
    fun buildManualImportOutcomeCoversFullPartialDuplicateAndErrorCases() {
        val fullSuccess = buildManualImportOutcome(
            rawInput = validVless1,
            result = BatchImportResult(
                recognized = true,
                addedManual = 1,
                summary = "ключей +1",
                failedLines = emptyList(),
            ),
        )
        assertTrue(fullSuccess.closeDialog)
        assertEquals("", fullSuccess.remainingInput)
        assertNull(fullSuccess.feedbackMessage)
        assertFalse(fullSuccess.isError)

        val partial = buildManualImportOutcome(
            rawInput = "$validVless1\nhttps://bad.example/secret-url\nbad-key-secret",
            result = BatchImportResult(
                recognized = true,
                addedManual = 1,
                invalidCount = 1,
                failedUrls = 1,
                summary = "ключей +1 • ошибок: 2",
                failedLines = listOf("bad-key-secret", "https://bad.example/secret-url"),
            ),
        )
        assertFalse(partial.closeDialog)
        assertFalse(partial.isError)
        assertEquals("bad-key-secret\nhttps://bad.example/secret-url", partial.remainingInput)
        assertTrue(partial.feedbackMessage.orEmpty().contains("Добавлено: 1"))
        assertFalse(partial.feedbackMessage.orEmpty().contains("secret-url"))
        assertFalse(partial.feedbackMessage.orEmpty().contains("bad-key-secret"))

        val unrecognized = buildManualImportOutcome(
            rawInput = "bad-secret-line",
            result = BatchImportResult(
                recognized = false,
                invalidCount = 1,
                summary = "ошибок: 1",
                failedLines = listOf("bad-secret-line"),
            ),
        )
        assertFalse(unrecognized.closeDialog)
        assertTrue(unrecognized.isError)
        assertEquals("bad-secret-line", unrecognized.remainingInput)
        assertFalse(unrecognized.feedbackMessage.orEmpty().contains("bad-secret-line"))

        val onlyFailureUrl = buildManualImportOutcome(
            rawInput = "https://bad.example/token-123",
            result = BatchImportResult(
                recognized = true,
                failedUrls = 1,
                summary = "ошибок: 1",
                failedLines = listOf("https://bad.example/token-123"),
            ),
        )
        assertFalse(onlyFailureUrl.closeDialog)
        assertTrue(onlyFailureUrl.isError)
        assertEquals("https://bad.example/token-123", onlyFailureUrl.remainingInput)
        assertFalse(onlyFailureUrl.feedbackMessage.orEmpty().contains("token-123"))

        val dupAndBroken = buildManualImportOutcome(
            rawInput = "$validVless1\nbad-key-2",
            result = BatchImportResult(
                recognized = true,
                skippedManual = 1,
                invalidCount = 1,
                summary = "пропущено дублей: 1 • ошибок: 1",
                failedLines = listOf("bad-key-2"),
            ),
        )
        assertFalse(dupAndBroken.closeDialog)
        assertTrue(dupAndBroken.isError)
        assertEquals("bad-key-2", dupAndBroken.remainingInput)
    }
}
