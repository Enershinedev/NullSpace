package com.mirage.vpn.data

import com.mirage.vpn.parser.NetworkValidators
import com.mirage.vpn.parser.ProfileConfigValidator
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.parser.SubscriptionMetadata
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URL

internal object LibraryJsonCodec {

    fun readJsonObject(text: String): JSONObject {
        val tokenizer = JSONTokener(text)
        val obj = tokenizer.nextValue() as? JSONObject
        if (obj == null || tokenizer.nextClean() != '\u0000') throw JSONException("Ожидается один объект JSON")
        return obj
    }

    fun serializeSettings(s: AppSettings, includeRuntimeTimestamps: Boolean): JSONObject {
        val clamped = s.copy(
            mtu = s.mtu.coerceIn(1200, 1500),
            autoUpdateIntervalMinutes = s.autoUpdateIntervalMinutes.coerceIn(15, 7 * 24 * 60),
            autoUpdateDailyHour = s.autoUpdateDailyHour.coerceIn(0, 23),
            autoUpdateDailyMinute = s.autoUpdateDailyMinute.coerceIn(0, 59),
            accent = s.accent.coerceIn(0, 3),
        )
        val json = JSONObject()
            .put("mtu", clamped.mtu)
            .put("dnsServer", clamped.dnsServer)
            .put("dnsCustomSet", clamped.dnsCustomSet)
            .put("ipv6Enabled", clamped.ipv6Enabled)
            .put("bypassLan", clamped.bypassLan)
            .put("hy2ViaXray", clamped.hy2ViaXray)
            .put("splitTunnelEnabled", clamped.splitTunnelEnabled)
            .put("excludedApps", JSONArray(clamped.excludedApps.toList()))
            .put("splitTunnelMode", clamped.splitTunnelMode.name)
            .put("allowedApps", JSONArray(clamped.allowedApps.toList()))
            .put("autoConnectOnBoot", clamped.autoConnectOnBoot)
            .put("monitorEnabled", clamped.monitorEnabled)
            .put("notifyLoss", clamped.notifyLoss)
            .put("notifyRecovery", clamped.notifyRecovery)
            .put("checkIntervalSec", clamped.checkIntervalSec)
            .put("adaptiveMonitoring", clamped.adaptiveMonitoring)
            .put("qualityDiagnosticsEnabled", clamped.qualityDiagnosticsEnabled)
            .put("autoFailoverEnabled", clamped.autoFailoverEnabled)
            .put("selectedProfileId", clamped.selectedProfileId ?: "")
            .put("favoritesCollapsed", clamped.favoritesCollapsed)
            .put("autoUpdateEnabled", clamped.autoUpdateEnabled)
            .put("autoUpdateMode", clamped.autoUpdateMode.name)
            .put("autoUpdateIntervalMinutes", clamped.autoUpdateIntervalMinutes)
            .put("autoUpdateDailyHour", clamped.autoUpdateDailyHour)
            .put("autoUpdateDailyMinute", clamped.autoUpdateDailyMinute)
            .put("accent", clamped.accent)
            .put("amoled", clamped.amoled)
            .put("reduceMotion", clamped.reduceMotion)
            .put("selectionMode", clamped.selectionMode.name)
            .put("autoSelectGroupId", clamped.autoSelectGroupId ?: "")
        if (includeRuntimeTimestamps) {
            json.put("lastAutoUpdateMs", clamped.lastAutoUpdateMs)
            json.put("nextAutoUpdateMs", clamped.nextAutoUpdateMs)
            json.put("adaptiveRecovery", clamped.adaptiveRecovery)
            json.put("adaptiveRemember", clamped.adaptiveRemember)
            json.put("adaptiveOtherGroups", clamped.adaptiveOtherGroups)
            json.put("adaptiveCarrierHint", clamped.adaptiveCarrierHint)
            json.put("adaptiveExperiments", clamped.adaptiveExperiments)
            json.put("adaptiveConsentVersion", clamped.adaptiveConsentVersion.coerceAtLeast(0))
            json.put("adaptiveDualSlotConsent", clamped.adaptiveDualSlotConsent)
            json.put("adaptiveAutoNativeHy2Consent", clamped.adaptiveAutoNativeHy2Consent)
            json.put("adaptiveExperimentsConsent", clamped.adaptiveExperimentsConsent)
            json.put("adaptiveResetGeneration", clamped.adaptiveResetGeneration.coerceAtLeast(0L))
        }
        return json
    }

    fun inferLegacySplitTunnelEnabled(
        mode: SplitTunnelMode,
        excludedApps: Set<String>,
    ): Boolean = mode == SplitTunnelMode.INCLUDE || excludedApps.isNotEmpty()

