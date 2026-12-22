package com.mirage.vpn.adaptive

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.NativeCandidateProbe
import com.mirage.vpn.core.hy2Directory
import com.mirage.vpn.data.AdaptiveOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Instrumented checks for `NativeCandidateProbe` on arm64 device with packaged `libhysteria2.so`.
 */
class AdaptiveNativeProbeInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun nativeHy2ProbeCleansConfigFilesAndPreservesActiveVpnFile() = runBlocking {
        val bin = File(context.applicationInfo.nativeLibraryDir, "libhysteria2.so")
        assertTrue("libhysteria2.so must be packaged in nativeLibraryDir", bin.exists())

        val activeDir = hy2Directory(context.cacheDir, probe = false)
        val activeSentinel = File(activeDir, "active.json")
        val hadActive = activeSentinel.exists()
        val previousContent = if (hadActive) activeSentinel.readText() else null
        if (!hadActive) activeSentinel.writeText("""{"sentinel":true}""")

        val probeDir = hy2Directory(context.cacheDir, probe = true)
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive_test")
        try {
            // Invalid config -> REJECTED without spawning
            val invalid = probe.runTyped(
                binaryFile = bin,
                cacheDir = context.cacheDir,
                rawConfigJson = """{"server":"127.0.0.1:99999","auth":"secret"}""",
                totalTimeoutMs = 2_000L,
                nowElapsedMs = SystemClock::elapsedRealtime,
            )
            assertEquals(AdaptiveOutcome.REJECTED, invalid.outcome)

            // Valid Gecko syntax against unreachable localhost port -> must stop cleanly & delete temp file
            val gecko = probe.runTyped(
                binaryFile = bin,
                cacheDir = context.cacheDir,
                rawConfigJson = """{"server":"127.0.0.1:1","auth":"test-auth","tls":{"sni":"entry.example"},"obfs":{"type":"gecko","gecko":{"password":"long-gecko-password"}}}""",
                totalTimeoutMs = 2_500L,
                socksTimeoutMs = 1_500L,
                httpTimeoutMs = 1_000L,
                nowElapsedMs = SystemClock::elapsedRealtime,
            )
            assertTrue(
                "Expected clean non-VERIFIED outcome, got ${gecko.outcome}",
                gecko.outcome != AdaptiveOutcome.VERIFIED && gecko.outcome != AdaptiveOutcome.CLEANUP_FAILED,
            )
            assertFalse(probe.hasPendingStops())
            val leftover = probeDir.listFiles()?.filter { it.name.startsWith("adaptive_test_") }.orEmpty()
            assertTrue("Expected no leftover probe config files, found $leftover", leftover.isEmpty())
            assertEquals(
                previousContent ?: """{"sentinel":true}""",
                activeSentinel.readText(),
            )
        } finally {
            if (!hadActive) activeSentinel.delete()
        }
    }
}
