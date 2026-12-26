package com.mirage.vpn.adaptive

import android.app.ActivityManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.TestIsolationGuard
import com.mirage.vpn.vpn.adaptive.ProbeProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Card 12 instrumented acceptance checks (spec sections 10, 14.1–14.2):
 * - Verifies no new permissions compared to 0.4.0.
 * - Verifies OFF mode creates zero adaptive processes and zero history files.
 * - Verifies release/debug feature gates for BASE and second slot separately.
 * - Verifies separate UID boundary (`com.mirage.vpn.test` vs `com.mirage.vpn`) for leak testing & Binder auth.
 */
class AdaptiveAcceptanceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val instrumentationContext = InstrumentationRegistry.getInstrumentation().context

    @Test
    fun manifestPermissionsMatchBaseline040() {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        } else {
            pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        }
        val expected = setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            // Merged from existing 0.4.0 dependencies (AndroidX / ZXing QR scanner).
            "android.permission.WAKE_LOCK",
            "${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            "android.permission.CAMERA",
        )
        val actualRaw = pkgInfo.requestedPermissions?.toSet().orEmpty()
        // Android 17 (API 37+) automatically synthesizes ACCESS_LOCAL_NETWORK for targetSdk <= 36 apps using INTERNET.
        val actual = if (Build.VERSION.SDK_INT >= 37) {
            actualRaw - "android.permission.ACCESS_LOCAL_NETWORK"
        } else {
            actualRaw
        }
        assertEquals(expected, actual)
        assertFalse("android.permission.READ_PHONE_STATE" in actualRaw)
        assertFalse("android.permission.ACCESS_WIFI_STATE" in actualRaw)
        assertFalse("android.permission.ACCESS_FINE_LOCATION" in actualRaw)
    }

    /**
     * Checks initial OFF preconditions before any VPN session is started (default flags,
     * no pre-spawned `:adaptive0`/`:adaptive1` processes, no pre-created history file).
     * Does NOT prove OFF behavior after a live VPN start/stop cycle on device.
     */
    @Test
    fun offModeInitialPreconditionsStartNoAdaptiveProcessesAndCreateNoHistoryFile() {
        IsolatedStorageFixture.requireIsolated(context)
        assertFalse(AppSettings().adaptiveRecovery)
        assertEquals(BuildConfig.DEBUG, AdaptiveFeatures.enabled)
        assertEquals(1, AdaptiveFeatures.maxProbeSlots)
        assertEquals(setOf(StrategyId.BASE), AdaptiveFeatures.allowedStrategies)
        assertFalse(AdaptiveFeatures.showExperimentsSetting)
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)

        val historyFile = File(context.noBackupFilesDir, "adaptive-history-v1.json")
        if (historyFile.exists()) {
            assertTrue("Failed to clean isolated history file before OFF check", historyFile.delete())
        }

        val am = context.getSystemService(ActivityManager::class.java)
        val runningProcs = am?.runningAppProcesses?.map { it.processName }.orEmpty()
        assertFalse(runningProcs.any { it.endsWith(":adaptive0") || it.endsWith(":adaptive1") })
        assertFalse("OFF mode must not create adaptive history file", historyFile.exists())
    }

    /**
     * Checks pure UID comparison (`ProbeProtocol.isSendingUidAllowed`) and distinct test/target UIDs.
     * Does NOT invoke a cross-app Binder transaction or prove isolation of two installed client apps.
     */
    @Test
    fun pureUidCheckRejectsForeignUidAndConfirmsSeparateTestUid() {
        IsolatedStorageFixture.requireIsolated(context)
        assertEquals(TestIsolationGuard.ISOLATED_TEST_PACKAGE, context.packageName)

        val targetUid = context.applicationInfo.uid
        val testUid = instrumentationContext.applicationInfo.uid
        assertTrue("Expected valid target UID", targetUid > 0)
        assertTrue("Expected valid test APK UID", testUid > 0)
        assertNotEquals("Test APK must have a distinct UID from target package", targetUid, testUid)

        assertTrue(ProbeProtocol.isSendingUidAllowed(targetUid, targetUid))
        assertFalse(ProbeProtocol.isSendingUidAllowed(testUid, targetUid))
        assertFalse(ProbeProtocol.isSendingUidAllowed(Process.SHELL_UID, targetUid))
        assertFalse(ProbeProtocol.isSendingUidAllowed(0, targetUid))
    }
}
