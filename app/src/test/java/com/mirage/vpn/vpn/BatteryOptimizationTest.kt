package com.mirage.vpn.vpn

import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.RotatingFileLogWriter
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.vpn.adaptive.AdaptiveEnvironmentSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkEligibility
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.TrialExecutionResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BatteryOptimizationTest {

    @Test
    fun bat01_notificationStopsPostingWhileScreenOffOrDozingAndResumesOnScreenOn() {
        val updates = TrafficNotificationUpdates()
        var formatCalls = 0
        // Initial active update while screen is interactive.
        val first = updates.next(
            nowMs = 0L,
            observing = true,
            dozing = false,
            idle = false,
            interactive = true,
            staticText = { "Server A" },
        ) {
            formatCalls++
            "Server A • ↓ 10 КБ/с ↑ 5 КБ/с"
        }
        assertEquals("Server A • ↓ 10 КБ/с ↑ 5 КБ/с", first)

        // Screen turns off -> exactly ONE transition to static notification, then 0 posts for 1 full hour
        // even when monitor probes oscillate idle=false/true every 15s.
        val screenOffPosts = mutableListOf<String>()
        for (sec in 1L..3_600L) {
            val idle = (sec % 15L) != 0L
            val res = updates.next(
                nowMs = sec * 1_000L,
                observing = false,
                dozing = false,
                idle = idle,
                interactive = false,
                staticText = { "Server A" },
            ) {
                formatCalls++
                "Server A • ↓ $sec КБ/с ↑ 0 Б/с"
            }
            if (res != null) screenOffPosts.add(res)
        }
        assertEquals(listOf("Server A"), screenOffPosts)
        assertEquals("Rate formatter must never run while screen is off", 1, formatCalls)

        // Entering Doze after screen-off posts nothing extra.
        assertNull(
            updates.next(
                nowMs = 3_601_000L,
                observing = false,
                dozing = true,
                idle = false,
                interactive = false,
                staticText = { "Server A" },
            ) { "Server A • ↓ 1 КБ/с ↑ 1 КБ/с" },
        )

        // Returning to interactive screen updates rate immediately without waiting for throttle interval.
        val resumed = updates.next(
            nowMs = 3_602_000L,
            observing = true,
            dozing = false,
            idle = false,
            interactive = true,
            staticText = { "Server A" },
        ) { "Server A • ↓ 42 КБ/с ↑ 8 КБ/с" }
        assertEquals("Server A • ↓ 42 КБ/с ↑ 8 КБ/с", resumed)
    }

    @Test
    fun bat02_statsPollIntervalScalesDownInBackgroundScreenOffAndDoze() {
        assertEquals(1_000L, statsPollIntervalMs(observing = true, interactive = true, dozing = false, adaptiveMonitorActive = false))
        assertEquals(2_500L, statsPollIntervalMs(observing = false, interactive = true, dozing = false, adaptiveMonitorActive = true))
        assertEquals(5_000L, statsPollIntervalMs(observing = false, interactive = true, dozing = false, adaptiveMonitorActive = false))
        assertEquals(15_000L, statsPollIntervalMs(observing = false, interactive = false, dozing = false, adaptiveMonitorActive = true))
        assertEquals(30_000L, statsPollIntervalMs(observing = false, interactive = false, dozing = true, adaptiveMonitorActive = true))

        // Verify hourly wakeups drop from 3600 to <= 240 in screen-off and <= 120 in Doze.
        val screenOffPerHour = 3_600_000L / statsPollIntervalMs(false, false, false, false)
        val dozePerHour = 3_600_000L / statsPollIntervalMs(false, false, true, false)
        assertTrue("Expected <= 240/hr screen-off, got $screenOffPerHour", screenOffPerHour <= 240L)
        assertTrue("Expected <= 120/hr doze, got $dozePerHour", dozePerHour <= 120L)
    }

    @Test
    fun bat04_dozeAndScreenOffWithoutTrafficSleepFullIntervalAndOutageAppliesBackoff() {
        val base = 15_000L
        // Without passive bidirectional traffic, sleep full deferral in DOZE/SCREEN_OFF instead of waking every 15s.
        assertEquals(180_000L, adaptiveProbeDelayMs(base, 0L, urgent = false, MonitorPowerState.DOZE, bidirectionalTraffic = false))
        assertEquals(60_000L, adaptiveProbeDelayMs(base, 0L, urgent = false, MonitorPowerState.SCREEN_OFF, bidirectionalTraffic = false))
        // Urgent events still execute immediately.
        assertEquals(0L, adaptiveProbeDelayMs(base, 0L, urgent = true, MonitorPowerState.DOZE, bidirectionalTraffic = false))

        // Outage retry backoff: 0 on first detection, then 15s -> 30s -> 60s -> 120s (interactive/screen-off).
        assertEquals(0L, outageRetryBackoffMs(base, 0, MonitorPowerState.INTERACTIVE))
        assertEquals(15_000L, outageRetryBackoffMs(base, 1, MonitorPowerState.INTERACTIVE))
        assertEquals(30_000L, outageRetryBackoffMs(base, 2, MonitorPowerState.INTERACTIVE))
        assertEquals(60_000L, outageRetryBackoffMs(base, 3, MonitorPowerState.INTERACTIVE))
        assertEquals(120_000L, outageRetryBackoffMs(base, 4, MonitorPowerState.INTERACTIVE))
        assertEquals(120_000L, outageRetryBackoffMs(base, 10, MonitorPowerState.INTERACTIVE))
        // Longer cap in screen-off / Doze for larger base intervals (e.g. 60s -> 300s cap).
        assertEquals(300_000L, outageRetryBackoffMs(60_000L, 6, MonitorPowerState.DOZE))
    }

    @Test
    fun bat06_rotatingFileLogWriterBatchesMultipleEntriesInSingleWrite() {
        val dir = Files.createTempDirectory("ns-log-batch-test").toFile()
        try {
            val writer = RotatingFileLogWriter(dir, maxFileBytes = 64 * 1024L, maxArchives = 2)
            val entries = (1..25).map { "[2026-12-29 00:00:00.000] [INFO ] [TEST] [t] line-$it" }
            writer.appendBatch(entries)
            val lines = writer.readRecentLines(50)
            assertEquals(25, lines.size)
            assertTrue(lines.first().contains("line-1"))
            assertTrue(lines.last().contains("line-25"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bat07_adaptiveRuntimeDoesNotPollEvery15sWhenWaitLinkHasNoLink() = runBlocking {
        val pA = ShareLinkParsers.parseUri(
            "vless://11111111-1111-1111-1111-111111111111@a.example.org:443?security=tls&sni=a.example.org&type=tcp#A",
            0,
        )!!.copy(id = "A", subscriptionId = "g1")
        val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
        val session = AdaptiveSession()
        session.startManualSession("A", "g1", "A", keyA, settings, linkUsable = false, linkValidated = false, linkEpoch = 1L, linkStableAtElapsedMs = 0L, nowElapsedMs = 1_000L)

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { com.mirage.vpn.data.AdaptiveLibrarySnapshot(emptyList(), listOf(pA), settings, "s1") },
            runControlProbe = { error("unused") },
            runTrial = { _, _, _, _ -> TrialExecutionResult(AdaptiveOutcome.CANCELLED, 1_000L) },
            onPublish = {},
            nowElapsedMs = { 1_000L },
        )

        // NO_LINK -> must sleep indefinitely waiting for ConnectivityManager callback (Long.MAX_VALUE).
        runtime.syncEnvironment(
            AdaptiveEnvironmentSnapshot(
                settings = settings,
                linkEligibility = AdaptiveLinkEligibility.Ineligible(AdaptiveReason.NO_LINK),
                linkSnapshot = AdaptiveLinkSnapshot(registrationEpoch = 1L, linkEpoch = 1L, networkHandle = null, changedAtElapsedMs = 0L),
                dozing = false,
                screenOffOrPowerSave = false,
                libraryStamp = "s1",
            ),
            nowMs = 1_000L,
        )
        assertEquals(AdaptivePhase.WAIT_LINK, runtime.currentState.phase)
        assertEquals(AdaptiveReason.NO_LINK, runtime.currentState.reason)
        assertEquals(Long.MAX_VALUE, runtime.nextWaitMs(1_000L, Long.MAX_VALUE))

        // ROUTE_UNKNOWN -> polls at 30s (halved from 15s) to re-check UID route visibility.
        runtime.syncEnvironment(
            AdaptiveEnvironmentSnapshot(
                settings = settings,
                linkEligibility = AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN),
                linkSnapshot = AdaptiveLinkSnapshot(registrationEpoch = 1L, linkEpoch = 2L, networkHandle = 10L, changedAtElapsedMs = 2_000L),
                dozing = false,
                screenOffOrPowerSave = false,
                libraryStamp = "s1",
            ),
            nowMs = 2_000L,
        )
        assertEquals(AdaptivePhase.WAIT_LINK, runtime.currentState.phase)
        assertEquals(AdaptiveReason.ROUTE_UNKNOWN, runtime.currentState.reason)
        assertEquals(30_000L, runtime.nextWaitMs(2_000L, Long.MAX_VALUE))
        runtime.closeOwner()
    }
}