    fun parseSettings(
        obj: JSONObject?,
        migrateLegacyDefaultDns: Boolean,
        includeRuntimeTimestamps: Boolean,
        fromBackup: Boolean = false,
        strictSplitTunnel: Boolean = false,
        requireExplicitSplitTunnelEnabled: Boolean = false,
    ): Pair<AppSettings, Boolean> {
        if (obj == null) return AppSettings() to false
        if (fromBackup) {
            return parseBackupSettings(
                obj = obj,
                includeRuntimeTimestamps = includeRuntimeTimestamps,
                requireExplicitSplitTunnelEnabled = requireExplicitSplitTunnelEnabled,
            ) to false
        }
        val splitTunnel = parseSplitTunnel(
            obj = obj,
            strict = strictSplitTunnel,
            requireExplicitEnabled = requireExplicitSplitTunnelEnabled,
        )
        val rawDns = obj.optString("dnsServer", NetworkValidators.DEFAULT_DNS_STRING)
            .ifBlank { NetworkValidators.DEFAULT_DNS_STRING }
        val hasCustomFlag = obj.has("dnsCustomSet")
        val shouldMigrateDns = migrateLegacyDefaultDns && !hasCustomFlag && rawDns.trim() == "1.1.1.1"
        val effectiveDns = if (shouldMigrateDns) NetworkValidators.DEFAULT_DNS_STRING else rawDns
        val effectiveCustomDns = when {
            hasCustomFlag -> obj.optBoolean("dnsCustomSet", false)
            migrateLegacyDefaultDns -> !shouldMigrateDns && rawDns.trim() != NetworkValidators.DEFAULT_DNS_STRING
            else -> false
        }
        val updateMode = runCatching {
            AutoUpdateMode.valueOf(obj.optString("autoUpdateMode", AutoUpdateMode.INTERVAL.name))
        }.getOrDefault(AutoUpdateMode.INTERVAL)

        val rawConsentVersion = if (includeRuntimeTimestamps) {
            strictExactInt(obj, "adaptiveConsentVersion", 0)
        } else {
            0
        }
        val consentVersionValid = rawConsentVersion == ADAPTIVE_CONSENT_SCHEMA_VERSION
        val settings = AppSettings(
            mtu = obj.optInt("mtu", 1240).coerceIn(1200, 1500),
            dnsServer = effectiveDns,
            dnsCustomSet = effectiveCustomDns,
            ipv6Enabled = obj.optBoolean("ipv6Enabled", false),
            bypassLan = obj.optBoolean("bypassLan", true),
            hy2ViaXray = obj.optBoolean("hy2ViaXray", true),
            splitTunnelEnabled = splitTunnel.enabled,
            excludedApps = splitTunnel.excludedApps,
            splitTunnelMode = splitTunnel.mode,
            allowedApps = splitTunnel.allowedApps,
            autoConnectOnBoot = obj.optBoolean("autoConnectOnBoot", false),
            monitorEnabled = obj.optBoolean("monitorEnabled", true),
            notifyLoss = obj.optBoolean("notifyLoss", true),
            notifyRecovery = obj.optBoolean("notifyRecovery", true),
            checkIntervalSec = obj.optInt("checkIntervalSec", 15).takeIf { it in checkIntervals } ?: 15,
            adaptiveMonitoring = obj.optBoolean("adaptiveMonitoring", false),
            qualityDiagnosticsEnabled = obj.optBoolean("qualityDiagnosticsEnabled", false),
            autoFailoverEnabled = obj.optBoolean("autoFailoverEnabled", false),
            adaptiveRecovery = if (includeRuntimeTimestamps) strictBoolean(obj, "adaptiveRecovery", false) else false,
            adaptiveRemember = if (includeRuntimeTimestamps) strictBoolean(obj, "adaptiveRemember", true) else true,
            adaptiveOtherGroups = if (includeRuntimeTimestamps) strictBoolean(obj, "adaptiveOtherGroups", false) else false,
            adaptiveCarrierHint = if (includeRuntimeTimestamps) strictBoolean(obj, "adaptiveCarrierHint", false) else false,
            adaptiveExperiments = if (includeRuntimeTimestamps) strictBoolean(obj, "adaptiveExperiments", false) else false,
            adaptiveConsentVersion = if (consentVersionValid) ADAPTIVE_CONSENT_SCHEMA_VERSION else 0,
            adaptiveDualSlotConsent = consentVersionValid && strictBoolean(obj, "adaptiveDualSlotConsent", false),
            adaptiveAutoNativeHy2Consent = consentVersionValid && strictBoolean(obj, "adaptiveAutoNativeHy2Consent", false),
            adaptiveExperimentsConsent = consentVersionValid && strictBoolean(obj, "adaptiveExperimentsConsent", false),
            adaptiveResetGeneration = if (includeRuntimeTimestamps) strictNonNegativeLong(obj, "adaptiveResetGeneration", 0L) else 0L,
            selectedProfileId = obj.optString("selectedProfileId", "").ifBlank { null },
            favoritesCollapsed = obj.optBoolean("favoritesCollapsed", false),
            autoUpdateEnabled = obj.optBoolean("autoUpdateEnabled", false),
            autoUpdateMode = updateMode,
            autoUpdateIntervalMinutes = obj.optInt("autoUpdateIntervalMinutes", 360).coerceIn(15, 7 * 24 * 60),
            autoUpdateDailyHour = obj.optInt("autoUpdateDailyHour", 4).coerceIn(0, 23),
            autoUpdateDailyMinute = obj.optInt("autoUpdateDailyMinute", 0).coerceIn(0, 59),
            lastAutoUpdateMs = if (includeRuntimeTimestamps) obj.optLong("lastAutoUpdateMs", 0L) else 0L,
            nextAutoUpdateMs = if (includeRuntimeTimestamps) obj.optLong("nextAutoUpdateMs", 0L) else 0L,
            accent = obj.optInt("accent", 0).coerceIn(0, 3),
            amoled = obj.optBoolean("amoled", false),
            reduceMotion = obj.optBoolean("reduceMotion", false),
            selectionMode = runCatching {
                ServerSelectionMode.valueOf(obj.optString("selectionMode", ServerSelectionMode.MANUAL.name))
            }.getOrDefault(ServerSelectionMode.MANUAL),
            autoSelectGroupId = (obj.opt("autoSelectGroupId") as? String)?.trim()?.ifBlank { null },
        )
        return settings to shouldMigrateDns
    }

