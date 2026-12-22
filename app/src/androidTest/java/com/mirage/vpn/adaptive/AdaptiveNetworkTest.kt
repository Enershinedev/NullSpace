package com.mirage.vpn.adaptive

import android.net.ConnectivityManager
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkEligibility
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveNetworkTest {

    @Test
    fun registrationCounterReturnsToZeroAfterUnregisterAndReRegisterIncrementsEpoch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cm = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val tracker = AdaptiveLinkTracker(cm, Looper.getMainLooper())
        try {
            assertEquals(0, tracker.registeredCount)
            assertTrue(tracker.register())
            assertEquals(1, tracker.registeredCount)
            val firstEpoch = tracker.snapshot().registrationEpoch

            assertTrue(tracker.register())
            assertEquals(1, tracker.registeredCount)
            assertEquals(firstEpoch + 1, tracker.snapshot().registrationEpoch)

            val eligibility = tracker.evaluateLiveEligibility(physicalNetwork = null, physicalTicket = null)
            assertNotNull(eligibility)
            assertTrue(eligibility is AdaptiveLinkEligibility.Ineligible)
        } finally {
            tracker.unregister()
            assertEquals(0, tracker.registeredCount)
            // Idempotent unregister does not underflow.
            tracker.unregister()
            assertEquals(0, tracker.registeredCount)
        }
    }
}
