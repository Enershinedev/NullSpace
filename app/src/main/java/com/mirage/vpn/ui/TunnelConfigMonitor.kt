package com.mirage.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EffectiveSplitTunnelConfig
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.vpn.TunPolicyResolution
import com.mirage.vpn.vpn.TunReplacementKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Resolves active split-tunnel package UIDs off the UI thread, discarding stale results.
 * Confined to the main thread for state mutations.
 */
internal class SplitTunnelPolicyMonitor(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val resolvePolicy: (AppSettings) -> TunPolicy,
    private val onResolved: (AppSettings, TunPolicy) -> Unit = { _, _ -> },
) {
    var resolution by mutableStateOf<TunPolicyResolution>(TunPolicyResolution.Pending)
        private set
    var refreshInFlight by mutableStateOf(false)
        private set

    private var currentSettings: AppSettings? = null
    private var currentActiveSplit: EffectiveSplitTunnelConfig? = null
    private var requestGeneration: Long = 0L
    private var resolveJob: Job? = null

    fun onConfirmedSettings(settings: AppSettings, forceRefresh: Boolean = false) {
        currentSettings = settings
        val split = settings.effectiveSplitTunnelConfig()
        val immediate = TunPolicy.resolveImmediateOrNull(settings)
        if (immediate != null) {
            requestGeneration++
            resolveJob?.cancel()
            resolveJob = null
            currentActiveSplit = split
            resolution = immediate
            refreshInFlight = false
            if (immediate is TunPolicyResolution.Resolved) {
                onResolved(settings, immediate.policy)
            }
            return
        }

        val activeSplitChanged = currentActiveSplit != split
        currentActiveSplit = split
        if (activeSplitChanged) {
            resolution = TunPolicyResolution.Pending
        } else if (!forceRefresh) {
            val existing = resolution as? TunPolicyResolution.Resolved
            if (existing != null) {
                val updated = existing.policy.withNetworkSettings(settings)
                resolution = TunPolicyResolution.Resolved(updated)
                onResolved(settings, updated)
                return
            }
        }

        launchResolution(settings)
    }

    fun onResume() {
        val settings = currentSettings ?: return
        onConfirmedSettings(settings, forceRefresh = true)
    }

    fun onPackageChanged(packageName: String?) {
        val settings = currentSettings ?: return
        val split = settings.effectiveSplitTunnelConfig()
        if (split.apps.isEmpty()) return
        val trimmed = packageName?.trim()?.ifBlank { null }
        if (trimmed != null && trimmed !in split.apps) return
        resolution = TunPolicyResolution.Pending
        launchResolution(settings)
    }

    private fun TunPolicy.withNetworkSettings(settings: AppSettings) = copy(
        mtu = settings.effectiveMtu(),
        ipv6 = settings.ipv6Enabled,
        bypassLan = settings.bypassLan,
        dns = settings.canonicalDnsList(),
    )

    private fun launchResolution(settings: AppSettings) {
        val generation = ++requestGeneration
        refreshInFlight = true
        resolveJob?.cancel()
        resolveJob = scope.launch {
            val outcome = try {
                withContext(ioDispatcher) { runCatching { resolvePolicy(settings) } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
            if (generation != requestGeneration) return@launch
            refreshInFlight = false
            outcome.onSuccess { policy ->
                // Same split revision can receive new network settings during a UID refresh.
                val latest = currentSettings ?: return@launch
                val updated = policy.withNetworkSettings(latest)
                resolution = TunPolicyResolution.Resolved(updated)
                onResolved(latest, updated)
            }.onFailure { err ->
                resolution = if (err is IllegalArgumentException && err.message == TunPolicy.EMPTY_INCLUDE_ERROR) {
                    TunPolicyResolution.InvalidInclude(TunPolicy.EMPTY_INCLUDE_ERROR)
                } else {
                    TunPolicyResolution.Failed
                }
            }
        }
    }
}

// Only attribute changes to sections when we have actually matched an applied tc2.
internal class AppliedTunnelSections {
    private data class Match(val digest: String, val policy: TunPolicy, val hy2ViaXray: Boolean)
    private var match by mutableStateOf<Match?>(null)

    fun observe(snapshot: VpnStatusSnapshot, policy: TunPolicy?, hy2ViaXray: Boolean) {
        val digest = snapshot.appliedConfigDigest
        if (snapshot.state == VpnConnectionState.STOPPED || match?.digest != digest) match = null
        if (snapshot.state == VpnConnectionState.RUNNING && snapshot.socksPort > 0 &&
            policy != null && digest != null && match == null &&
            policy.appliedTunnelConfigDigest(hy2ViaXray) == digest
        ) {
            match = Match(digest, policy, hy2ViaXray)
        }
    }

    fun changed(snapshot: VpnStatusSnapshot, resolution: TunPolicyResolution, hy2ViaXray: Boolean): ReconnectSections {
        val applied = match ?: return ReconnectSections()
        if (snapshot.state != VpnConnectionState.RUNNING || snapshot.socksPort <= 0 ||
            snapshot.appliedConfigDigest != applied.digest
        ) return ReconnectSections()
        val current = (resolution as? TunPolicyResolution.Resolved)?.policy ?: return ReconnectSections()
        val previous = applied.policy
        return ReconnectSections(
            network = current.mtu != previous.mtu || current.ipv6 != previous.ipv6 ||
                current.bypassLan != previous.bypassLan || current.dns != previous.dns ||
                hy2ViaXray != applied.hy2ViaXray,
            apps = current.includeOnly != previous.includeOnly || current.apps != previous.apps,
        )
    }

    fun tunReplacementKind(snapshot: VpnStatusSnapshot, resolution: TunPolicyResolution): TunReplacementKind {
        val applied = match ?: return TunReplacementKind.NONE
        if (snapshot.state != VpnConnectionState.RUNNING || snapshot.socksPort <= 0 ||
            snapshot.appliedConfigDigest != applied.digest
        ) return TunReplacementKind.NONE
        val current = (resolution as? TunPolicyResolution.Resolved)?.policy ?: return TunReplacementKind.NONE
        return applied.policy.replacementKindTo(current)
    }
}

data class ReconnectSections(val network: Boolean = false, val apps: Boolean = false)

internal data class LegacySessionBaseline(
    val servicePid: Int,
    val operationId: Long,
    val tunnelIntentDigest: String,
    val resolvedPolicyDigest: String?,
    val profileId: String?,
    val profileDigest: String?,
)

/**
 * Tracks the initial session snapshot for legacy IPC states that omit appliedConfigDigest
 * and/or appliedProfileDigest, using the same canonical tunnel semantics and without sticky flags.
 */
internal class LegacySessionTracker {
    var activeBaseline by mutableStateOf<LegacySessionBaseline?>(null)
        private set
    private var pendingStartBaseline: LegacySessionBaseline? = null

    fun clear() {
        activeBaseline = null
        pendingStartBaseline = null
    }

    fun onVpnState(
        snapshot: VpnStatusSnapshot,
        confirmedSettings: AppSettings,
        profiles: List<VpnProfile>,
        libraryLoaded: Boolean,
        resolvedPolicy: TunPolicy?,
    ) {
        if (snapshot.state == VpnConnectionState.STOPPED) {
            clear()
            return
        }
        val needsLegacy = snapshot.appliedConfigDigest.isNullOrBlank() ||
            snapshot.appliedProfileDigest.isNullOrBlank()
        if (!needsLegacy) {
            clear()
            return
        }
        if (!libraryLoaded) return

        when (snapshot.state) {
            VpnConnectionState.STARTING -> {
                val captured = capture(snapshot, confirmedSettings, profiles, resolvedPolicy)
                val current = activeBaseline
                if (current == null) {
                    activeBaseline = captured
                } else if (pendingStartBaseline?.servicePid != snapshot.servicePid ||
                    pendingStartBaseline?.operationId != snapshot.operationId
                ) {
                    pendingStartBaseline = captured
                }
            }

            VpnConnectionState.RUNNING -> {
                if (snapshot.socksPort > 0) {
                    val current = activeBaseline
                    if (current == null) {
                        activeBaseline = capture(snapshot, confirmedSettings, profiles, resolvedPolicy)
                    } else if (current.servicePid != snapshot.servicePid ||
                        current.operationId != snapshot.operationId
                    ) {
                        val pending = pendingStartBaseline
                        activeBaseline = if (pending != null &&
                            pending.servicePid == snapshot.servicePid &&
                            pending.operationId == snapshot.operationId
                        ) {
                            pending
                        } else {
                            capture(snapshot, confirmedSettings, profiles, resolvedPolicy)
                        }
                        pendingStartBaseline = null
                    }
                } else {
                    // Failed reconnect holding the previous TUN fd keeps the prior baseline.
                    pendingStartBaseline = null
                    if (activeBaseline == null) {
                        activeBaseline = capture(snapshot, confirmedSettings, profiles, resolvedPolicy)
                    }
                }
            }

            VpnConnectionState.STOPPING, VpnConnectionState.STOPPED -> Unit
        }
    }

    fun onLibraryLoaded(
        snapshot: VpnStatusSnapshot,
        confirmedSettings: AppSettings,
        profiles: List<VpnProfile>,
        resolvedPolicy: TunPolicy?,
    ) {
        if (activeBaseline == null) {
            onVpnState(snapshot, confirmedSettings, profiles, libraryLoaded = true, resolvedPolicy = resolvedPolicy)
        }
    }

    fun onResolvedPolicy(confirmedSettings: AppSettings, resolvedPolicy: TunPolicy) {
        val intent = confirmedSettings.tunnelConfigIntentDigest()
        val digest = resolvedPolicy.appliedTunnelConfigDigest(confirmedSettings.hy2ViaXray)
        activeBaseline?.let { base ->
            if (base.resolvedPolicyDigest == null && base.tunnelIntentDigest == intent) {
                activeBaseline = base.copy(resolvedPolicyDigest = digest)
            }
        }
        pendingStartBaseline?.let { pending ->
            if (pending.resolvedPolicyDigest == null && pending.tunnelIntentDigest == intent) {
                pendingStartBaseline = pending.copy(resolvedPolicyDigest = digest)
            }
        }
    }

    fun isTunnelConfigChanged(
        snapshot: VpnStatusSnapshot,
        confirmedSettings: AppSettings,
        resolution: TunPolicyResolution,
    ): Boolean {
        if (snapshot.state != VpnConnectionState.RUNNING || !snapshot.appliedConfigDigest.isNullOrBlank()) {
            return false
        }
        val base = activeBaseline ?: return false
        if (confirmedSettings.tunnelConfigIntentDigest() != base.tunnelIntentDigest) {
            return true
        }
        val expectedResolved = base.resolvedPolicyDigest ?: return false
        return resolution is TunPolicyResolution.Resolved &&
            resolution.policy.appliedTunnelConfigDigest(confirmedSettings.hy2ViaXray) != expectedResolved
    }

    fun isProfileConfigChanged(
        snapshot: VpnStatusSnapshot,
        confirmedSettings: AppSettings,
        profiles: List<VpnProfile>,
    ): Boolean {
        if (snapshot.state != VpnConnectionState.RUNNING || !snapshot.appliedProfileDigest.isNullOrBlank()) {
            return false
        }
        val base = activeBaseline ?: return false
        val activeId = snapshot.profileId ?: base.profileId ?: return false
        val current = profiles.firstOrNull { it.id == activeId } ?: return true
        val expectedDigest = base.profileDigest ?: return false
        return current.connectionConfigDigest(confirmedSettings.hy2ViaXray) != expectedDigest
    }

    private fun capture(
        snapshot: VpnStatusSnapshot,
        confirmedSettings: AppSettings,
        profiles: List<VpnProfile>,
        resolvedPolicy: TunPolicy?,
    ): LegacySessionBaseline {
        val activeProfile = snapshot.profileId?.let { id -> profiles.firstOrNull { it.id == id } }
        return LegacySessionBaseline(
            servicePid = snapshot.servicePid,
            operationId = snapshot.operationId,
            tunnelIntentDigest = confirmedSettings.tunnelConfigIntentDigest(),
            resolvedPolicyDigest = resolvedPolicy?.appliedTunnelConfigDigest(confirmedSettings.hy2ViaXray),
            profileId = snapshot.profileId,
            profileDigest = activeProfile?.connectionConfigDigest(confirmedSettings.hy2ViaXray),
        )
    }
}
