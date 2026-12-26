package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.adaptive.ProfileCapabilities
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.FailoverSelector
import org.json.JSONObject
import java.net.InetAddress

internal data class PlannedCandidate(
    val key: CandidateKey,
    val profileId: String,
    val groupId: String,
    val outer: OuterTransport,
    val endpointKey: String,
    val credentialKey: String,
    val ordinal: Int,
    val expiresElapsedMs: Long? = null,
) {
    override fun toString(): String =
        "PlannedCandidate(key=$key, outer=$outer, ordinal=$ordinal)"
}

internal data class PlannedWave(
    val candidates: List<PlannedCandidate>,
    val nextGroupIndex: Int,
    val passExhausted: Boolean,
    val earliestUnblockAtMs: Long?,
    val anyEligibleInScope: Boolean,
    val failureReason: com.mirage.vpn.data.AdaptiveReason? = null,
)

internal data class PlannerInput(
    val profiles: List<VpnProfile>,
    val groups: List<SubscriptionGroup>,
    val settings: AppSettings,
    val rootProfileId: String,
    val rootGroupId: String,
    val activeProfileId: String,
    val pingContext: FailoverPingContext,
    val nowEpochSec: Long,
    val nowElapsedMs: Long,
    val maxWaveSize: Int = 1,
    val isHeld: Boolean = false,
    val waveIndex: Int = 0,
    val inFlight: Collection<PlannedCandidate> = emptyList(),
    val historyRanks: Map<CandidateKey, Int> = emptyMap(),
    val allowCandidate: (VpnProfile, StrategyId) -> Boolean = { _, _ -> true },
    val effectivePolicy: AdaptiveEffectivePolicy? = null,
    val activeKey: CandidateKey? = null,
)

/**
 * Deterministic, lazy candidate planner.
 * Never compiles full engine plans for 500 profiles; inspects only finalists needed for the wave.
 */
internal object CandidatePlanner {

