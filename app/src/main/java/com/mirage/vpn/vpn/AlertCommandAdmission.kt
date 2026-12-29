package com.mirage.vpn.vpn

import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveLibraryStamp
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.ui.ReconnectPlan
import com.mirage.vpn.ui.ReconnectTargetPolicy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Допуск ручных команд из уведомления ([ConnectionAlerts.RECONNECT] и [ConnectionAlerts.SWITCH]).
 *
 * Инварианты:
 * - Не закрывает и не модифицирует текущую сессию (включая HELD / `HeldSearch` / `AdaptiveSession`)
 *   до полной проверки ручной цели, проверки `vpn.command` на STOP/новый START и повторной сверки
 *   под `stateMutex`.
 * - Сохраняет защиту по `sid`, `pid` и `op` (`expected = operationId`) на каждом шаге и атомарно
 *   под монитором [TunnelCommands] при принятии (`adopt`).
 * - После допуска ручной цели закрывает старую сессию через [onAlertStartAccepted] даже при
 *   отсутствии `startId`.
 */
internal class AlertCommandAdmission(
    private val commands: TunnelCommands,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val myPid: () -> Int,
    private val currentSnapshot: () -> VpnStatusSnapshot,
    private val activeSessionId: () -> String?,
    private val readLatestCommand: () -> Result<VpnCommandRecord?>,
    private val readLibraryWithStamp: suspend () -> Result<AdaptiveLibrarySnapshot>,
    private val readLibraryStamp: suspend () -> Result<String?>,
    private val resolveTunPolicy: (AppSettings) -> TunPolicy,
    private val currentPingNetworkType: () -> PingNetworkType?,
    private val withTunnelLock: suspend (block: suspend () -> Unit) -> Unit,
    private val onAlertStartAccepted: () -> Unit,
    private val runAlertStart: suspend (
        opId: Long,
        previousOpId: Long,
        target: VerifiedStartTarget,
        failoverTriedIds: Set<String>,
    ) -> Unit,
    private val onSwitchExhausted: (AppSettings) -> Unit,
    private val onLibraryReadError: (action: String, error: Throwable) -> Unit = { _, _ -> },
    private val onCommandReadError: (action: String, error: Throwable) -> Unit = { _, _ -> },
    private val onEmptyLibrary: () -> Unit = {},
    private val onTargetRejected: (action: String, outcome: ServiceStartVerificationOutcome) -> Unit = { _, _ -> },
    private val currentOutageTriedIds: () -> Set<String> = { emptySet() },
    private val loadQualityScorer: (AppSettings) -> ServerQualityScorer? = { null },
) {

    fun onAlertReconnect(session: String?): Boolean {
        val initialSnapshot = currentSnapshot()
        val initialActiveSid = activeSessionId()
        if (!initialSnapshot.acceptsAlertAction(ConnectionAlerts.RECONNECT, session, initialActiveSid)) {
            return false
        }
        val expectedOpId = initialSnapshot.operationId
        val expectedPid = myPid()
        if (expectedPid <= 0 || initialSnapshot.servicePid != expectedPid) return false
        if (!commands.isCurrent(expectedOpId) || commands.hasPendingStart()) return false
        val baselineCommandId = initialSnapshot.commandId

        scope.launch {
            executeAlertAction(
                action = ConnectionAlerts.RECONNECT,
                session = session,
                expectedOpId = expectedOpId,
                expectedPid = expectedPid,
                baselineCommandId = baselineCommandId,
                failoverTriedIds = emptySet(),
            )
        }
        return true
    }

    fun onAlertSwitch(session: String?): Boolean {
        val initialSnapshot = currentSnapshot()
        val initialActiveSid = activeSessionId()
        if (!initialSnapshot.acceptsAlertAction(ConnectionAlerts.SWITCH, session, initialActiveSid)) {
            return false
        }
        val failedProfileId = initialSnapshot.profileId ?: return false
        val expectedOpId = initialSnapshot.operationId
        val expectedPid = myPid()
        if (expectedPid <= 0 || initialSnapshot.servicePid != expectedPid) return false
        if (!commands.isCurrent(expectedOpId) || commands.hasPendingStart()) return false
        val baselineCommandId = initialSnapshot.commandId
        val tried = currentOutageTriedIds() + failedProfileId

        scope.launch {
            executeAlertAction(
                action = ConnectionAlerts.SWITCH,
                session = session,
                expectedOpId = expectedOpId,
                expectedPid = expectedPid,
                baselineCommandId = baselineCommandId,
                failoverTriedIds = tried,
                switchSourceProfileId = failedProfileId,
            )
        }
        return true
    }

    private sealed interface TargetResolution {
        data class Ready(val target: VerifiedStartTarget) : TargetResolution
        data class SwitchExhausted(val settings: AppSettings) : TargetResolution
        data object StopProcessing : TargetResolution
    }

    private suspend fun executeAlertAction(
        action: String,
        session: String?,
        expectedOpId: Long,
        expectedPid: Int,
        baselineCommandId: Long,
        failoverTriedIds: Set<String>,
        switchSourceProfileId: String? = null,
    ) {
        if (!isRequestStillEligible(action, session, expectedOpId, expectedPid)) return

        val initialDiskResult = withContext(ioDispatcher) { readLatestCommand() }
        if (initialDiskResult.isFailure) {
            onCommandReadError(action, initialDiskResult.exceptionOrNull() ?: Exception("Command read failure"))
            return
        }
        val initialDiskCmd = initialDiskResult.getOrNull()
        val baselineStopId = if (initialDiskCmd?.isStop == true) initialDiskCmd.id else 0L
        val baselineStartId = if (initialDiskCmd?.isStop == false) initialDiskCmd.id else 0L
        if (isSupersededByDisk(initialDiskCmd, baselineCommandId, baselineStopId, baselineStartId)) {
            return
        }

        val initialResolution = resolveAndVerifyTarget(
            action = action,
            session = session,
            expectedOpId = expectedOpId,
            expectedPid = expectedPid,
            failoverTriedIds = failoverTriedIds,
            switchSourceProfileId = switchSourceProfileId,
        )
        val initialTarget = when (initialResolution) {
            is TargetResolution.Ready -> initialResolution.target
            is TargetResolution.SwitchExhausted -> {
                commitSwitchExhausted(expectedOpId, expectedPid, session, initialResolution.settings)
                return
            }
            TargetResolution.StopProcessing -> return
        }

        withTunnelLock {
            if (!isRequestStillEligible(action, session, expectedOpId, expectedPid)) return@withTunnelLock

            val postLockDiskResult = withContext(ioDispatcher) { readLatestCommand() }
            if (postLockDiskResult.isFailure) {
                onCommandReadError(action, postLockDiskResult.exceptionOrNull() ?: Exception("Command read failure"))
                return@withTunnelLock
            }
            if (isSupersededByDisk(postLockDiskResult.getOrNull(), baselineCommandId, baselineStopId, baselineStartId)) {
                return@withTunnelLock
            }

            val stampResult = withContext(ioDispatcher) { readLibraryStamp() }
            if (stampResult.isFailure) {
                onLibraryReadError(action, stampResult.exceptionOrNull() ?: Exception("Stamp read failure"))
                return@withTunnelLock
            }
            val currentStamp = stampResult.getOrNull()
            var didReverifyIo = false
            val finalTarget = if (AdaptiveLibraryStamp.matches(initialTarget.libraryStamp, currentStamp)) {
                val policyOutcome = if (TunPolicy.effectiveMode(initialTarget.settings) == EffectiveSplitTunnelMode.OFF) {
                    ServiceStartVerificationOutcome.Valid(initialTarget)
                } else {
                    didReverifyIo = true
                    withContext(ioDispatcher) {
                        ServiceStartTargetCheck.reverifyTunPolicy(initialTarget, resolveTunPolicy)
                    }
                }
                when (policyOutcome) {
                    is ServiceStartVerificationOutcome.Valid -> policyOutcome.target ?: return@withTunnelLock
                    else -> {
                        onTargetRejected(action, policyOutcome)
                        return@withTunnelLock
                    }
                }
            } else {
                didReverifyIo = true
                when (
                    val refreshed = resolveAndVerifyTarget(
                        action = action,
                        session = session,
                        expectedOpId = expectedOpId,
                        expectedPid = expectedPid,
                        failoverTriedIds = failoverTriedIds,
                        switchSourceProfileId = switchSourceProfileId,
                    )
                ) {
                    is TargetResolution.Ready -> refreshed.target
                    is TargetResolution.SwitchExhausted -> {
                        commitSwitchExhausted(expectedOpId, expectedPid, session, refreshed.settings)
                        return@withTunnelLock
                    }
                    TargetResolution.StopProcessing -> return@withTunnelLock
                }
            }

            if (didReverifyIo) {
                if (!isRequestStillEligible(action, session, expectedOpId, expectedPid)) return@withTunnelLock
                val finalDiskResult = withContext(ioDispatcher) { readLatestCommand() }
                if (finalDiskResult.isFailure) {
                    onCommandReadError(action, finalDiskResult.exceptionOrNull() ?: Exception("Command read failure"))
                    return@withTunnelLock
                }
                if (isSupersededByDisk(finalDiskResult.getOrNull(), baselineCommandId, baselineStopId, baselineStartId)) {
                    return@withTunnelLock
                }
            }

            val currentJob = checkNotNull(coroutineContext[Job])
            val newOpId = commands.adopt(
                expected = expectedOpId,
                operation = currentJob,
                rejectIfPendingStart = true,
                canAccept = {
                    val snap = currentSnapshot()
                    snap.operationId == expectedOpId &&
                        snap.servicePid == expectedPid &&
                        snap.acceptsAlertAction(action, session, activeSessionId())
                },
                onAccepted = onAlertStartAccepted,
            ) ?: return@withTunnelLock

            runAlertStart(newOpId, expectedOpId, finalTarget, failoverTriedIds)
        }
    }

    private suspend fun resolveAndVerifyTarget(
        action: String,
        session: String?,
        expectedOpId: Long,
        expectedPid: Int,
        failoverTriedIds: Set<String>,
        switchSourceProfileId: String? = null,
    ): TargetResolution {
        val libraryResult = withContext(ioDispatcher) { readLibraryWithStamp() }
        if (libraryResult.isFailure) {
            onLibraryReadError(action, libraryResult.exceptionOrNull() ?: Exception("Library read failure"))
            return TargetResolution.StopProcessing
        }
        val library = libraryResult.getOrThrow()
        if (!isRequestStillEligible(action, session, expectedOpId, expectedPid)) {
            return TargetResolution.StopProcessing
        }

        val current = currentSnapshot()
        val targetProfileId = when (action) {
            ConnectionAlerts.RECONNECT -> {
                when (
                    val plan = ReconnectTargetPolicy.resolveAlertReconnect(
                        snapshot = current,
                        expectedSessionId = session,
                        activeSessionId = activeSessionId(),
                        expectedServicePid = expectedPid,
                        profiles = library.profiles,
                        selectedProfileId = library.settings.selectedProfileId,
                    )
                ) {
                    is ReconnectPlan.StartExisting -> plan.targetProfile.id
                    ReconnectPlan.EmptyLibrary -> {
                        onEmptyLibrary()
                        return TargetResolution.StopProcessing
                    }
                    null -> return TargetResolution.StopProcessing
                }
            }

            ConnectionAlerts.SWITCH -> {
                val context = FailoverPingContext(currentPingNetworkType(), library.settings.hy2ViaXray)
                val source = switchSourceProfileId ?: failoverTriedIds.singleOrNull()
                    ?: return TargetResolution.StopProcessing
                val group = FailoverSelector.inSelectedGroup(library.profiles, source)
                val excludedEndpoints = library.profiles
                    .filter { it.id == source || it.id in failoverTriedIds }
                    .mapTo(HashSet()) { it.address.lowercase() to it.port }
                val candidates = group.filterNot { (it.address.lowercase() to it.port) in excludedEndpoints }
                val scorer = loadQualityScorer(library.settings)
                val next = FailoverSelector.pickNextFailoverCandidate(candidates, failoverTriedIds, context, scorer)
                    ?: return TargetResolution.SwitchExhausted(library.settings)
                next.id
            }

            else -> return TargetResolution.StopProcessing
        }

        val outcome = withContext(ioDispatcher) {
            ServiceStartTargetCheck.verifyForAdmission(
                profiles = library.profiles,
                settings = library.settings,
                requestedProfileId = targetProfileId,
                expectedConfigDigest = null,
                libraryStamp = library.stamp,
                resolveTunPolicy = resolveTunPolicy,
            )
        }
        return when (outcome) {
            is ServiceStartVerificationOutcome.Valid -> {
                val target = outcome.target ?: return TargetResolution.StopProcessing
                TargetResolution.Ready(target)
            }
            else -> {
                onTargetRejected(action, outcome)
                TargetResolution.StopProcessing
            }
        }
    }

    private fun commitSwitchExhausted(
        expectedOpId: Long,
        expectedPid: Int,
        session: String?,
        settings: AppSettings,
    ) {
        commands.commit(expectedOpId) {
            val snap = currentSnapshot()
            if (snap.operationId == expectedOpId &&
                snap.servicePid == expectedPid &&
                snap.acceptsAlertAction(ConnectionAlerts.SWITCH, session, activeSessionId())
            ) {
                onSwitchExhausted(settings)
            }
        }
    }

    private fun isRequestStillEligible(
        action: String,
        session: String?,
        expectedOpId: Long,
        expectedPid: Int,
    ): Boolean {
        if (!commands.isCurrent(expectedOpId) || commands.hasPendingStart()) return false
        val snap = currentSnapshot()
        return snap.operationId == expectedOpId &&
            snap.servicePid == expectedPid &&
            snap.acceptsAlertAction(action, session, activeSessionId())
    }

    private fun isSupersededByDisk(
        record: VpnCommandRecord?,
        baselineCommandId: Long,
        baselineStopId: Long,
        baselineStartId: Long,
    ): Boolean {
        if (record == null) return false
        return if (record.isStop) {
            if (baselineCommandId > 0L) record.id >= baselineCommandId else record.id > baselineStopId
        } else {
            if (baselineCommandId > 0L) record.id > baselineCommandId else record.id > baselineStartId
        }
    }
}
