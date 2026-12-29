package com.mirage.vpn.vpn

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.LatencyTester
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth.*
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ConnectionMonitorTest {
    private val monitor = ConnectionMonitor()
    private fun sample(validated: Boolean = true, ok: Boolean = false, revision: Long = 1) =
        monitor.sample(revision, revision, validated, if (ok) ProbeVerdict.SUCCESS else ProbeVerdict.TRANSPORT)

    @Test fun localAndTargetFailuresCannotTriggerFailoverOrConfirmTransportLoss() {
        assertEquals(CHECKING, sample())
        for ((cause, state) in listOf(
            ProbeVerdict.LOCAL to LOCAL_ERROR, ProbeVerdict.TARGET to PROBE_ERROR,
        )) {
            assertEquals(CHECKING, monitor.sample(1, 1, true, cause))
            assertEquals(state, monitor.sample(1, 1, true, cause))
            assertEquals(CHECKING, sample())
        }
        assertEquals(PATH_UNAVAILABLE, sample())
        assertEquals(HEALTHY, sample(ok = true))
    }

    @Test fun localRepairAndAmbiguousFailoverAreBoundedUntilConfirmedSuccess() {
        val outage = Outage()
        outage.confirm(LOCAL_ERROR)
        assertTrue(outage.claimLocalRepair())
        assertFalse(outage.claimLocalRepair())
        outage.confirm(PATH_UNAVAILABLE)
        assertTrue(outage.canTryAlternative())
        outage.switched(setOf("primary"))
        assertFalse(outage.canTryAlternative())
        assertFalse(outage.claimLocalRepair())
        outage.recovered()
        assertTrue(outage.canTryAlternative())
        assertTrue(outage.claimLocalRepair())
    }

    @Test fun defaultsAreIndependentOfFailover() {
        val settings = AppSettings()
        assertTrue(settings.monitorEnabled && settings.notifyLoss && settings.notifyRecovery)
        assertFalse(settings.autoFailoverEnabled)
        assertEquals(15, settings.checkIntervalSec)
        assertFalse(settings.adaptiveMonitoring)
        assertFalse(settings.qualityDiagnosticsEnabled)
    }

    @Test fun pausingRegularProbesRetiresRemoteWarningUntilAnHttpsSuccess() {
        val outage = Outage()
        assertEquals(CHECKING, monitor.sample(1, 1, true, ProbeVerdict.TARGET))
        assertEquals(PROBE_ERROR, monitor.sample(1, 1, true, ProbeVerdict.TARGET))
        outage.confirm(PROBE_ERROR)
        val snapshot = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, socksPort = 1080, health = PROBE_ERROR)
        val settings = AppSettings(monitorEnabled = false)

        assertFalse(settings.runsRegularProbes(failoverActive = false))
        assertEquals(UNVERIFIED, snapshot.healthWithoutRegularProbes(physicalNetworkPresent = true, failure = outage.failure))
        assertEquals(PROBE_ERROR, outage.failure)

        monitor.reset()
        assertEquals(HEALTHY, sample(ok = true))
        assertEquals(RESTORED, outage.verifiedHealth())
        assertEquals(HEALTHY, sample(ok = true))
        assertEquals(HEALTHY, outage.verifiedHealth())
    }

    @Test fun disablingMonitoringKeepsRegularProbesWhenFailoverIsActive() {
        val settings = AppSettings(monitorEnabled = false, autoFailoverEnabled = false)
        assertTrue(settings.runsRegularProbes(failoverActive = true))
        assertFalse(settings.copy(autoFailoverEnabled = true).runsRegularProbes(failoverActive = false))
        assertEquals(CHECKING, sample())
        assertEquals(PATH_UNAVAILABLE, sample())
    }

    @Test fun pausingRegularProbesPreservesLocalFailureAndHeldTun() {
        val localError = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, socksPort = 1080, health = LOCAL_ERROR)
        assertEquals(LOCAL_ERROR, localError.healthWithoutRegularProbes(true, LOCAL_ERROR))
        assertEquals(LOCAL_ERROR, localError.copy(health = CHECKING).healthWithoutRegularProbes(true, LOCAL_ERROR))
        assertEquals(EXHAUSTED, localError.copy(socksPort = 0, health = EXHAUSTED)
            .healthWithoutRegularProbes(true, EXHAUSTED))
        assertEquals(OFFLINE, localError.copy(health = PROBE_ERROR).healthWithoutRegularProbes(false, PROBE_ERROR))
    }

    @Test fun twoFailuresWithoutTrafficAndNoAlertForTransientLoss() {
        assertEquals(CHECKING, sample())
        assertEquals(HEALTHY, sample(ok = true))
        assertEquals(CHECKING, sample())
        assertEquals(PATH_UNAVAILABLE, sample())
    }

    @Test fun mixedFailuresWarnWithoutCombiningCausesForRepairOrFailover() {
        assertEquals(CHECKING, sample())
        assertEquals(CHECKING, monitor.checkingHealth)
        repeat(4) {
            assertEquals(CHECKING, monitor.sample(1, 1, true, ProbeVerdict.TARGET))
            assertEquals(PROBE_ERROR, monitor.checkingHealth)
            assertEquals(CHECKING, sample())
            assertEquals(PROBE_ERROR, monitor.checkingHealth)
        }
        assertEquals(PATH_UNAVAILABLE, sample())
        assertEquals(CHECKING, sample(revision = 2))
        assertEquals(CHECKING, monitor.checkingHealth)
        assertEquals(HEALTHY, sample(revision = 2, ok = true))
        assertEquals(CHECKING, sample(revision = 2))
        assertEquals(CHECKING, monitor.checkingHealth)
    }

    @Test fun twoFailedEndpointsCountAsOneRoundAndTargetFailureBreaksTheSequence() = runBlocking {
        val timeout = ActiveProbe.failure(ProbeStage.CONNECT, SocketTimeoutException())
        val dns = ActiveProbe.failure(ProbeStage.CONNECT, UnknownHostException())
        suspend fun round(primary: ActiveProbe): ProbeVerdict =
            LatencyTester.probeEndpoints(secondaryDelayMs = 0) { url ->
                if (url == LatencyTester.TEST_URL) primary else timeout
            }.verdict
        assertEquals(CHECKING, monitor.sample(1, 1, true, round(timeout)))
        assertEquals(CHECKING, monitor.sample(1, 1, true, round(dns)))
        assertEquals(CHECKING, monitor.sample(1, 1, true, round(timeout)))
        assertEquals(PATH_UNAVAILABLE, monitor.sample(1, 1, true, round(timeout)))
    }

    @Test fun unvalidatedTransportFailuresDoNotProveOffline() {
        assertEquals(CHECKING, sample())
        assertEquals(CHECKING, sample(false))
        assertEquals(PROBE_ERROR, sample(false))
        assertEquals(PROBE_ERROR, sample(false))
        assertEquals(HEALTHY, sample(false, true))
        assertEquals(CHECKING, sample(false))
        assertEquals(CHECKING, sample())
        assertEquals(PATH_UNAVAILABLE, sample())
    }

    @Test fun unvalidatedTransportAndTargetDoNotCombine() {
        assertEquals(CHECKING, sample(false))
        assertEquals(CHECKING, monitor.sample(1, 1, false, ProbeVerdict.TARGET))
        assertEquals(CHECKING, sample(false))
        assertEquals(PROBE_ERROR, sample(false))
    }

    @Test fun endpointFailureOnUnvalidatedNetworkRemainsAProbeError() {
        assertEquals(CHECKING, monitor.sample(1, 1, false, ProbeVerdict.TARGET))
        assertEquals(PROBE_ERROR, monitor.sample(1, 1, false, ProbeVerdict.TARGET))
    }

    @Test fun roamingAndStaleResultsResetConfirmation() {
        assertEquals(CHECKING, sample())
        assertEquals(CHECKING, sample(revision = 2))
        assertNull(monitor.sample(2, 3, true, ProbeVerdict.TRANSPORT))
        assertEquals(CHECKING, sample(revision = 3))
        monitor.reset()
        assertEquals(CHECKING, sample(revision = 3))
    }

    @Test fun oneIncidentAcrossSeveralUnverifiedStarts() {
        val outage = Outage()
        assertTrue(outage.confirm(SERVER_DOWN))
        outage.switched(setOf("a"))
        assertFalse(outage.confirm(SERVER_DOWN))
        outage.switched(setOf("a", "b"))
        assertTrue(outage.confirm(EXHAUSTED))
        assertFalse(outage.confirm(SERVER_DOWN))
        assertFalse(outage.confirm(EXHAUSTED))
        assertTrue(outage.recovered())
        assertTrue(outage.tried.isEmpty())
        assertFalse(outage.recovered())
        assertTrue(outage.confirm(SERVER_DOWN))
    }

    @Test fun unverifiedBackupCannotLoopOrOverrideManualChoice() {
        val loss = Outage()
        loss.confirm(PATH_UNAVAILABLE)
        assertTrue(loss.canTryAlternative())
        loss.switched(setOf("A"))
        loss.confirm(PROBE_ERROR)
        loss.confirm(PATH_UNAVAILABLE)
        assertFalse(loss.canTryAlternative())
        assertFalse(loss.canPromote("manual", "B"))
        assertTrue(loss.canPromote("A", "B"))
        assertEquals(RESTORED, loss.verifiedHealth())
        assertTrue(loss.canTryAlternative())
        assertFalse(loss.canPromote("A", "B"))
        assertEquals(HEALTHY, loss.verifiedHealth())
    }

    @Test fun backupVerificationPreservesManualSelectionMadeBeforeBackupStarted() {
        val outage = Outage()
        outage.switched(setOf("primary"))
        assertTrue(outage.canPromote("primary", "backup"))
        assertFalse(outage.canPromote("manual", "backup"))
        assertFalse(outage.canPromote("primary", "primary"))
        outage.recovered()
        assertFalse(outage.canPromote("primary", "backup"))
    }

    @Test fun stallRepairCannotLoopAcrossInternalReconnects() {
        val outage = Outage()
        outage.confirm(SERVER_DOWN)
        assertTrue(outage.claimStallRepair())
        outage.switched(emptySet())
        assertFalse(outage.claimStallRepair())
        outage.recovered()
        assertTrue(outage.claimStallRepair())
    }

    @Test fun repairWithoutPreviousAlertRestoresOnceOnlyAfterSuccessfulVerification() {
        for (cause in Fault.entries) {
            val outage = Outage()
            assertEquals(HEALTHY, outage.verifiedHealth())
            outage.beginRepair(cause)
            val external = cause == Fault.ROAMING || cause == Fault.STALL
            assertEquals(if (external) PATH_UNAVAILABLE else LOCAL_ERROR, outage.failure)
            outage.switched(emptySet())
            assertNotNull(outage.failure)
            assertEquals(RESTORED, outage.verifiedHealth())
            assertEquals(HEALTHY, outage.verifiedHealth())
        }
    }

    @Test fun monitoringSettingsSurviveBackupAndRejectInvalidIntervals() {
        val settings = AppSettings(monitorEnabled = false, notifyLoss = false,
            notifyRecovery = false, checkIntervalSec = 60, adaptiveMonitoring = true, qualityDiagnosticsEnabled = true)
        val backup = com.mirage.vpn.data.BackupManager
        val json = backup.exportToJson(settings, emptyList(), emptyList())
        val restored = backup.parseBackupJson(json).getOrThrow().settings
        assertFalse(restored.monitorEnabled || restored.notifyLoss || restored.notifyRecovery)
        assertEquals(60, restored.checkIntervalSec)
        assertTrue(restored.adaptiveMonitoring)
        assertTrue(restored.qualityDiagnosticsEnabled)
        val legacy = org.json.JSONObject(json)
        legacy.getJSONObject("settings").remove("adaptiveMonitoring")
        legacy.getJSONObject("settings").remove("qualityDiagnosticsEnabled")
        val legacySettings = com.mirage.vpn.data.BackupManager.parseBackupJson(legacy.toString()).getOrThrow().settings
        assertFalse(legacySettings.adaptiveMonitoring)
        assertFalse(legacySettings.qualityDiagnosticsEnabled)
        assertEquals(60, legacySettings.checkIntervalSec)
        val invalid = backup.exportToJson(settings.copy(checkIntervalSec = 0), emptyList(), emptyList())
        assertEquals(15, backup.parseBackupJson(invalid).getOrThrow().settings.checkIntervalSec)
    }

    @Test fun finiteSearchAndReuseAfterRecovery() {
        val profiles = (1..5).map { n ->
            VpnProfile(id = "$n", name = "test", protocol = ProfileProtocol.VLESS,
                address = "$n.example.org", port = 443, rawUri = "", configJson = "{}",
                pingStatus = PingStatus.REACHABLE, latencyMs = n.toLong())
        }
        val outage = Outage()
        for (i in 1..3) {
            assertEquals((i+1).toString(), Outage.next(profiles, "$i", outage.tried)?.id)
            outage.switched(outage.tried + "$i")
        }
        assertNull(Outage.next(profiles, "4", outage.tried))
        assertNull(Outage.next(profiles.take(1), "1", emptySet()))
        outage.recovered()
        assertEquals("1", Outage.next(profiles, "4", outage.tried)?.id)
    }

    @Test fun singleTransportFailureRemainsCheckingAndRequiresSecondRoundOnSameValidatedRevision() {
        val m = ConnectionMonitor()
        assertEquals(CHECKING, m.sample(revision = 5, currentRevision = 5, validated = true, verdict = ProbeVerdict.TRANSPORT))
        assertEquals(CHECKING, m.checkingHealth)
        // Stale sample resets the confirmation sequence.
        assertNull(m.sample(revision = 4, currentRevision = 5, validated = true, verdict = ProbeVerdict.TRANSPORT))
        assertEquals(CHECKING, m.sample(revision = 5, currentRevision = 5, validated = true, verdict = ProbeVerdict.TRANSPORT))
        assertEquals(PATH_UNAVAILABLE, m.sample(revision = 5, currentRevision = 5, validated = true, verdict = ProbeVerdict.TRANSPORT))
    }
}