    fun nextWave(input: PlannerInput, ledger: SearchLedger): PlannedWave {
        val policy = input.effectivePolicy ?: AdaptiveEffectivePolicy.resolve(
            settings = input.settings,
            configuredMaxSlots = input.maxWaveSize,
            nativeHy2GateEnabled = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
        )
        if (!policy.adaptiveRecovery) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = null,
                anyEligibleInScope = false,
                failureReason = com.mirage.vpn.data.AdaptiveReason.POLICY_CHANGED,
            )
        }
        val effectiveSettings = policy.applyTo(input.settings)
        val rawMaxSlots = minOf(input.maxWaveSize, policy.maxProbeSlots).coerceIn(0, 2)
        val availableSlots = (rawMaxSlots - input.inFlight.size).coerceAtLeast(0)
        if (availableSlots == 0) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = null,
                anyEligibleInScope = true,
            )
        }
        val maxSlots = availableSlots
        val groupById = input.groups.associateBy { it.id }

        val activeProfile = input.profiles.firstOrNull { it.id == input.activeProfileId }
        val activeEndpointHost = activeProfile?.address?.let(::normalizeEndpointHost)
        val activeOuter = activeProfile?.let(::cheapOuterTransport) ?: OuterTransport.UNKNOWN
        val activeInspection = if (!input.isHeld && activeProfile != null) {
            ProfileCapabilities.inspect(
                profile = activeProfile,
                settings = effectiveSettings,
                group = groupById[activeProfile.subscriptionId],
                nowEpochSec = input.nowEpochSec,
            ).takeIf { it.eligible }
        } else {
            null
        }
        val activeLiveEndpointKey = activeInspection?.endpointKey
        val activeLiveCredentialKey = activeInspection?.credentialKey

        val allowedGroups = resolveAllowedGroups(
            groups = input.groups,
            rootGroupId = input.rootGroupId,
            otherGroupsEnabled = policy.autoFailoverEnabled && policy.adaptiveOtherGroups,
            nowEpochSec = input.nowEpochSec,
        )
        if (allowedGroups.isEmpty()) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = null,
                anyEligibleInScope = false,
            )
        }

        // Cheaply filter & deduplicate by connection config without parsing rawUri for all 500 profiles.
        val scopedProfiles = buildScopedUniqueProfiles(input, allowedGroups, policy.autoFailoverEnabled)
        if (scopedProfiles.isEmpty()) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = null,
                anyEligibleInScope = false,
            )
        }

        // Stable ordering using exact FailoverSelector comparator.
        val failoverOrdered = FailoverSelector.orderedForFailover(
            profiles = scopedProfiles,
            excludeIds = emptySet(),
            pingContext = input.pingContext,
        )
        if (failoverOrdered.isEmpty()) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = null,
                anyEligibleInScope = false,
            )
        }

        val rankByProfileId = HashMap<String, Int>(failoverOrdered.size)
        failoverOrdered.forEachIndexed { idx, p -> rankByProfileId[p.id] = idx }

        // Group order with round-robin fairness when other groups are enabled.
        val nonRootGroups = allowedGroups.filter { it != input.rootGroupId }
        val groupOrder = buildGroupOrder(
            rootGroupId = input.rootGroupId,
            otherGroups = nonRootGroups,
            waveIndex = input.waveIndex,
            nextGroupIndex = ledger.nextGroupIndex,
            maxSlots = maxSlots,
        )

        val picked = mutableListOf<PlannedCandidate>()
        val usedEndpoints = input.inFlight.mapTo(HashSet()) { it.endpointKey }
        val usedCredentials = input.inFlight.mapTo(HashSet()) { it.credentialKey }
        val inFlightKeys = input.inFlight.mapTo(HashSet()) { it.key }
        var nativeInFlightCount = input.inFlight.count { it.key.engineKind == EngineKind.NATIVE_HY2 }

        var anyEligibleInScope = false
        var anyAttemptedInPass = false
        val blockedKeys = mutableListOf<CandidateKey>()

        fun sortWithinGroup(list: List<VpnProfile>): List<VpnProfile> = list.sortedWith(
            compareBy<VpnProfile>(
                // In HELD mode, put root/active BASE first once.
                { if (input.isHeld && it.id == input.rootProfileId) 0 else 1 },
                // Diversity class: 0 = other endpoint & other known outer, 1 = other endpoint same outer, 2 = UNKNOWN, 3 = same endpoint.
                { diversityClass(it, activeEndpointHost, activeOuter) },
                // History priority within diversity class (lower rank = better; Int.MAX_VALUE = no history).
                { historyRankFor(it, input.settings, input.historyRanks, ledger) },
                // Existing FailoverSelector order (already preserves library position then id).
                { rankByProfileId[it.id] ?: Int.MAX_VALUE },
            ),
        )

        val byGroup = failoverOrdered.groupBy { it.subscriptionId }

        // When 2 slots and other groups exist, try slot 1 from primary group and reserve slot 2 for next other group.
        val slotGroupOrder = if (maxSlots == 2 && nonRootGroups.isNotEmpty()) {
            val secondGroup = nonRootGroups[ledger.nextGroupIndex % nonRootGroups.size]
            listOf(input.rootGroupId, secondGroup) + groupOrder.filter { it != input.rootGroupId && it != secondGroup }
        } else {
            groupOrder
        }

        val strategyOrder = listOf(
            StrategyId.BASE,
            StrategyId.TLS_RECORD_1,
            StrategyId.TCP_WRITE_1,
            StrategyId.TLS_FP_FIREFOX,
            StrategyId.GECKO_XRAY,
            StrategyId.HY2_NO_PARROT,
        )
        val inspectedCache = HashMap<String, List<PlannedCandidate>>()

        fun inspectFinalists(profile: VpnProfile): List<PlannedCandidate> {
            inspectedCache[profile.id]?.let { return it }
            if (!policy.isProfileScopeAllowed(
                    targetProfileId = profile.id,
                    targetGroupId = profile.subscriptionId,
                    activeProfileId = input.activeProfileId,
                    rootGroupId = input.rootGroupId,
                )
            ) {
                inspectedCache[profile.id] = emptyList()
                return emptyList()
            }
            val group = groupById[profile.subscriptionId]
            val inspection = ProfileCapabilities.inspect(profile, effectiveSettings, group, input.nowEpochSec)
            if (!inspection.eligible || StrategyId.BASE !in inspection.allowedStrategies) {
                inspectedCache[profile.id] = emptyList()
                return emptyList()
            }
            val preferredEngine = inspection.preferredEngine ?: run {
                inspectedCache[profile.id] = emptyList()
                return emptyList()
            }
            val fingerprint = AdaptiveHmac.profileFingerprint(profile)
            val needsNativeBase = preferredEngine == EngineKind.XRAY_HY2 &&
                profile.protocol == ProfileProtocol.HYSTERIA2 &&
                fingerprint in ledger.nativeFallbackFingerprints
            val baseEngine = if (needsNativeBase) EngineKind.NATIVE_HY2 else preferredEngine
            val endpointKey = inspection.endpointKey
                ?: AdaptiveHmac.macHex("ep", normalizeEndpointHost(profile.address), profile.port.toString())
            val credentialKey = inspection.credentialKey ?: AdaptiveHmac.macHex("cred_fallback", profile.id)
            val strategiesToConsider = strategyOrder.filter { strategyId ->
                strategyId in inspection.allowedStrategies &&
                    policy.isStrategyAllowed(strategyId, requireAdaptiveRecovery = true)
            }
            val candidates = strategiesToConsider.mapNotNull { strategyId ->
                if (!input.isHeld && profile.id == input.activeProfileId && strategyId == StrategyId.BASE) {
                    return@mapNotNull null
                }
                val engine = when (strategyId) {
                    StrategyId.BASE -> baseEngine
                    else -> ProfileCapabilities.resolveEngineForStrategy(
                        profile = profile,
                        strategy = strategyId,
                        settings = effectiveSettings,
                        preferredEngine = preferredEngine,
                    ) ?: return@mapNotNull null
                }
                if (!policy.isEngineAllowedForStrategy(engine, strategyId)) return@mapNotNull null
                val candidateKey = CandidateKey(
                    fingerprint = fingerprint,
                    strategyId = strategyId,
                    engineKind = engine,
                )
                if (!input.isHeld && input.activeKey != null && candidateKey == input.activeKey) {
                    return@mapNotNull null
                }
                if (!input.allowCandidate(profile, strategyId)) return@mapNotNull null
                PlannedCandidate(
                    key = candidateKey,
                    profileId = profile.id,
                    groupId = profile.subscriptionId,
                    outer = inspection.outerTransport,
                    endpointKey = endpointKey,
                    credentialKey = credentialKey,
                    ordinal = 0,
                )
            }
            inspectedCache[profile.id] = candidates
            return candidates
        }

        fun tryPickFromGroup(groupId: String, limit: Int) {
            val profilesInGroup = byGroup[groupId] ?: return
            val ordered = sortWithinGroup(profilesInGroup)
            var pickedFromGroup = 0
            for (profile in ordered) {
                if (picked.size >= maxSlots || pickedFromGroup >= limit) break
                val candidates = inspectFinalists(profile)
                if (candidates.isEmpty()) continue
                anyEligibleInScope = true

                for (candidate in candidates) {
                    if (picked.size >= maxSlots || pickedFromGroup >= limit) break
                    if (candidate.key in inFlightKeys) continue
                    if (ledger.isBlocked(candidate.key, input.nowElapsedMs)) {
                        blockedKeys.add(candidate.key)
                        continue
                    }
                    if (ledger.isAttemptedThisPass(candidate.key)) {
                        anyAttemptedInPass = true
                        continue
                    }
                    if (!input.isHeld &&
                        candidate.key.strategyId == StrategyId.BASE &&
                        activeLiveEndpointKey != null &&
                        activeLiveCredentialKey != null &&
                        candidate.endpointKey == activeLiveEndpointKey &&
                        candidate.credentialKey == activeLiveCredentialKey
                    ) {
                        continue
                    }
                    if (candidate.endpointKey in usedEndpoints || candidate.credentialKey in usedCredentials) {
                        continue
                    }
                    if (candidate.key.engineKind == EngineKind.NATIVE_HY2 && nativeInFlightCount >= 1) {
                        continue
                    }

                    val numbered = candidate.copy(ordinal = picked.size)
                    picked.add(numbered)
                    usedEndpoints.add(candidate.endpointKey)
                    usedCredentials.add(candidate.credentialKey)
                    if (candidate.key.engineKind == EngineKind.NATIVE_HY2) {
                        nativeInFlightCount++
                    }
                    pickedFromGroup++
                }
            }
        }

        if (maxSlots == 2 && nonRootGroups.isNotEmpty()) {
            // Reserve 1 slot for root group and 1 slot for next other group, then backfill if needed.
            tryPickFromGroup(slotGroupOrder[0], limit = 1)
            tryPickFromGroup(slotGroupOrder[1], limit = 1)
            if (picked.size < maxSlots) {
                for (gid in slotGroupOrder) {
                    if (picked.size >= maxSlots) break
                    tryPickFromGroup(gid, limit = maxSlots - picked.size)
                }
            }
        } else {
            for (gid in slotGroupOrder) {
                if (picked.size >= maxSlots) break
                tryPickFromGroup(gid, limit = maxSlots - picked.size)
            }
        }

        val updatedGroupIndex = if (nonRootGroups.isNotEmpty() && (picked.isNotEmpty() || input.waveIndex > 0)) {
            (ledger.nextGroupIndex + 1) % nonRootGroups.size
        } else {
            ledger.nextGroupIndex
        }

        val passExhausted = picked.isEmpty() && anyEligibleInScope && anyAttemptedInPass
        val earliestUnblock = ledger.earliestPenaltyUnblockAt(blockedKeys, input.nowElapsedMs)

        return PlannedWave(
            candidates = picked,
            nextGroupIndex = updatedGroupIndex,
            passExhausted = passExhausted,
            earliestUnblockAtMs = earliestUnblock,
            anyEligibleInScope = anyEligibleInScope,
        )
    }

    private fun resolveAllowedGroups(
        groups: List<SubscriptionGroup>,
        rootGroupId: String,
        otherGroupsEnabled: Boolean,
        nowEpochSec: Long,
    ): List<String> {
        val valid = groups.filter { g -> g.expireEpochSec <= 0L || nowEpochSec < g.expireEpochSec }
        val validIds = valid.mapTo(LinkedHashSet()) { it.id }
        val result = mutableListOf<String>()
        if (rootGroupId in validIds || (rootGroupId == SubscriptionGroup.MANUAL_GROUP_ID && groups.none { it.id == rootGroupId })) {
            result.add(rootGroupId)
        }
        if (otherGroupsEnabled) {
            for (g in valid) {
                if (g.id != rootGroupId) result.add(g.id)
            }
        }
        return result
    }

    private fun buildScopedUniqueProfiles(
        input: PlannerInput,
        allowedGroups: List<String>,
        autoFailoverEnabled: Boolean,
    ): List<VpnProfile> {
        val allowedGroupSet = allowedGroups.toHashSet()
        val seenConfigs = HashSet<String>()
        val result = mutableListOf<VpnProfile>()

        // If autoFailoverEnabled is false, only active/root profile is allowed (for HELD BASE retry;
        // on live path, active BASE is already tested via control probe, not cold reserve).
        val onlyActiveAllowed = !autoFailoverEnabled

        for (profile in input.profiles) {
            if (profile.subscriptionId !in allowedGroupSet) continue
            if (onlyActiveAllowed && profile.id != input.activeProfileId && profile.id != input.rootProfileId) {
                continue
            }
            if (!input.isHeld && profile.id == input.activeProfileId) {
                continue
            }
            val configSig = "${profile.protocol.name}|${profile.address.trim().lowercase()}|${profile.port}|${profile.configJson}"
            if (!seenConfigs.add(configSig)) continue
            result.add(profile)
        }
        return result
    }

    private fun buildGroupOrder(
        rootGroupId: String,
        otherGroups: List<String>,
        waveIndex: Int,
        nextGroupIndex: Int,
        maxSlots: Int,
    ): List<String> {
        if (otherGroups.isEmpty()) return listOf(rootGroupId)
        val rotated = List(otherGroups.size) { i ->
            otherGroups[(nextGroupIndex + i) % otherGroups.size]
        }
        // Wave 0 starts with root group. For 1-slot waves after wave 0, alternate to next other group first.
        return if (maxSlots == 1 && waveIndex > 0) {
            listOf(rotated.first(), rootGroupId) + rotated.drop(1)
        } else {
            listOf(rootGroupId) + rotated
        }
    }

    private fun diversityClass(
        profile: VpnProfile,
        activeEndpointHost: String?,
        activeOuter: OuterTransport,
    ): Int {
        val outer = cheapOuterTransport(profile)
        val host = normalizeEndpointHost(profile.address)
        val differentEndpoint = activeEndpointHost == null || host != activeEndpointHost
        return when {
            outer == OuterTransport.UNKNOWN -> 2
            !differentEndpoint -> 3
            activeOuter != OuterTransport.UNKNOWN && outer != activeOuter -> 0
            else -> 1
        }
    }

    private fun historyRankFor(
        profile: VpnProfile,
        settings: AppSettings,
        historyRanks: Map<CandidateKey, Int>,
        ledger: SearchLedger,
    ): Int {
        if (historyRanks.isEmpty()) return Int.MAX_VALUE
        val fp = AdaptiveHmac.profileFingerprint(profile)
        val engine = when {
            profile.protocol != ProfileProtocol.HYSTERIA2 -> EngineKind.XRAY
            CandidateProbePool.shouldRouteDirectlyToNativeHy2(profile, settings) -> EngineKind.NATIVE_HY2
            fp in ledger.nativeFallbackFingerprints -> EngineKind.NATIVE_HY2
            settings.hy2ViaXray -> EngineKind.XRAY_HY2
            else -> EngineKind.NATIVE_HY2
        }
        return historyRanks[CandidateKey(fp, StrategyId.BASE, engine)] ?: Int.MAX_VALUE
    }

    private fun cheapOuterTransport(profile: VpnProfile): OuterTransport = when (profile.protocol) {
        ProfileProtocol.HYSTERIA2 -> OuterTransport.QUIC_UDP
        ProfileProtocol.SHADOWSOCKS -> OuterTransport.TCP
        ProfileProtocol.XRAY_JSON -> OuterTransport.UNKNOWN
        ProfileProtocol.VLESS, ProfileProtocol.VMESS, ProfileProtocol.TROJAN -> {
            val network = runCatching {
                JSONObject(profile.configJson)
                    .optJSONArray("outbounds")
                    ?.optJSONObject(0)
                    ?.optJSONObject("streamSettings")
                    ?.optString("network", "tcp")
                    ?.lowercase()
            }.getOrNull()
            when (network) {
                "tcp", "raw", "ws", "grpc", "httpupgrade", "" -> OuterTransport.TCP
                else -> OuterTransport.UNKNOWN
            }
        }
    }

    internal fun normalizeEndpointHost(address: String): String {
        val trimmed = address.trim().removePrefix("[").removeSuffix("]").lowercase()
        if (':' in trimmed) {
            val bytes = runCatching { InetAddress.getByName(trimmed).address }.getOrNull()
            if (bytes != null) return bytes.joinToString("") { "%02x".format(it) }
        }
        return trimmed
    }
}
