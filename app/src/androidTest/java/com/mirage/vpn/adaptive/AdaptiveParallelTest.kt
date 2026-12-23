package com.mirage.vpn.adaptive

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.vpn.adaptive.AdaptiveProbeService0
import com.mirage.vpn.vpn.adaptive.AdaptiveProbeService1
import com.mirage.vpn.vpn.adaptive.CandidateProbePool
import com.mirage.vpn.vpn.adaptive.MessengerProbeSlotBackend
import com.mirage.vpn.vpn.adaptive.ProbeDigest
import com.mirage.vpn.vpn.adaptive.ProbeRunRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Instrumented tests for card 11: dual probe slots (`:adaptive0`, `:adaptive1`),
 * manifest isolation, shared pool concurrency limit, and cleanup confirmation.
 */
class AdaptiveParallelTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun manifestRegistersAdaptive0AndAdaptive1AsNonExportedIsolatedProcesses() {
        val pm = context.packageManager
        val s0 = getServiceInfo(pm, ComponentName(context, AdaptiveProbeService0::class.java))
        val s1 = getServiceInfo(pm, ComponentName(context, AdaptiveProbeService1::class.java))

        assertFalse(s0.exported)
        assertFalse(s1.exported)
        assertTrue(s0.processName.endsWith(":adaptive0"))
        assertTrue(s1.processName.endsWith(":adaptive1"))
        // Default feature gate stays at 1 until stand PSS & 30-pair trials pass.
        assertEquals(1, AdaptiveFeatures.maxProbeSlots)
    }

    @Test
    fun dualSlotPoolRoutesStaleRequestsAcrossAdaptive0AndAdaptive1AndCleansUp() = runBlocking {
        IsolatedStorageFixture.requireIsolated(context)
        // Verifies IPC routing to :adaptive0 and :adaptive1 and confirmed slot cleanup on STALE
        // requests (missing profile IDs); bind with STALE does NOT prove concurrent load of two
        // live Xray engines, PSS limits, or user data transfer.
        val backend0 = MessengerProbeSlotBackend(context, AdaptiveProbeService0::class.java)
        val backend1 = MessengerProbeSlotBackend(context, AdaptiveProbeService1::class.java)
        val pool = CandidateProbePool(
            admission = ProbeAdmission.forContext(context),
            xrayBackends = listOf(backend0, backend1),
            maxConcurrentSlots = { 2 },
        )

        try {
            val now = SystemClock.elapsedRealtime()
            val req0 = ProbeRunRequest(
                requestId = 101L,
                profileId = "missing-0",
                strategyId = StrategyId.BASE,
                expectedConfigDigest = "00000000000000000000000000000000",
                settingsDigest = "00000000000000000000000000000000",
                nonce = ProbeDigest.generateNonce(),
                networkHandle = 0L,
                expiresElapsedMs = now + 5_000L,
            )
            val req1 = req0.copy(
                requestId = 102L,
                profileId = "missing-1",
                nonce = ProbeDigest.generateNonce(),
            )

            val r0 = async(Dispatchers.IO) { pool.runSingleXrayProbe(req0) }
            val r1 = async(Dispatchers.IO) { pool.runSingleXrayProbe(req1) }

            val done0 = r0.await()
            val done1 = r1.await()
            assertEquals(AdaptiveOutcome.STALE, done0.outcome)
            assertEquals(AdaptiveOutcome.STALE, done1.outcome)
            assertEquals(0, pool.activeSlotCount())
            assertFalse(pool.hasUnconfirmedCleanup())
            assertTrue(pool.isAllSlotsClean())
        } finally {
            pool.close()
        }
    }

    @Suppress("DEPRECATION")
    private fun getServiceInfo(pm: PackageManager, component: ComponentName) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0))
        } else {
            pm.getServiceInfo(component, 0)
        }
}