    fun serializeSubscriptions(groups: List<SubscriptionGroup>): JSONArray {
        val arr = JSONArray()
        for (g in groups) {
            arr.put(
                JSONObject()
                    .put("id", g.id)
                    .put("name", g.name)
                    .put("url", g.url)
                    .put("isManual", g.isManual)
                    .put("explicitCounters", true)
                    .put("announcement", g.provider.announcement.ifEmpty { null })
                    .put("announcementUrl", g.provider.announcementUrl)
                    .put("supportUrl", g.provider.supportUrl)
                    .put("webPageUrl", g.provider.webPageUrl)
                    .put("uploadBytes", g.uploadBytes)
                    .put("downloadBytes", g.downloadBytes)
                    .put("totalBytes", g.totalBytes)
                    .put("expireEpochSec", g.expireEpochSec)
                    .put("updateIntervalHours", g.updateIntervalHours)
                    .put("lastUpdatedMs", g.lastUpdatedMs)
                    .put("isCollapsed", g.isCollapsed)
                    .put("isFavorite", g.isFavorite)
                    .put("sortMode", g.sortMode.name)
                    .put("customName", g.customName),
            )
        }
        return arr
    }

    // Older builds wrote 0 even when the provider did not send a counter.
    internal fun readCounter(obj: JSONObject, field: String): Long? =
        obj.opt(field)?.toString()?.toLongOrNull()?.takeIf {
            it > 0L || (it == 0L && obj.optBoolean("explicitCounters", false))
        }

    private fun readProvider(obj: JSONObject) = ProviderDetails(
        announcement = SubscriptionMetadata.clean(
            obj.opt("announcement") as? String ?: "", SubscriptionMetadata.MAX_ANNOUNCEMENT,
        ),
        announcementUrl = SubscriptionMetadata.safeLink(obj.opt("announcementUrl") as? String),
        supportUrl = SubscriptionMetadata.safeLink(obj.opt("supportUrl") as? String),
        webPageUrl = SubscriptionMetadata.safeLink(obj.opt("webPageUrl") as? String),
    )

