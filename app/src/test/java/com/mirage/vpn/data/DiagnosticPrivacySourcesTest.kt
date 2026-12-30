package com.mirage.vpn.data

import com.mirage.vpn.NullSpaceApplication
import com.mirage.vpn.parser.SubscriptionFetcher
import com.mirage.vpn.ui.logDisplayLines
import com.mirage.vpn.ui.logExportText
import com.mirage.vpn.vpn.BootCompletedReceiver
import com.mirage.vpn.vpn.CandidateRejectionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class DiagnosticPrivacySourcesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun multiWordProfileAndProfileNameParamsNeverLeakToFormatDiskOrDisplay() {
        val word1 = "ОфисК9"
        val word2 = "ГлавныйМ4"
        val word3 = "東京Х2"
        val groupWord = "ГруппаР6"
        val syntheticProfile = "$word1 \"$word2\" $word3\n$groupWord"

        val entry = NullSpaceLogger.formatEntry(
            level = LogLevel.INFO,
            tag = "Boot",
            message = "Автозапуск VPN после загрузки системы",
            params = mapOf(
                "profile" to syntheticProfile,
                "profileName" to syntheticProfile,
                "newName" to syntheticProfile,
                "stage" to "BOOT_START",
            ),
            nowMs = 1_700_000_300_000L,
            threadName = "main",
        )

        val dir = tempFolder.newFolder("diag-sources-profile")
        val writer = RotatingFileLogWriter(dir = dir)
        writer.append(entry)

        val diskText = dir.resolve("nullspace.log").readText(Charsets.UTF_8)
        val readLines = writer.readRecentLines(maxLines = 50)
        val displayText = logDisplayLines(readLines).joinToString("\n")
        val exportText = logExportText(readLines)

        for (out in listOf(entry, diskText, displayText, exportText)) {
            for (fragment in listOf(word1, word2, word3, groupWord)) {
                assertFalse("Synthetic profile fragment leaked", out.contains(fragment))
            }
            assertTrue("Expected stage missing", out.contains("BOOT_START") || out.contains("Автозапуск VPN"))
        }
    }

    @Test
    fun bootCompletedReceiverNeverLogsProfileNameOrRawDispatchThrowable() {
        val word1 = "СекретБ1"
        val word2 = "ПрофильВ2"
        val groupWord = "ГруппаГ3"
        val authMarker = "Q7M4K9_V2P8X5"
        val syntheticName = "$word1 \"$word2\" 東京\n$groupWord"

        val profile = VpnProfile(
            id = "p-boot-1",
            name = syntheticName,
            protocol = ProfileProtocol.VLESS,
            address = "198.51.100.10",
            port = 443,
            rawUri = "vless://secret@host.example:443#$syntheticName",
            configJson = "{}",
        )
        val settings = AppSettings(autoConnectOnBoot = true, selectedProfileId = profile.id)
        val loggedEvents = mutableListOf<Pair<String, Map<String, Any?>>>()

        BootCompletedReceiver.handleBoot(
            readLibrary = { Triple(emptyList(), listOf(profile), settings) },
            hasVpnPermission = { true },
            dispatchStart = {
                VpnStartDispatchResult.Failed(
                    RuntimeException(
                        "outer $word1",
                        IOException("Authorization: Bearer\r\n\t$authMarker $word2"),
                    ),
                )
            },
            logInfo = { msg, params -> loggedEvents += msg to params },
            logWarn = { msg, params -> loggedEvents += msg to params },
            logError = { msg, params -> loggedEvents += msg to params },
        )

        assertEquals(2, loggedEvents.size)
        val startParams = loggedEvents[0].second
        assertFalse("profile key must not be passed to logger", "profile" in startParams)
        assertFalse("profileName key must not be passed to logger", "profileName" in startParams)
        assertEquals("BOOT_START", startParams["stage"])

        val errorParams = loggedEvents[1].second
        assertEquals("BOOT_DISPATCH", errorParams["stage"])
        assertEquals("IO_ERROR", errorParams["code"])

        val dir = tempFolder.newFolder("diag-boot-disk")
        val writer = RotatingFileLogWriter(dir = dir)
        loggedEvents.forEachIndexed { idx, (msg, params) ->
            writer.append(
                NullSpaceLogger.formatEntry(
                    level = if (idx == 0) LogLevel.INFO else LogLevel.ERROR,
                    tag = "Boot",
                    message = msg,
                    params = params,
                    nowMs = 1_700_000_310_000L + idx * 1000L,
                    threadName = "main",
                ),
            )
        }
        val diskText = dir.resolve("nullspace.log").readText(Charsets.UTF_8)
        val exportText = logExportText(writer.readRecentLines(50))

        for (out in listOf(diskText, exportText)) {
            for (fragment in listOf(word1, word2, groupWord, authMarker, "Q7M4K9", "V2P8X5")) {
                assertFalse("Boot log leaked sensitive fragment", out.contains(fragment))
            }
        }
        assertTrue("Safe failure code missing on disk", diskText.contains("code=IO_ERROR"))
    }

    @Test
    fun crashHandlerSkipsAdaptiveWorkersHandlesWriterFailureAndReentrancyAndDelegatesOnce() {
        assertNull(
            NullSpaceApplication.createAppCrashHandler("com.mirage.vpn:adaptive0", null) {
                throw AssertionError("Adaptive worker must not install crash handler")
            },
        )
        assertNull(
            NullSpaceApplication.createAppCrashHandler("com.mirage.vpn:adaptive1", null) {
                throw AssertionError("Adaptive worker must not install crash handler")
            },
        )

        val secretName = "ОфисК8 ГлавноеР4"
        val secretHeader = "N5Q9M2_T7V3X6"
        val nestedCrash = RuntimeException(
            "crash on $secretName",
            IllegalStateException("timed out Authorization: Bearer\r\n\t$secretHeader"),
        )

        // 1) Normal crash in :vpn — safe params only, previous called once with exact throwable
        val capturedParams = mutableListOf<Map<String, Any?>>()
        val previousCalls = AtomicInteger(0)
        var delegatedThrowable: Throwable? = null
        val vpnHandler = NullSpaceApplication.createAppCrashHandler(
            processName = "com.mirage.vpn:vpn",
            previous = Thread.UncaughtExceptionHandler { _, t ->
                previousCalls.incrementAndGet()
                delegatedThrowable = t
            },
            onSafeCrash = { params -> capturedParams += params },
        )
        assertNotNull(vpnHandler)
        vpnHandler!!.uncaughtException(Thread.currentThread(), nestedCrash)

        assertEquals(1, capturedParams.size)
        assertEquals(1, previousCalls.get())
        assertSame(nestedCrash, delegatedThrowable)
        assertEquals("UNCAUGHT_CRASH", capturedParams[0]["stage"])
        assertEquals("TIMEOUT", capturedParams[0]["code"])
        assertEquals("TIMEOUT", capturedParams[0]["causeCode"])
        val serializedParams = capturedParams[0].entries.joinToString(" ") { "${it.key}=${it.value}" }
        for (fragment in listOf(secretName, "ОфисК8", "ГлавноеР4", secretHeader, "N5Q9M2", "T7V3X6")) {
            assertFalse("Crash params leaked sensitive fragment", serializedParams.contains(fragment))
        }

        // 2) Writer failure + re-entrant crash in main process — previous still gets original crash exactly once
        val reentrantPreviousCalls = AtomicInteger(0)
        var reentrantDelegated: Throwable? = null
        val writerAttempts = AtomicInteger(0)
        var mainHandlerRef: Thread.UncaughtExceptionHandler? = null
        val mainHandler = NullSpaceApplication.createAppCrashHandler(
            processName = "com.mirage.vpn",
            previous = Thread.UncaughtExceptionHandler { _, t ->
                reentrantPreviousCalls.incrementAndGet()
                reentrantDelegated = t
            },
            onSafeCrash = {
                writerAttempts.incrementAndGet()
                // Simulate re-entrant uncaught exception while writing crash log
                mainHandlerRef?.uncaughtException(Thread.currentThread(), IllegalStateException("writer reentrant"))
                throw IOException("disk full")
            },
        )
        assertNotNull(mainHandler)
        mainHandlerRef = mainHandler
        mainHandler!!.uncaughtException(Thread.currentThread(), nestedCrash)

        assertEquals(1, writerAttempts.get())
        assertEquals(1, reentrantPreviousCalls.get())
        assertSame(nestedCrash, reentrantDelegated)
    }

    @Test
    fun nestedExceptionWithSyntheticNameAndHeaderSeparatesSafeUserMessageFromCompactCode() {
        val nameFragment = "СерверФ7"
        val tokenFragment = "K9M4Q7_X2P8V5"
        val nested = RuntimeException(
            "Start failed for $nameFragment",
            IllegalStateException("timed out Authorization: Bearer\r\n\t$tokenFragment"),
        )

        val code = LogSanitizer.classifyFailureCode(nested)
        val userMsg = LogSanitizer.safeVpnUserErrorMessage(nested)

        assertEquals("TIMEOUT", code)
        for (out in listOf(code, userMsg)) {
            assertFalse("Name fragment leaked", out.contains(nameFragment))
            assertFalse("Token fragment leaked", out.contains(tokenFragment))
            assertFalse("Header leaked", out.contains("Authorization"))
            assertFalse("Bearer leaked", out.contains("Bearer"))
        }
        assertTrue("Safe Russian user message expected", userMsg.contains("ожидания"))
    }

    @Test
    fun subscriptionSafeUserMessageNeverEchoesRawHttpExceptionTail() {
        val token = "K9M4Q7_X2P8V5"
        val err = IllegalStateException("HTTP 401 Authorization: Bearer $token")
        val userMsg = SubscriptionFetcher.safeUserMessage(err)
        assertFalse("Raw token leaked into user message", userMsg.contains(token))
        assertFalse("Raw header leaked into user message", userMsg.contains("Bearer"))
    }

    @Test
    fun chat01VerificationCodesSurviveFormatDiskReadDisplayAndExportIntact() {
        val entries = buildList {
            for (reason in CandidateRejectionReason.entries) {
                add(
                    NullSpaceLogger.formatEntry(
                        level = LogLevel.WARN,
                        tag = "VPN",
                        message = "Автоматический запуск отклонён: reason=${reason.name}",
                        params = mapOf("reason" to reason.name),
                        nowMs = 1_700_000_400_000L,
                        threadName = "vpn",
                    ),
                )
            }
            add(
                NullSpaceLogger.formatEntry(
                    level = LogLevel.WARN,
                    tag = "VPN",
                    message = "Запуск отклонён: code=CONFIG_INVALID hasActiveTunnel=true",
                    params = mapOf("code" to "CONFIG_INVALID", "hasActiveTunnel" to true),
                    nowMs = 1_700_000_401_000L,
                    threadName = "vpn",
                ),
            )
        }

        val dir = tempFolder.newFolder("diag-chat01-codes")
        val writer = RotatingFileLogWriter(dir = dir)
        entries.forEach { writer.append(it) }

        val readLines = writer.readRecentLines(100)
        val displayText = logDisplayLines(readLines).joinToString("\n")
        val exportText = logExportText(readLines)

        for (out in listOf(displayText, exportText)) {
            for (reason in CandidateRejectionReason.entries) {
                assertTrue("Chat 01 rejection reason missing", out.contains("reason=${reason.name}"))
            }
            assertTrue("Chat 01 failure code missing", out.contains("code=CONFIG_INVALID"))
        }
    }
}
