package com.mirage.vpn.adaptive

import android.net.VpnService
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.StandCheckContract
import com.mirage.vpn.data.TestIsolationGuard
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * Tracked isolated instrumentation scenario for real-TUN stand verification.
 *
 * Preconditions (checked explicitly; never silently passes when stand is absent):
 * 1. Target package MUST be `com.mirage.vpn.isolated` (enforced by [IsolatedTestRunner] and [IsolatedStorageFixture]).
 * 2. Stand must be explicitly opted in with `-e standEnabled true -e standMode <mode>`.
 *    Without `standEnabled=true`, the test is marked SKIPPED via [Assume.assumeTrue] with an explicit reason.
 *    With `standEnabled=true` and missing/invalid `standMode`, the test FAILS.
 * 3. VPN consent must already be granted on the isolated test device (`VpnService.prepare(context) == null`).
 * 4. Protected-UID traffic proof must come from a separate non-shell UID (`uid != targetUid && uid != 2000`),
 *    never from `uiAutomation.executeShellCommand` (`nc`/`curl` as UID 2000).
 * 5. Every required wait uses [StandCheckContract.awaitRequired] and FAILS on timeout (never logs `-1` as PASS).
 */
class RealTunStandTest {

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext

    @Test
    fun realTunStandScenarioRequiresExplicitModePreconditionsAndTimeouts() {
        IsolatedStorageFixture.requireIsolated(context)
        assertEquals(TestIsolationGuard.ISOLATED_TEST_PACKAGE, context.packageName)
        assertNotEquals(context.applicationInfo.uid, inst.context.applicationInfo.uid)

        val args = InstrumentationRegistry.getArguments()
        val activation = StandCheckContract.evaluateActivation(
            standEnabledArg = args.getString("standEnabled"),
            modeArg = args.getString("standMode"),
        )
        if (activation is StandCheckContract.StandActivation.Skipped) {
            Assume.assumeTrue(activation.reason, false)
            return
        }

        val mode = (activation as StandCheckContract.StandActivation.Active).mode
        if (mode == StandCheckContract.StandMode.RESTORE) {
            VpnIpc.stopVpn(context)
            StandCheckContract.awaitRequired(
                stepName = "stopVpn_restore",
                timeoutMs = 8_000L,
                clockMs = SystemClock::elapsedRealtime,
                sleepStep = Thread::sleep,
            ) {
                NullSpaceStorage.readVpnState(context).state == VpnConnectionState.STOPPED
            }
            return
        }

        // Precondition: VPN permission granted on the dedicated isolated test device.
        val prepareIntent = VpnService.prepare(context)
        assertTrue(
            "Precondition failed: VPN permission is not granted for ${context.packageName} on stand device.",
            prepareIntent == null,
        )

        // Precondition: separate non-shell protected client UID configured for traffic proof.
        val protectedUid = args.getString("standProtectedUid")?.trim()?.toIntOrNull() ?: -1
        val directExcluded = args.getString("standDirectExcluded")?.equals("true", ignoreCase = true) == true
        StandCheckContract.ProtectedUidRouteEvidence(
            targetAppUid = context.applicationInfo.uid,
            observedClientUid = protectedUid,
            directPathExcluded = directExcluded,
        ).requireProtectedUidProof()

        // Precondition: real OS TUN fd number reported by stand harness (rejects model stubs).
        val observedTunFd = args.getString("standObservedTunFd")?.trim()?.toIntOrNull() ?: -1
        StandCheckContract.TunFdEvidence(
            isRealOsDescriptor = observedTunFd >= 0,
            fdNumber = observedTunFd,
        ).requireRealTunFd("RealTunStand[$mode]")

        // Verify isolated VPN service reaches RUNNING + HEALTHY/RESTORED within strict timeout.
        StandCheckContract.awaitRequired(
            stepName = "vpn_healthy_$mode",
            timeoutMs = 15_000L,
            clockMs = SystemClock::elapsedRealtime,
            sleepStep = Thread::sleep,
        ) {
            val snap = NullSpaceStorage.readVpnState(context)
            snap.state == VpnConnectionState.RUNNING &&
                snap.socksPort > 0 &&
                !snap.trafficHeld &&
                snap.health in setOf(ConnectionHealth.HEALTHY, ConnectionHealth.RESTORED)
        }
        assertNotEquals(Process.SHELL_UID, protectedUid)
    }
}
