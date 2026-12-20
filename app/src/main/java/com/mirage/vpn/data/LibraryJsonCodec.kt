package com.mirage.vpn.data

import com.mirage.vpn.parser.NetworkValidators
import com.mirage.vpn.parser.ShareLinkParsers
import org.json.JSONArray
import org.json.JSONObject

internal object LibraryJsonCodec {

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
        if (includeRuntimeTimestamps) {
            json.put("lastAutoUpdateMs", clamped.lastAutoUpdateMs)
            json.put("nextAutoUpdateMs", clamped.nextAutoUpdateMs)
        }
        return json
    }

    fun parseSettings(
        obj: JSONObject?,
        migrateLegacyDefaultDns: Boolean,
        includeRuntimeTimestamps: Boolean,
    ): Pair<AppSettings, Boolean> {
        if (obj == null) return AppSettings() to false
        val excluded = readStringSet(obj.optJSONArray("excludedApps"))
        val allowed = readStringSet(obj.optJSONArray("allowedApps"))
        val splitMode = runCatching {
            SplitTunnelMode.valueOf(obj.optString("splitTunnelMode", SplitTunnelMode.EXCLUDE.name))
        }.getOrDefault(SplitTunnelMode.EXCLUDE)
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

        val settings = AppSettings(
            mtu = obj.optInt("mtu", 1240).coerceIn(1200, 1500),
            dnsServer = effectiveDns,
            dnsCustomSet = effectiveCustomDns,
            ipv6Enabled = obj.optBoolean("ipv6Enabled", false),
            bypassLan = obj.optBoolean("bypassLan", true),
            hy2ViaXray = obj.optBoolean("hy2ViaXray", true),
            excludedApps = excluded,
            splitTunnelMode = splitMode,
            allowedApps = allowed,
            autoConnectOnBoot = obj.optBoolean("autoConnectOnBoot", false),
            monitorEnabled = obj.optBoolean("monitorEnabled", true),
            notifyLoss = obj.optBoolean("notifyLoss", true),
            notifyRecovery = obj.optBoolean("notifyRecovery", true),
            checkIntervalSec = obj.optInt("checkIntervalSec", 15).takeIf { it in checkIntervals } ?: 15,
            adaptiveMonitoring = obj.optBoolean("adaptiveMonitoring", false),
            qualityDiagnosticsEnabled = obj.optBoolean("qualityDiagnosticsEnabled", false),
            autoFailoverEnabled = obj.optBoolean("autoFailoverEnabled", false),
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

    fun parseSubscriptions(arr: JSONArray, skipInvalidEntries: Boolean): List<SubscriptionGroup> =
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = if (skipInvalidEntries) arr.optJSONObject(i) ?: continue else arr.getJSONObject(i)
                val id = if (skipInvalidEntries) {
                    obj.optString("id").ifBlank { continue }
                } else {
                    obj.getString("id")
                }
                val sortMode = runCatching {
                    ServerSortMode.valueOf(obj.optString("sortMode", ServerSortMode.DEFAULT.name))
                }.getOrDefault(ServerSortMode.DEFAULT)
                add(
                    SubscriptionGroup(
                        id = id,
                        name = obj.optString("name", "Подписка").ifBlank { "Подписка" },
                        url = obj.optString("url", ""),
                        isManual = obj.optBoolean("isManual", false),
                        uploadBytes = obj.optLong("uploadBytes", 0L),
                        downloadBytes = obj.optLong("downloadBytes", 0L),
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

    fun parseProfiles(arr: JSONArray, skipInvalidEntries: Boolean): List<VpnProfile> =
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = if (skipInvalidEntries) arr.optJSONObject(i) ?: continue else arr.getJSONObject(i)
                val id = if (skipInvalidEntries) obj.optString("id").ifBlank { continue } else obj.getString("id")
                val name = if (skipInvalidEntries) {
                    obj.optString("name", "Сервер").ifBlank { "Сервер" }
                } else {
                    obj.getString("name")
                }
                val configJson = if (skipInvalidEntries) {
                    obj.optString("configJson").ifBlank { continue }
                } else {
                    obj.getString("configJson")
                }
                val proto = runCatching {
                    ProfileProtocol.valueOf(
                        if (skipInvalidEntries) obj.optString("protocol") else obj.getString("protocol"),
                    )
                }.getOrDefault(ProfileProtocol.XRAY_JSON)
                val latency = if (obj.has("latencyMs") && !obj.isNull("latencyMs")) {
                    val raw = if (skipInvalidEntries) obj.optLong("latencyMs", -1L) else obj.getLong("latencyMs")
                    if (skipInvalidEntries) raw.takeIf { it >= 0L } else raw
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
                    ),
                )
            }
        }

    private fun parsePingMeasurement(obj: JSONObject): PingMeasurement? {
        val measuredAtMs = obj.optLong("measuredAtMs", 0).takeIf { it > 0 } ?: return null
        val networkType = PingNetworkType.entries.firstOrNull { it.name == obj.optString("networkType") }
        val engine = PingEngine.entries.firstOrNull { it.name == obj.optString("engine") }
        val method = PingMethod.entries.firstOrNull { it.name == obj.optString("method") }
        return PingMeasurement(measuredAtMs, networkType, engine, obj.opt("hy2ViaXray") as? Boolean, method)
    }

    private fun readStringSet(arr: JSONArray?): Set<String> = buildSet {
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optString(i)
                if (item.isNotBlank()) add(item)
            }
        }
    }
}
