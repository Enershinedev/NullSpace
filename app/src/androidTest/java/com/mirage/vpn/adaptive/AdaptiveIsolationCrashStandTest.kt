package com.mirage.vpn.adaptive

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.TestIsolationGuard
import com.mirage.vpn.data.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stand test for verifying process-kill isolation between a storage write and `finally`.
 *
 * When invoked on a dedicated test device with `-e forceKillAfterWrite true` alongside
 * a dummy control installation of `com.mirage.vpn`, the process intentionally kills itself
 * right after mutating `com.mirage.vpn.isolated` storage so the stand can assert that
 * `com.mirage.vpn` data remains completely untouched.
 *
 * In normal runs (without `forceKillAfterWrite=true`), it verifies isolated target package,
 * separate UIDs, isolated storage paths, and abort-before-write on fixture error.
 */
class AdaptiveIsolationCrashStandTest {

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext

    @Test
    fun isolatedWriteSurvivesForcedKillWithoutTouchingControlPackage() {
        IsolatedStorageFixture.requireIsolated(context)
        assertEquals(TestIsolationGuard.ISOLATED_TEST_PACKAGE, context.packageName)
        assertNotEquals(TestIsolationGuard.PRODUCTION_PACKAGE, context.packageName)
        assertNotEquals(context.applicationInfo.uid, inst.context.applicationInfo.uid)

        val syntheticProfile = VpnProfile(
            id = "stand_kill_synthetic_p1",
            name = "SyntheticKillCheck",
            protocol = ProfileProtocol.VLESS,
            address = "198.51.100.77",
            port = 443,
            rawUri = "",
            configJson = "{}",
            subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
        )

        var finallyExecuted = false
        try {
            IsolatedStorageFixture.seedSyntheticLibrary(context) {
                IsolatedStorageFixture.SyntheticLibrarySeed(
                    profiles = listOf(syntheticProfile),
                    selectedProfileId = syntheticProfile.id,
                    settings = AppSettings(selectedProfileId = syntheticProfile.id),
                    payload = syntheticProfile,
                )
            }

            val stored = NullSpaceStorage.readLibrary(context)
            assertEquals(listOf(syntheticProfile.id), stored.second.map { it.id })

            val forceKill = InstrumentationRegistry.getArguments()
                .getString("forceKillAfterWrite")
                ?.equals("true", ignoreCase = true) == true
            if (forceKill) {
                // Deliberately kill the isolated test process before `finally` runs.
                Process.killProcess(Process.myPid())
            }
        } finally {
            finallyExecuted = true
        }
        assertTrue(finallyExecuted)
    }

    @Test
    fun preparationFailureAbortsBeforeAnyStorageWrite() {
        IsolatedStorageFixture.requireIsolated(context)
        val markerProfile = VpnProfile(
            id = "stand_abort_marker_p1",
            name = "BeforeAbort",
            protocol = ProfileProtocol.VLESS,
            address = "198.51.100.78",
            port = 443,
            rawUri = "",
            configJson = "{}",
            subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
        )
        IsolatedStorageFixture.seedSyntheticLibrary(context) {
            IsolatedStorageFixture.SyntheticLibrarySeed(
                profiles = listOf(markerProfile),
                selectedProfileId = markerProfile.id,
                settings = AppSettings(selectedProfileId = markerProfile.id),
                payload = markerProfile,
            )
        }

        val err = runCatching {
            IsolatedStorageFixture.seedSyntheticLibrary<Unit>(context) {
                throw IllegalStateException("Synthetic fixture preparation failed")
            }
        }.exceptionOrNull()
        assertTrue(err is IllegalStateException)

        val afterFailure = NullSpaceStorage.readLibrary(context)
        assertEquals(listOf(markerProfile.id), afterFailure.second.map { it.id })
        assertFalse(afterFailure.second.isEmpty())
    }
}