    fun parseSubscriptions(arr: JSONArray, fromBackup: Boolean = false): List<SubscriptionGroup> =
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val label = "Группа №${i + 1}"
                val obj = readEntry(arr, i, fromBackup, label)
                val id = if (fromBackup) requiredText(obj, "id", label) else obj.getString("id")
                val isManual = if (fromBackup) {
                    validateBackupGroup(obj, id, label)
                } else obj.optBoolean("isManual", false)
                val sortMode = runCatching {
                    ServerSortMode.valueOf(obj.optString("sortMode", ServerSortMode.DEFAULT.name))
                }.getOrDefault(ServerSortMode.DEFAULT)
                add(
                    SubscriptionGroup(
                        id = id,
                        name = obj.optString("name", "Подписка").ifBlank { "Подписка" },
                        url = obj.optString("url", ""),
                        isManual = isManual,
                        provider = if (isManual) ProviderDetails() else readProvider(obj),
                        uploadBytes = readCounter(obj, "uploadBytes"),
                        downloadBytes = readCounter(obj, "downloadBytes"),
                        totalBytes = obj.optLong("totalBytes", 0L),
                        expireEpochSec = obj.optLong("expireEpochSec", 0L),
                        updateIntervalHours = obj.optInt("updateIntervalHours", 0),
                        lastUpdatedMs = obj.optLong("lastUpdatedMs", 0L),
                        isCollapsed = obj.optBoolean("isCollapsed", false),
                        isFavorite = obj.optBoolean("isFavorite", false),
                        sortMode = sortMode,
                        customName = obj.optBoolean("customName", false),
                    ),
                )
            }
        }

    fun serializeProfiles(profiles: List<VpnProfile>): JSONArray {
        val arr = JSONArray()
        for (p in profiles) {
            val obj = JSONObject()
                .put("id", p.id)
                .put("name", p.name)
                .put("protocol", p.protocol.name)
                .put("address", p.address)
                .put("port", p.port)
                .put("rawUri", p.rawUri)
                .put("configJson", p.configJson)
                .put("subscriptionId", p.subscriptionId)
                .put("isFavorite", p.isFavorite)
                .put("pingStatus", p.pingStatus.name)
                .put("lastPingError", p.lastPingError ?: "")
                .put("originalOrder", p.originalOrder)
                .put("dedupKey", p.dedupKey)
                .put("customName", p.customName)
            if (p.latencyMs != null) {
                obj.put("latencyMs", p.latencyMs)
            } else {
                obj.put("latencyMs", JSONObject.NULL)
            }
            p.pingMeasurement?.let { measurement ->
                obj.put("pingMeasurement", JSONObject()
                    .put("measuredAtMs", measurement.measuredAtMs)
                    .put("networkType", measurement.networkType?.name)
                    .put("engine", measurement.engine?.name)
                    .put("hy2ViaXray", measurement.hy2ViaXray)
                    .put("method", measurement.method?.name))
            }
            arr.put(obj)
        }
        return arr
    }

    fun parseProfiles(arr: JSONArray, fromBackup: Boolean = false): List<VpnProfile> =
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val label = "Профиль №${i + 1}"
                val obj = readEntry(arr, i, fromBackup, label)
                val id = if (fromBackup) requiredText(obj, "id", label) else obj.getString("id")
                val name = if (fromBackup) requiredText(obj, "name", label) else obj.getString("name")
                val configJson = if (fromBackup) requiredText(obj, "configJson", label) else obj.getString("configJson")
                val proto = if (fromBackup) {
                    validateBackupProfile(obj, configJson, label)
                } else {
                    runCatching { ProfileProtocol.valueOf(obj.getString("protocol")) }
                        .getOrDefault(ProfileProtocol.XRAY_JSON)
                }
                val latency = if (obj.has("latencyMs") && !obj.isNull("latencyMs")) {
                    if (fromBackup) obj.optLong("latencyMs", -1L).takeIf { it >= 0L } else obj.getLong("latencyMs")
                } else {
                    null
                }
                val pingStatus = runCatching {
                    val saved = obj.optString("pingStatus", "")
                    if (saved == "UNREACHABLE") PingStatus.INCONCLUSIVE else PingStatus.valueOf(saved)
                }.getOrElse {
                    if (latency != null && latency >= 0L) PingStatus.REACHABLE else PingStatus.UNTESTED
                }
                val rawUri = obj.optString("rawUri", "")
                val dedupKey = obj.optString("dedupKey", "").ifBlank {
                    ShareLinkParsers.canonicalDedupKey(rawUri, configJson)
                }
                val customName = if (fromBackup && obj.has("customName")) {
                    requireNotNull(obj.opt("customName") as? Boolean) { "$label: повреждено поле customName" }
                } else {
                    obj.optBoolean("customName", false)
                }
                add(
                    VpnProfile(
                        id = id,
                        name = name,
                        protocol = proto,
                        address = obj.optString("address", ""),
                        port = obj.optInt("port", 0),
                        rawUri = rawUri,
                        configJson = configJson,
                        latencyMs = latency.takeUnless { pingStatus == PingStatus.INCONCLUSIVE || pingStatus == PingStatus.CONFIG_ERROR },
                        subscriptionId = obj.optString("subscriptionId", SubscriptionGroup.MANUAL_GROUP_ID)
                            .ifBlank { SubscriptionGroup.MANUAL_GROUP_ID },
                        isFavorite = obj.optBoolean("isFavorite", false),
                        pingStatus = pingStatus,
                        lastPingError = obj.optString("lastPingError", "").ifBlank { null },
                        originalOrder = obj.optInt("originalOrder", i),
                        dedupKey = dedupKey,
                        pingMeasurement = obj.optJSONObject("pingMeasurement")?.let(::parsePingMeasurement),
                        customName = customName,
                    ),
                )
            }
        }

    private fun readEntry(arr: JSONArray, index: Int, fromBackup: Boolean, label: String): JSONObject {
        if (!fromBackup) return arr.getJSONObject(index)
        return requireNotNull(arr.optJSONObject(index)) { "$label: ожидается объект" }
    }

    private fun requiredText(obj: JSONObject, field: String, label: String): String =
        requireNotNull((obj.opt(field) as? String)?.takeIf { it.isNotBlank() }) {
            "$label: отсутствует или повреждено поле $field"
        }

    private fun validateBackupGroup(obj: JSONObject, id: String, label: String): Boolean {
        requiredText(obj, "name", label)
        val isManualId = id == SubscriptionGroup.MANUAL_GROUP_ID
        val isManual = if (obj.has("isManual")) {
            requireNotNull(obj.opt("isManual") as? Boolean) { "$label: повреждено поле isManual" }
        } else isManualId
        require(isManual == isManualId) { "$label: некорректный идентификатор ручной группы" }

        val url = obj.opt("url")
        val hasNoUrl = !obj.has("url") || (url is String && url.isBlank())
        // A title-only subscription can come from the old single-subscription storage.
        if (isManual || (id == "sub_legacy" && hasNoUrl)) {
            require(hasNoUrl) { "$label: некорректный адрес ручной группы" }
        } else {
            val text = requiredText(obj, "url", label)
            val parsed = runCatching { URL(text.trim()) }.getOrNull()
            require(parsed != null && (parsed.protocol == "https" || parsed.protocol == "http") &&
                parsed.host.isNotBlank() && parsed.host.none(Char::isWhitespace)) {
                "$label: некорректный адрес подписки"
            }
        }
        return isManual
    }

    private fun validateBackupProfile(obj: JSONObject, configJson: String, label: String): ProfileProtocol {
        require(!obj.has("subscriptionId") || obj.opt("subscriptionId") is String) {
            "$label: повреждено поле subscriptionId"
        }
        val resolved = if (!obj.has("protocol")) {
            ProfileProtocol.XRAY_JSON
        } else {
            val protocol = requiredText(obj, "protocol", label)
            requireNotNull(ProfileProtocol.entries.firstOrNull { it.name == protocol }) {
                "$label: неизвестный протокол"
            }
        }
        ProfileConfigValidator.validate(resolved, configJson, label)
        return resolved
    }

    private fun parsePingMeasurement(obj: JSONObject): PingMeasurement? {
        val measuredAtMs = obj.optLong("measuredAtMs", 0).takeIf { it > 0 } ?: return null
        val networkType = PingNetworkType.entries.firstOrNull { it.name == obj.optString("networkType") }
        val engine = PingEngine.entries.firstOrNull { it.name == obj.optString("engine") }
        val method = PingMethod.entries.firstOrNull { it.name == obj.optString("method") }
        return PingMeasurement(measuredAtMs, networkType, engine, obj.opt("hy2ViaXray") as? Boolean, method)
    }

    fun serializeVpnState(snapshot: VpnStatusSnapshot): JSONObject = JSONObject()
        .put("state", snapshot.state.name)
        .put("profileId", snapshot.profileId ?: "")
        .put("profileName", snapshot.profileName)
        .put("engineName", snapshot.engineName)
        .put("mtu", snapshot.mtu)
        .put("socksPort", snapshot.socksPort)
        .put("errorMessage", snapshot.errorMessage ?: "")
        .put("connectedSinceMs", snapshot.connectedSinceMs)
        .put("servicePid", snapshot.servicePid)
        .put("updatedAtMs", snapshot.updatedAtMs)
        .put("operationId", snapshot.operationId)
        .put("commandId", snapshot.commandId)
        .put("alwaysOn", snapshot.alwaysOn)
        .put("lockdown", snapshot.lockdown)
        .put("networkNotice", snapshot.networkNotice)
        .put("health", snapshot.health.name)
        .put("diagnosticState", snapshot.diagnosticStateName ?: "")
        .put("failoverActive", snapshot.failoverActive)
        .put("adaptiveActive", snapshot.adaptiveActive)
        .put("adaptivePhase", snapshot.adaptivePhase.name)
        .put("adaptiveReason", snapshot.adaptiveReason.name)
        .put("strategy", snapshot.strategy.name)
        .put("attemptCount", snapshot.attemptCount.coerceAtLeast(0))
        .put("nextRetryAtElapsedMs", snapshot.nextRetryAtElapsedMs.coerceAtLeast(0L))
        .put("trafficHeld", snapshot.trafficHeld)
        .put("appliedConfigDigest", snapshot.appliedConfigDigest ?: "")
        .put("appliedProfileDigest", snapshot.appliedProfileDigest ?: "")

    fun parseVpnState(json: JSONObject, strict: Boolean = false): VpnStatusSnapshot {
        val state = VpnConnectionState.valueOf(json.getString("state"))
        if (strict) {
            validateVpnStateSessionFields(json, state)
        }
        val rawPhase = if (json.has("adaptivePhase") && !json.isNull("adaptivePhase")) {
            json.opt("adaptivePhase") as? String
        } else null
        val parsedPhase = if (rawPhase != null) AdaptivePhase.parseOrNull(rawPhase) else AdaptivePhase.OFF
        val rawStrategy = if (json.has("strategy") && !json.isNull("strategy")) {
            json.opt("strategy") as? String
        } else null
        val parsedStrategy = if (rawStrategy != null) StrategyId.parseOrNull(rawStrategy) else StrategyId.BASE
        val rawReason = if (json.has("adaptiveReason") && !json.isNull("adaptiveReason")) {
            json.opt("adaptiveReason") as? String
        } else null
        val parsedReason = if (rawReason != null) AdaptiveReason.parseOrNull(rawReason) else AdaptiveReason.NONE

        val unknownAdaptive = parsedPhase == null || parsedStrategy == null
        val effectivePhase = if (unknownAdaptive) AdaptivePhase.OFF else parsedPhase
        val effectiveStrategy = if (unknownAdaptive) StrategyId.BASE else parsedStrategy
        val effectiveReason = parsedReason ?: AdaptiveReason.NONE
        val effectiveActive = if (unknownAdaptive) false else strictBoolean(json, "adaptiveActive", false)
        val effectiveAttemptCount = if (unknownAdaptive) 0 else strictNonNegativeInt(json, "attemptCount", 0)
        val effectiveNextRetry = if (unknownAdaptive) 0L else strictNonNegativeLong(json, "nextRetryAtElapsedMs", 0L)
        val effectiveTrafficHeld = strictBoolean(json, "trafficHeld", false)
        val health = ConnectionHealth.parse(json.optString("health"))

        return VpnStatusSnapshot(
            state = state,
            profileId = json.optString("profileId", "").ifBlank { null },
            profileName = json.optString("profileName", ""),
            engineName = json.optString("engineName", ""),
            mtu = json.optInt("mtu", 1240),
            socksPort = if (state == VpnConnectionState.RUNNING) json.optInt("socksPort", 0) else 0,
            errorMessage = json.optString("errorMessage", "").ifBlank { null },
            connectedSinceMs = json.optLong("connectedSinceMs", 0L),
            servicePid = json.optInt("servicePid", 0),
            updatedAtMs = json.optLong("updatedAtMs", 0L),
            operationId = json.optLong("operationId", 0L),
            commandId = json.optLong("commandId", 0L),
            alwaysOn = json.optBoolean("alwaysOn"),
            lockdown = json.optBoolean("lockdown"),
            networkNotice = json.optString("networkNotice"),
            health = if (unknownAdaptive && (health == ConnectionHealth.HEALTHY || health == ConnectionHealth.RESTORED)) {
                ConnectionHealth.CHECKING
            } else health,
            failoverActive = json.optBoolean("failoverActive"),
            adaptiveActive = effectiveActive,
            adaptivePhase = effectivePhase,
            adaptiveReason = effectiveReason,
            strategy = effectiveStrategy,
            attemptCount = effectiveAttemptCount,
            nextRetryAtElapsedMs = effectiveNextRetry,
            trafficHeld = effectiveTrafficHeld,
            appliedConfigDigest = optionalNonBlankString(json, "appliedConfigDigest"),
            appliedProfileDigest = optionalNonBlankString(json, "appliedProfileDigest"),
            diagnosticStateName = optionalNonBlankString(json, "diagnosticState"),
        )
    }

    private fun optionalNonBlankString(json: JSONObject, key: String): String? =
        if (!json.has(key) || json.isNull(key)) null else (json.opt(key) as? String)?.trim()?.ifBlank { null }

    private fun validateVpnStateSessionFields(json: JSONObject, state: VpnConnectionState) {
        val active = state == VpnConnectionState.RUNNING || state == VpnConnectionState.STARTING
        val servicePid = parseOptionalExactLong(json, "servicePid")
        if (servicePid != null && (servicePid < 0L || servicePid > Int.MAX_VALUE.toLong())) {
            throw IllegalArgumentException("Повреждено поле servicePid")
        }
        val operationId = parseOptionalExactLong(json, "operationId")
        if (operationId != null && operationId < 0L) {
            throw IllegalArgumentException("Повреждено поле operationId")
        }
        val commandId = parseOptionalExactLong(json, "commandId")
        if (commandId != null && commandId < 0L) {
            throw IllegalArgumentException("Повреждено поле commandId")
        }
        val profileId = if (json.has("profileId") && !json.isNull("profileId")) {
            json.opt("profileId") as? String
                ?: throw IllegalArgumentException("Повреждено поле profileId")
        } else {
            null
        }
        if (active) {
            if (profileId.isNullOrBlank() ||
                servicePid == null || servicePid <= 0L ||
                operationId == null || operationId <= 0L ||
                commandId == null || commandId < 0L
            ) {
                throw IllegalArgumentException("Повреждён снимок активной сессии")
            }
        }
    }

    private fun parseOptionalExactLong(obj: JSONObject, key: String): Long? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return when (val v = obj.opt(key)) {
            is Int -> v.toLong()
            is Long -> v
            else -> throw IllegalArgumentException("Повреждено числовое поле $key")
        }
    }

    private fun strictBoolean(obj: JSONObject, key: String, default: Boolean): Boolean {
        if (!obj.has(key)) return default
        return obj.opt(key) as? Boolean ?: default
    }

    private fun strictExactInt(obj: JSONObject, key: String, default: Int): Int {
        if (!obj.has(key)) return default
        return when (val v = obj.opt(key)) {
            is Int -> v
            is Long -> if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) v.toInt() else default
            else -> default
        }
    }

    private fun strictNonNegativeInt(obj: JSONObject, key: String, default: Int): Int {
        if (!obj.has(key)) return default
        val raw = when (val v = obj.opt(key)) {
            is Int -> v
            is Long -> if (v in 0L..Int.MAX_VALUE.toLong()) v.toInt() else default
            else -> default
        }
        return if (raw >= 0) raw else default
    }

    private fun strictNonNegativeLong(obj: JSONObject, key: String, default: Long): Long {
        if (!obj.has(key)) return default
        val raw = when (val v = obj.opt(key)) {
            is Int -> v.toLong()
            is Long -> v
            else -> default
        }
        return if (raw >= 0L) raw else default
    }

    private fun readStringSet(arr: JSONArray?): Set<String> = buildSet {
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optString(i)
                if (item.isNotBlank()) add(item)
            }
        }
    }

    private data class ParsedSplitTunnel(
        val enabled: Boolean,
        val mode: SplitTunnelMode,
        val excludedApps: Set<String>,
        val allowedApps: Set<String>,
    )

    internal fun validateSplitTunnel(obj: JSONObject) {
        parseSplitTunnel(obj, strict = true, requireExplicitEnabled = false)
    }

    private fun parseSplitTunnel(
        obj: JSONObject,
        strict: Boolean,
        requireExplicitEnabled: Boolean,
    ): ParsedSplitTunnel {
        val excluded = if (strict) {
            backupStringSet(obj, "excludedApps")
        } else {
            readStringSet(obj.optJSONArray("excludedApps"))
        }
        val allowed = if (strict) {
            backupStringSet(obj, "allowedApps")
        } else {
            readStringSet(obj.optJSONArray("allowedApps"))
        }
        val mode = if (strict) {
            backupEnum(obj, "splitTunnelMode", SplitTunnelMode.EXCLUDE, SplitTunnelMode.entries)
        } else {
            runCatching {
                SplitTunnelMode.valueOf(obj.optString("splitTunnelMode", SplitTunnelMode.EXCLUDE.name))
            }.getOrDefault(SplitTunnelMode.EXCLUDE)
        }
        val enabled = parseSplitTunnelEnabled(
            obj = obj,
            mode = mode,
            excludedApps = excluded,
            strict = strict,
            requireExplicit = requireExplicitEnabled,
        )
        return ParsedSplitTunnel(
            enabled = enabled,
            mode = mode,
            excludedApps = excluded,
            allowedApps = allowed,
        )
    }

    private fun parseSplitTunnelEnabled(
        obj: JSONObject,
        mode: SplitTunnelMode,
        excludedApps: Set<String>,
        strict: Boolean,
        requireExplicit: Boolean,
    ): Boolean {
        if (!obj.has("splitTunnelEnabled")) {
            if (requireExplicit) {
                throw IllegalArgumentException("Настройки: отсутствует обязательное поле splitTunnelEnabled")
            }
            return inferLegacySplitTunnelEnabled(mode, excludedApps)
        }
        if (obj.isNull("splitTunnelEnabled")) {
            if (strict) {
                throw IllegalArgumentException("Настройки: недопустимое значение null для splitTunnelEnabled")
            }
            return inferLegacySplitTunnelEnabled(mode, excludedApps)
        }
        val raw = obj.opt("splitTunnelEnabled") as? Boolean
        if (raw != null) return raw
        if (strict) {
            throw IllegalArgumentException("Настройки: неверный тип поля splitTunnelEnabled")
        }
        return inferLegacySplitTunnelEnabled(mode, excludedApps)
    }

    private fun parseBackupSettings(
        obj: JSONObject,
        includeRuntimeTimestamps: Boolean,
        requireExplicitSplitTunnelEnabled: Boolean = false,
    ): AppSettings {
        val splitTunnel = parseSplitTunnel(
            obj = obj,
            strict = true,
            requireExplicitEnabled = requireExplicitSplitTunnelEnabled,
        )
        val dnsServer = backupDnsServer(obj)
        val dnsCustomSet = backupBoolean(obj, "dnsCustomSet", false)
        val updateMode = backupEnum(obj, "autoUpdateMode", AutoUpdateMode.INTERVAL, AutoUpdateMode.entries)
        val selectedProfileId = if (!obj.has("selectedProfileId") || obj.isNull("selectedProfileId")) {
            null
        } else {
            val raw = obj.opt("selectedProfileId") as? String
                ?: throw IllegalArgumentException("Настройки: неверный тип поля selectedProfileId")
            raw.ifBlank { null }
        }
        val selectionMode = backupEnum(obj, "selectionMode", ServerSelectionMode.MANUAL, ServerSelectionMode.entries)
        val autoSelectGroupId = if (!obj.has("autoSelectGroupId") || obj.isNull("autoSelectGroupId")) {
            null
        } else {
            val raw = obj.opt("autoSelectGroupId") as? String
                ?: throw IllegalArgumentException("Настройки: неверный тип поля autoSelectGroupId")
            raw.trim().ifBlank { null }
        }
        return AppSettings(
            mtu = backupIntInRange(obj, "mtu", 1240, 1200..1500),
            dnsServer = dnsServer,
            dnsCustomSet = dnsCustomSet,
            ipv6Enabled = backupBoolean(obj, "ipv6Enabled", false),
            bypassLan = backupBoolean(obj, "bypassLan", true),
            hy2ViaXray = backupBoolean(obj, "hy2ViaXray", true),
            splitTunnelEnabled = splitTunnel.enabled,
            excludedApps = splitTunnel.excludedApps,
            splitTunnelMode = splitTunnel.mode,
            allowedApps = splitTunnel.allowedApps,
            autoConnectOnBoot = backupBoolean(obj, "autoConnectOnBoot", false),
            monitorEnabled = backupBoolean(obj, "monitorEnabled", true),
            notifyLoss = backupBoolean(obj, "notifyLoss", true),
            notifyRecovery = backupBoolean(obj, "notifyRecovery", true),
            checkIntervalSec = backupInt(obj, "checkIntervalSec", 15).takeIf { it in checkIntervals } ?: 15,
            adaptiveMonitoring = backupBoolean(obj, "adaptiveMonitoring", false),
            qualityDiagnosticsEnabled = backupBoolean(obj, "qualityDiagnosticsEnabled", false),
            autoFailoverEnabled = backupBoolean(obj, "autoFailoverEnabled", false),
            adaptiveRecovery = false,
            adaptiveRemember = true,
            adaptiveOtherGroups = false,
            adaptiveCarrierHint = false,
            adaptiveExperiments = false,
            adaptiveConsentVersion = 0,
            adaptiveDualSlotConsent = false,
            adaptiveAutoNativeHy2Consent = false,
            adaptiveExperimentsConsent = false,
            adaptiveResetGeneration = 0L,
            selectedProfileId = selectedProfileId,
            favoritesCollapsed = backupBoolean(obj, "favoritesCollapsed", false),
            autoUpdateEnabled = backupBoolean(obj, "autoUpdateEnabled", false),
            autoUpdateMode = updateMode,
            autoUpdateIntervalMinutes = backupIntInRange(obj, "autoUpdateIntervalMinutes", 360, 15..(7 * 24 * 60)),
            autoUpdateDailyHour = backupIntInRange(obj, "autoUpdateDailyHour", 4, 0..23),
            autoUpdateDailyMinute = backupIntInRange(obj, "autoUpdateDailyMinute", 0, 0..59),
            lastAutoUpdateMs = if (includeRuntimeTimestamps) obj.optLong("lastAutoUpdateMs", 0L) else 0L,
            nextAutoUpdateMs = if (includeRuntimeTimestamps) obj.optLong("nextAutoUpdateMs", 0L) else 0L,
            accent = backupIntInRange(obj, "accent", 0, 0..3),
            amoled = backupBoolean(obj, "amoled", false),
            reduceMotion = backupBoolean(obj, "reduceMotion", false),
            selectionMode = selectionMode,
            autoSelectGroupId = autoSelectGroupId,
        )
    }

    private fun backupBoolean(obj: JSONObject, key: String, default: Boolean): Boolean {
        if (!obj.has(key)) return default
        if (obj.isNull(key)) throw IllegalArgumentException("Настройки: недопустимое значение null для $key")
        return obj.opt(key) as? Boolean
            ?: throw IllegalArgumentException("Настройки: неверный тип поля $key")
    }

    private fun backupInt(obj: JSONObject, key: String, default: Int): Int {
        if (!obj.has(key)) return default
        if (obj.isNull(key)) throw IllegalArgumentException("Настройки: недопустимое значение null для $key")
        return when (val v = obj.opt(key)) {
            is Int -> v
            is Long -> if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) v.toInt()
            else throw IllegalArgumentException("Настройки: недопустимое значение поля $key")
            else -> throw IllegalArgumentException("Настройки: неверный тип поля $key")
        }
    }

    private fun backupIntInRange(obj: JSONObject, key: String, default: Int, range: IntRange): Int {
        val value = backupInt(obj, key, default)
        require(value in range) { "Настройки: недопустимое значение поля $key" }
        return value
    }

    private fun <T : Enum<T>> backupEnum(obj: JSONObject, key: String, default: T, values: List<T>): T {
        if (!obj.has(key)) return default
        if (obj.isNull(key)) throw IllegalArgumentException("Настройки: недопустимое значение null для $key")
        val raw = obj.opt(key) as? String
            ?: throw IllegalArgumentException("Настройки: неверный тип поля $key")
        return values.firstOrNull { it.name == raw }
            ?: throw IllegalArgumentException("Настройки: недопустимое значение поля $key")
    }

    private fun backupStringSet(obj: JSONObject, key: String): Set<String> {
        if (!obj.has(key)) return emptySet()
        if (obj.isNull(key)) throw IllegalArgumentException("Настройки: недопустимое значение null для $key")
        val arr = obj.opt(key) as? JSONArray
            ?: throw IllegalArgumentException("Настройки: ожидается список для поля $key")
        return buildSet(arr.length()) {
            for (i in 0 until arr.length()) {
                val raw = arr.opt(i)
                if (raw == null || raw === JSONObject.NULL) {
                    throw IllegalArgumentException("Настройки: недопустимый элемент в списке $key")
                }
                val item = raw as? String
                    ?: throw IllegalArgumentException("Настройки: нестроковый элемент в списке $key")
                require(item.isNotBlank()) { "Настройки: пустой элемент в списке $key" }
                add(item)
            }
        }
    }

    private fun backupDnsServer(obj: JSONObject): String {
        if (!obj.has("dnsServer")) return NetworkValidators.DEFAULT_DNS_STRING
        if (obj.isNull("dnsServer")) throw IllegalArgumentException("Настройки: недопустимое значение null для dnsServer")
        val raw = obj.opt("dnsServer") as? String
            ?: throw IllegalArgumentException("Настройки: неверный тип поля dnsServer")
        if (raw.isBlank()) return NetworkValidators.DEFAULT_DNS_STRING
        require(NetworkValidators.isValidDnsList(raw)) { "Настройки: недопустимое значение поля dnsServer" }
        return raw
    }
}
