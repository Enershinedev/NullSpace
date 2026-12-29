package com.mirage.vpn.ui

import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStartDispatchResult
import com.mirage.vpn.data.VpnStartStamp
import com.mirage.vpn.vpn.CandidateRejectionReason
import com.mirage.vpn.vpn.CandidateVerificationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Единый координатор подготовки и отправки запуска VPN от намерения пользователя до границы startVpn.
 * Привязан к главному потоку; файловые/системные отправки уходят на [ioDispatcher].
 */
internal class VpnStartCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val captureStopStamp: () -> VpnStartStamp,
    private val isStopStampCurrent: (VpnStartStamp) -> Boolean,
    private val subscribeStop: (() -> Unit) -> (() -> Unit),
    private val currentVpnState: () -> VpnConnectionState,
    private val cancelAutoSelection: () -> Unit,
    private val currentAutomaticStart: () -> AutomaticConnection.Request?,
    private val finishAutomaticStart: (AutomaticConnection.Request) -> Boolean,
    private val awaitSaved: suspend () -> Boolean,
    private val validateTunPolicy: suspend () -> Result<Unit>,
    private val hasNotificationPermission: () -> Boolean,
    private val needsVpnPrepare: () -> Boolean,
    private val launchNotificationPermission: () -> Unit,
    private val launchVpnPermission: () -> Unit,
    private val canShowPermissionPrompt: () -> Boolean = { true },
    private val dispatchStart: suspend (
        profileId: String,
        stamp: VpnStartStamp,
        expectedConfigDigest: String?,
        canCommit: () -> Boolean,
    ) -> VpnStartDispatchResult,
    private val onMessage: (String) -> Unit = {},
    private val onDispatchFailure: (profileId: String, error: Throwable) -> Unit = { _, _ -> },
    private val persistSelectionBeforeStart: (suspend (profileId: String, canCommit: () -> Boolean) -> Boolean)? = null,
    private val resolveProfileConfigDigest: (profileId: String) -> String? = { null },
    private val verifyAutomaticCandidate: ((AutomaticConnection.Request) -> CandidateVerificationResult)? = null,
    private val dispatchStartWithAutomatic: (suspend (
        profileId: String,
        stamp: VpnStartStamp,
        automatic: AutomaticConnection.Request?,
        canCommit: () -> Boolean,
    ) -> VpnStartDispatchResult)? = null,
    private val dispatchStartWithOptions: (suspend (
        profileId: String,
        stamp: VpnStartStamp,
        automatic: AutomaticConnection.Request?,
        allowTunReplacement: Boolean,
        canCommit: () -> Boolean,
    ) -> VpnStartDispatchResult)? = null,
    private val validateTunPolicyWithOptions: (suspend (allowTunReplacement: Boolean) -> Result<Unit>)? = null,
    private val isAutomaticCurrentForCommit: ((AutomaticConnection.Request) -> Boolean)? = null,
    private val currentResetGeneration: () -> Long? = { null },
) {
    private enum class PermissionKind {
        NOTIFICATION,
        VPN,
    }

    private data class StartIntent(
        val generation: Long,
        val profileId: String,
        val automatic: AutomaticConnection.Request?,
        val selectBeforeStart: Boolean,
        val allowTunReplacement: Boolean,
        val initialConfigDigest: String?,
        val stopStamp: VpnStartStamp,
        val startedWithVpn: Boolean,
        var initialResetGeneration: Long? = null,
        var notificationStepHandled: Boolean = false,
    )

    private data class InFlightPermission(
        val generation: Long,
        val kind: PermissionKind,
    )

    private var nextGeneration: Long = 0L
    private var activeIntent: StartIntent? = null

    @Volatile
    private var activeGeneration: Long = 0L

    private var preparationJob: Job? = null
    private var inFlightPermission: InFlightPermission? = null
    private var waitingForPermissionSlot: StartIntent? = null
    private var closed: Boolean = false

    private val unsubscribeStop: () -> Unit = subscribeStop {
        scope.launch {
            val current = activeIntent ?: return@launch
            if (!isStopStampCurrent(current.stopStamp)) {
                invalidateIntent(current)
            }
        }
    }

    fun start(
        profileId: String,
        automatic: AutomaticConnection.Request? = null,
        selectBeforeStart: Boolean = false,
        allowTunReplacement: Boolean = true,
    ): Long {
        if (closed) return 0L
        if (automatic == null) cancelAutoSelection()
        clearActiveIntent()

        val state = currentVpnState()
        val intent = StartIntent(
            generation = ++nextGeneration,
            profileId = profileId,
            automatic = automatic,
            selectBeforeStart = selectBeforeStart,
            allowTunReplacement = allowTunReplacement,
            initialConfigDigest = automatic?.expectedConfigDigest ?: resolveProfileConfigDigest(profileId),
            stopStamp = captureStopStamp(),
            startedWithVpn = state == VpnConnectionState.RUNNING || state == VpnConnectionState.STARTING,
            initialResetGeneration = currentResetGeneration(),
        )
        activeIntent = intent
        activeGeneration = intent.generation

        preparationJob = scope.launch {
            prepare(intent)
        }
        return intent.generation
    }

    fun onLibraryUpdated(resolveDigest: (profileId: String) -> String? = resolveProfileConfigDigest) {
        val current = activeIntent ?: return
        val expectedResetGeneration = current.initialResetGeneration
        if (expectedResetGeneration != null && currentResetGeneration() != expectedResetGeneration) {
            invalidateIntent(current)
            return
        }
        val expected = current.initialConfigDigest ?: return
        val actual = resolveDigest(current.profileId)
        if (actual == null || actual != expected) {
            invalidateIntent(current)
        }
    }

    fun clear() {
        clearActiveIntent()
    }

    fun onVpnStateChanged(state: VpnConnectionState) {
        val current = activeIntent ?: return
        if (current.startedWithVpn &&
            (state == VpnConnectionState.STOPPING || state == VpnConnectionState.STOPPED)
        ) {
            invalidateIntent(current)
        }
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        val inFlight = inFlightPermission?.takeIf { it.kind == PermissionKind.NOTIFICATION } ?: return
        inFlightPermission = null
        val current = activeIntent
        if (current != null && current.generation == inFlight.generation && isCurrent(current)) {
            current.notificationStepHandled = true
            proceedToPermissionsOrDispatch(current)
            return
        }
        resumeQueuedPermissionWaiter()
    }

    fun onVpnPermissionResult(granted: Boolean) {
        val inFlight = inFlightPermission?.takeIf { it.kind == PermissionKind.VPN } ?: return
        inFlightPermission = null
        val current = activeIntent
        if (current != null && current.generation == inFlight.generation && isCurrent(current)) {
            if (granted) {
                commitDispatch(current)
            } else {
                invalidateIntent(current)
                onMessage("Разрешение VPN не предоставлено")
            }
            return
        }
        resumeQueuedPermissionWaiter()
    }

    fun close() {
        closed = true
        unsubscribeStop()
        clearActiveIntent()
        inFlightPermission = null
    }

    private fun isCurrent(intent: StartIntent): Boolean {
        if (closed) return false
        if (activeIntent?.generation != intent.generation) return false
        if (!isStopStampCurrent(intent.stopStamp)) return false
        val expectedResetGeneration = intent.initialResetGeneration
        if (expectedResetGeneration != null && currentResetGeneration() != expectedResetGeneration) return false
        val automatic = intent.automatic
        if (automatic != null && currentAutomaticStart() != automatic) return false
        return true
    }

    private fun isCurrentForCommit(intent: StartIntent): Boolean {
        if (closed || activeGeneration != intent.generation || !isStopStampCurrent(intent.stopStamp)) {
            return false
        }
        val expectedResetGeneration = intent.initialResetGeneration
        if (expectedResetGeneration != null && currentResetGeneration() != expectedResetGeneration) {
            return false
        }
        val automatic = intent.automatic
        if (automatic != null) {
            val checker = isAutomaticCurrentForCommit
            if (checker != null && !checker(automatic)) return false
        }
        return true
    }

    private fun clearActiveIntent() {
        val previous = activeIntent
        activeIntent = null
        activeGeneration = 0L
        waitingForPermissionSlot = null
        preparationJob?.cancel()
        preparationJob = null
        previous?.automatic?.let(finishAutomaticStart)
    }

    private fun invalidateIntent(intent: StartIntent) {
        if (activeIntent?.generation != intent.generation) return
        clearActiveIntent()
    }

    private suspend fun prepare(intent: StartIntent) {
        var handoffToPermissionOrDispatch = false
        try {
            if (!isCurrent(intent)) return
            if (!awaitSaved()) return
            if (!isCurrent(intent)) return
            if (intent.initialResetGeneration == null) {
                intent.initialResetGeneration = currentResetGeneration()
            }
            if (intent.selectBeforeStart && persistSelectionBeforeStart != null) {
                val persisted = persistSelectionBeforeStart.invoke(intent.profileId) {
                    isCurrentForCommit(intent)
                }
                if (!persisted || !isCurrent(intent)) return
            }

            val validation = validateTunPolicyWithOptions?.invoke(intent.allowTunReplacement)
                ?: validateTunPolicy()
            if (!isCurrent(intent)) return
            if (validation.isFailure) {
                onMessage(com.mirage.vpn.vpn.TunPolicy.userErrorMessage(validation.exceptionOrNull()))
                return
            }

            handoffToPermissionOrDispatch = proceedToPermissionsOrDispatch(intent)
        } finally {
            if (!handoffToPermissionOrDispatch && activeIntent?.generation == intent.generation) {
                clearActiveIntent()
            } else if (!handoffToPermissionOrDispatch && intent.automatic != null) {
                finishAutomaticStart(intent.automatic)
            }
        }
    }

    private fun verifyAutomaticOrInvalidate(intent: StartIntent): Boolean {
        val automatic = intent.automatic ?: return true
        val verifier = verifyAutomaticCandidate ?: return true
        val verdict = verifier(automatic)
        if (verdict is CandidateVerificationResult.Rejected) {
            invalidateIntent(intent)
            val msg = if (verdict.reason == CandidateRejectionReason.NETWORK_CHANGED) {
                "Сеть изменилась во время проверки, повторите автовыбор"
            } else {
                "Выбранный сервер изменился, повторите автовыбор"
            }
            onMessage(msg)
            return false
        }
        return true
    }

    private fun proceedToPermissionsOrDispatch(intent: StartIntent): Boolean {
        if (!isCurrent(intent)) return false
        if (!verifyAutomaticOrInvalidate(intent)) return false

        if (!intent.notificationStepHandled && !hasNotificationPermission()) {
            if (!canShowPermissionPrompt()) {
                invalidateIntent(intent)
                return false
            }
            if (inFlightPermission != null) {
                waitingForPermissionSlot = intent
                return true
            }
            return requestPermission(intent, PermissionKind.NOTIFICATION, launchNotificationPermission)
        }

        val needsPermission = try {
            needsVpnPrepare()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            invalidateIntent(intent)
            onMessage("Не удалось проверить разрешение VPN. Повторите попытку.")
            return false
        }
        if (needsPermission) {
            if (!canShowPermissionPrompt()) {
                invalidateIntent(intent)
                return false
            }
            if (inFlightPermission != null) {
                waitingForPermissionSlot = intent
                return true
            }
            return requestPermission(intent, PermissionKind.VPN, launchVpnPermission)
        }

        commitDispatch(intent)
        return true
    }

    private fun requestPermission(intent: StartIntent, kind: PermissionKind, launch: () -> Unit): Boolean {
        val request = InFlightPermission(intent.generation, kind)
        inFlightPermission = request
        return try {
            launch()
            true
        } catch (_: Exception) {
            if (inFlightPermission === request) {
                inFlightPermission = null
                invalidateIntent(intent)
                onMessage("Не удалось открыть запрос разрешения. Повторите попытку.")
                resumeQueuedPermissionWaiter()
            }
            false
        }
    }

    private fun resumeQueuedPermissionWaiter() {
        val waiter = waitingForPermissionSlot ?: return
        waitingForPermissionSlot = null
        if (isCurrent(waiter)) {
            proceedToPermissionsOrDispatch(waiter)
        } else if (activeIntent?.generation == waiter.generation) {
            clearActiveIntent()
        }
    }

    private fun commitDispatch(intent: StartIntent) {
        if (!isCurrent(intent)) {
            invalidateIntent(intent)
            return
        }
        if (!verifyAutomaticOrInvalidate(intent)) return
        val immutableAutomatic = intent.automatic
        preparationJob = scope.launch {
            val result = withContext(ioDispatcher) {
                val optionsDispatcher = dispatchStartWithOptions
                val automaticDispatcher = dispatchStartWithAutomatic
                if (optionsDispatcher != null) {
                    optionsDispatcher(
                        intent.profileId,
                        intent.stopStamp,
                        immutableAutomatic,
                        intent.allowTunReplacement,
                    ) {
                        isCurrentForCommit(intent)
                    }
                } else if (automaticDispatcher != null) {
                    automaticDispatcher(
                        intent.profileId,
                        intent.stopStamp,
                        immutableAutomatic,
                    ) {
                        isCurrentForCommit(intent)
                    }
                } else {
                    dispatchStart(
                        intent.profileId,
                        intent.stopStamp,
                        immutableAutomatic?.expectedConfigDigest,
                    ) {
                        isCurrentForCommit(intent)
                    }
                }
            }
            val stillCurrent = !closed &&
                activeIntent?.generation == intent.generation &&
                isStopStampCurrent(intent.stopStamp)
            if (activeIntent?.generation == intent.generation) {
                activeIntent = null
                activeGeneration = 0L
                waitingForPermissionSlot = null
                preparationJob = null
            }
            intent.automatic?.let(finishAutomaticStart)
            if (stillCurrent && result is VpnStartDispatchResult.Failed) {
                onDispatchFailure(intent.profileId, result.error)
            }
        }
    }
}
