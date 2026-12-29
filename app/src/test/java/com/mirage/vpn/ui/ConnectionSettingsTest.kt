package com.mirage.vpn.ui

import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.checkIntervals
import com.mirage.vpn.vpn.MonitorRoundAdmission
import com.mirage.vpn.vpn.VpnStateSync
import com.mirage.vpn.vpn.shouldShowConnectionAlert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionSettingsTest {

    @Test
    fun checkModeMapsAllFourMonitorAndAdaptivePairs() {
        assertEquals(
            ConnectionCheckMode.OFF,
            ConnectionCheckMode.fromSettings(AppSettings(monitorEnabled = false, adaptiveMonitoring = false)),
        )
        assertEquals(
            ConnectionCheckMode.OFF,
            ConnectionCheckMode.fromSettings(AppSettings(monitorEnabled = false, adaptiveMonitoring = true)),
        )
        assertEquals(
            ConnectionCheckMode.REGULAR,
            ConnectionCheckMode.fromSettings(AppSettings(monitorEnabled = true, adaptiveMonitoring = false)),
        )
        assertEquals(
            ConnectionCheckMode.ADAPTIVE,
            ConnectionCheckMode.fromSettings(AppSettings(monitorEnabled = true, adaptiveMonitoring = true)),
        )
    }

    @Test
    fun checkModeActionsUpdateSingleChangeAndPreserveIntervalAndAdaptiveOnOff() {
        val base = AppSettings(
            monitorEnabled = true,
            adaptiveMonitoring = true,
            checkIntervalSec = 30,
            notifyLoss = false,
            notifyRecovery = true,
            autoFailoverEnabled = true,
        )

        val off = ConnectionSettingsLogic.applyCheckMode(base, ConnectionCheckMode.OFF)
        assertFalse(off.monitorEnabled)
        assertTrue(off.adaptiveMonitoring)
        assertEquals(30, off.checkIntervalSec)
        assertEquals(base.notifyLoss, off.notifyLoss)
        assertEquals(base.notifyRecovery, off.notifyRecovery)
        assertEquals(base.autoFailoverEnabled, off.autoFailoverEnabled)

        val regular = ConnectionSettingsLogic.applyCheckMode(base, ConnectionCheckMode.REGULAR)
        assertTrue(regular.monitorEnabled)
        assertFalse(regular.adaptiveMonitoring)
        assertEquals(30, regular.checkIntervalSec)
        assertEquals(base.notifyLoss, regular.notifyLoss)
        assertEquals(base.notifyRecovery, regular.notifyRecovery)

        val adaptive = ConnectionSettingsLogic.applyCheckMode(regular, ConnectionCheckMode.ADAPTIVE)
        assertTrue(adaptive.monitorEnabled)
        assertTrue(adaptive.adaptiveMonitoring)
        assertEquals(30, adaptive.checkIntervalSec)
    }

    @Test
    fun returningFromOffPreservesIntervalAndAlertsForBothSavedAdaptiveValues() {
        val offWithAdaptive = AppSettings(
            monitorEnabled = false,
            adaptiveMonitoring = true,
            checkIntervalSec = 60,
            notifyLoss = false,
            notifyRecovery = true,
        )
        val backToRegular = ConnectionSettingsLogic.applyCheckMode(offWithAdaptive, ConnectionCheckMode.REGULAR)
        assertEquals(
            offWithAdaptive.copy(monitorEnabled = true, adaptiveMonitoring = false),
            backToRegular,
        )
        val backToAdaptive = ConnectionSettingsLogic.applyCheckMode(offWithAdaptive, ConnectionCheckMode.ADAPTIVE)
        assertEquals(
            offWithAdaptive.copy(monitorEnabled = true, adaptiveMonitoring = true),
            backToAdaptive,
        )

        val offWithoutAdaptive = AppSettings(
            monitorEnabled = false,
            adaptiveMonitoring = false,
            checkIntervalSec = 10,
            notifyLoss = true,
            notifyRecovery = false,
        )
        assertEquals(
            offWithoutAdaptive.copy(monitorEnabled = true, adaptiveMonitoring = true),
            ConnectionSettingsLogic.applyCheckMode(offWithoutAdaptive, ConnectionCheckMode.ADAPTIVE),
        )
        assertEquals(
            offWithoutAdaptive.copy(monitorEnabled = true, adaptiveMonitoring = false),
            ConnectionSettingsLogic.applyCheckMode(offWithoutAdaptive, ConnectionCheckMode.REGULAR),
        )
    }

    @Test
    fun alertModesFollowC2OrderAndPauseWithoutResettingFlagsWhenMonitorOff() {
        assertEquals(
            listOf(
                false to false,
                true to false,
                false to true,
                true to true,
            ),
            ConnectionAlertMode.entries.map { it.notifyLoss to it.notifyRecovery },
        )

        val base = AppSettings(monitorEnabled = true, checkIntervalSec = 15)
        for (mode in ConnectionAlertMode.entries) {
            val updated = ConnectionSettingsLogic.applyAlertMode(base, mode)
            assertEquals(mode, ConnectionAlertMode.fromSettings(updated))
            assertEquals(mode.notifyLoss, shouldShowConnectionAlert(ConnectionHealth.PATH_UNAVAILABLE, updated))
            assertEquals(mode.notifyRecovery, shouldShowConnectionAlert(ConnectionHealth.RESTORED, updated))

            val paused = ConnectionSettingsLogic.applyCheckMode(updated, ConnectionCheckMode.OFF)
            assertEquals(mode.notifyLoss, paused.notifyLoss)
            assertEquals(mode.notifyRecovery, paused.notifyRecovery)
            assertFalse(shouldShowConnectionAlert(ConnectionHealth.PATH_UNAVAILABLE, paused))
            assertFalse(shouldShowConnectionAlert(ConnectionHealth.RESTORED, paused))

            val ui = ConnectionSettingsLogic.buildUiState(paused)
            assertEquals(mode, ui.alertMode)
            assertFalse(ui.alertsEnabled)
            assertTrue(ui.alertsNote.contains("Включите проверку соединения", ignoreCase = true))
        }
    }

    @Test
    fun failoverPendingEnableDoesNotClaimActiveAutomation() {
        val settings = AppSettings(
            monitorEnabled = false,
            adaptiveMonitoring = true,
            autoFailoverEnabled = true,
        )
        val runtime = ConnectionRuntimeState(
            isRunning = true,
            socksPort = 10808,
            health = ConnectionHealth.UNVERIFIED,
            failoverActive = false,
            adaptiveActive = false,
        )

        val ui = ConnectionSettingsLogic.buildUiState(settings, runtime)
        assertEquals(FailoverSessionRelation.PENDING_ENABLE, ui.failoverRelation)
        assertEquals(EffectiveProbeSource.NONE, ui.effectiveProbeSource)
        assertFalse(ui.showCheckInterval)
        assertFalse(ui.savedAdaptiveAffectsSchedule)
        assertTrue(ui.failoverSubtitle.contains("Включится после переподключения", ignoreCase = true))
    }

    @Test
    fun failoverActivePendingDisableKeepsProbesAndExplainsSavedAdaptiveSchedule() {
        val settings = AppSettings(
            monitorEnabled = false,
            adaptiveMonitoring = true,
            checkIntervalSec = 30,
            autoFailoverEnabled = false,
        )
        val runtime = ConnectionRuntimeState(
            isRunning = true,
            socksPort = 10808,
            health = ConnectionHealth.HEALTHY,
            failoverActive = true,
            adaptiveActive = false,
        )

        val ui = ConnectionSettingsLogic.buildUiState(settings, runtime)
        assertEquals(FailoverSessionRelation.ACTIVE_PENDING_DISABLE, ui.failoverRelation)
        assertEquals(EffectiveProbeSource.FAILOVER_REQUIRED, ui.effectiveProbeSource)
        assertTrue(ui.showCheckInterval)
        assertTrue(ui.savedAdaptiveAffectsSchedule)
        assertNotNull(ui.intervalNote)
        assertNotNull(ui.checkModeNote)
        assertTrue(ui.checkModeNote!!.contains("Реже при стабильной связи"))
        assertTrue(ui.failoverSubtitle.contains("Выключится после переподключения", ignoreCase = true))
        assertEquals("Для смены сервера", ui.sectionSummary)
    }

    @Test
    fun disablingBaseInBaseStartedSessionSuppressesLegacyFailoverAndHidesIntervalWhenMonitorOff() {
        val settings = AppSettings(
            monitorEnabled = false,
            adaptiveMonitoring = true,
            autoFailoverEnabled = true,
            adaptiveRecovery = false,
        )
        val runtime = ConnectionRuntimeState(
            isRunning = true,
            socksPort = 10808,
            health = ConnectionHealth.UNVERIFIED,
            failoverActive = true,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.OFF,
        )

        assertFalse(
            MonitorRoundAdmission.shouldRunRegularProbes(
                settings = settings,
                initialAutoFailoverEnabled = true,
                startedAsAdaptive = true,
                adaptiveSearchAuthorized = false,
            ),
        )

        val ui = ConnectionSettingsLogic.buildUiState(settings, runtime, isDebugBuild = true, adaptiveFeatureEnabled = true)
        assertEquals(FailoverSessionRelation.DISABLED_AFTER_BASE_STOP, ui.failoverRelation)
        assertEquals(EffectiveProbeSource.NONE, ui.effectiveProbeSource)
        assertFalse(ui.showCheckInterval)
        assertFalse(ui.savedAdaptiveAffectsSchedule)
        assertTrue(ui.failoverSubtitle.contains("Включится после переподключения", ignoreCase = true))
        assertNotNull(ui.adaptiveStateNote)
        assertTrue(ui.adaptiveStateNote!!.contains("Поиск остановлен", ignoreCase = true))
    }

    @Test
    fun heldOrWaitingNetworkNeverReportsVerifiedConnection() {
        val settings = AppSettings(monitorEnabled = true, adaptiveMonitoring = false, checkIntervalSec = 15)

        val heldUi = ConnectionSettingsLogic.buildUiState(
            settings = settings,
            runtime = ConnectionRuntimeState(
                isRunning = true,
                socksPort = 0,
                health = ConnectionHealth.LOCAL_ERROR,
                trafficHeld = true,
                failoverActive = true,
            ),
        )
        assertEquals("Трафик заблокирован", heldUi.sectionSummary)
        assertTrue(heldUi.checkModeNote.orEmpty().contains("не подтверждена", ignoreCase = true))

        val offlineUi = ConnectionSettingsLogic.buildUiState(
            settings = settings,
            runtime = ConnectionRuntimeState(
                isRunning = true,
                socksPort = 10808,
                health = ConnectionHealth.OFFLINE,
                failoverActive = true,
            ),
        )
        assertEquals("Ожидание сети", offlineUi.sectionSummary)
        assertTrue(offlineUi.checkModeNote.orEmpty().contains("не подтверждена", ignoreCase = true))

        val waitLinkUi = ConnectionSettingsLogic.buildUiState(
            settings = settings.copy(adaptiveRecovery = true),
            runtime = ConnectionRuntimeState(
                isRunning = true,
                socksPort = 10808,
                health = ConnectionHealth.CHECKING,
                adaptiveActive = true,
                adaptivePhase = AdaptivePhase.WAIT_LINK,
                adaptiveReason = AdaptiveReason.ROUTE_UNKNOWN,
            ),
        )
        assertEquals("Ожидание маршрута", waitLinkUi.sectionSummary)
        assertTrue(waitLinkUi.checkModeNote.orEmpty().contains("не подтверждена", ignoreCase = true))
    }

    @Test
    fun debugControlsUnavailableInReleaseBuild() {
        val settings = AppSettings(adaptiveRecovery = true)
        val releaseDefaultUi = ConnectionSettingsLogic.buildUiState(
            settings = settings,
            isDebugBuild = false,
            showReleaseExperiments = false,
        )
        assertTrue(releaseDefaultUi.showAdaptiveSection)
        assertFalse(releaseDefaultUi.showDebugControls)
        assertFalse(releaseDefaultUi.showReleaseExperimentsSetting)

        val releaseDisabledFeatureUi = ConnectionSettingsLogic.buildUiState(
            settings = settings,
            isDebugBuild = false,
            adaptiveFeatureEnabled = false,
            showReleaseExperiments = false,
        )
        assertFalse(releaseDisabledFeatureUi.showAdaptiveSection)
        assertFalse(releaseDisabledFeatureUi.showDebugControls)
        assertFalse(releaseDisabledFeatureUi.showReleaseExperimentsSetting)

        val debugUi = ConnectionSettingsLogic.buildUiState(
            settings = settings,
            isDebugBuild = true,
            adaptiveFeatureEnabled = true,
        )
        assertTrue(debugUi.showAdaptiveSection)
        assertTrue(debugUi.showDebugControls)
    }

    @Test
    fun intervalPresetsAndNoUnexpectedReconnectOnCheckIntervalOrAlertsChange() {
        assertEquals(listOf(10, 15, 30, 60), checkIntervals)
        assertEquals(15, AppSettings().checkIntervalSec)

        val initial = AppSettings(
            monitorEnabled = true,
            adaptiveMonitoring = false,
            checkIntervalSec = 15,
            notifyLoss = true,
            notifyRecovery = true,
            autoFailoverEnabled = false,
        )
        val snapshot = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 10808,
            failoverActive = false,
            adaptiveActive = false,
            mtu = initial.effectiveMtu(),
            appliedConfigDigest = initial.appliedTunnelConfigDigest(emptyMap()),
        )

        val intervalChanged = ConnectionSettingsLogic.applyCheckInterval(initial, 60)
        assertFalse(VpnStateSync.needsVpnReconnect(snapshot, intervalChanged, featureEnabled = false))

        val alertsChanged = ConnectionSettingsLogic.applyAlertMode(intervalChanged, ConnectionAlertMode.RECOVERY_ONLY)
        assertFalse(VpnStateSync.needsVpnReconnect(snapshot, alertsChanged, featureEnabled = false))

        val modeChanged = ConnectionSettingsLogic.applyCheckMode(alertsChanged, ConnectionCheckMode.ADAPTIVE)
        assertFalse(VpnStateSync.needsVpnReconnect(snapshot, modeChanged, featureEnabled = false))

        val turnedOff = ConnectionSettingsLogic.applyCheckMode(modeChanged, ConnectionCheckMode.OFF)
        assertFalse(VpnStateSync.needsVpnReconnect(snapshot, turnedOff, featureEnabled = false))
        assertNull(ConnectionSettingsLogic.buildUiState(turnedOff).checkModeNote)
    }
}
