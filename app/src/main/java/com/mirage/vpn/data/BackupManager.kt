package com.mirage.vpn.data

import com.mirage.vpn.parser.NetworkValidators
import com.mirage.vpn.parser.ShareLinkParsers
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BackupPayload(
    val settings: AppSettings,
    val subscriptions: List<SubscriptionGroup>,
    val profiles: List<VpnProfile>,
    val exportedAtMs: Long,
)

object BackupManager {

    const val BACKUP_VERSION = 1

    fun defaultBackupFileName(nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
        return "nullspace-backup-${fmt.format(Date(nowMs))}.json"
    }

    fun exportToJson(
        settings: AppSettings,
        subscriptions: List<SubscriptionGroup>,
        profiles: List<VpnProfile>,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val root = JSONObject()
            .put("backupVersion", BACKUP_VERSION)
            .put("exportedAtMs", nowMs)
            .put("settings", serializeSettings(settings))
            .put("subscriptions", serializeSubscriptions(subscriptions))
            .put("profiles", serializeProfiles(profiles))
        return root.toString(2)
    }

    fun parseBackupJson(rawJson: String): Result<BackupPayload> = runCatching {
        require(rawJson.isNotBlank()) { "Файл резервной копии пуст" }
        val root = JSONObject(rawJson)
        val version = root.optInt("backupVersion", 0)
        require(version in 1..BACKUP_VERSION) {
            "Неподдерживаемая версия резервной копии: $version"
        }

        val subsArr = root.optJSONArray("subscriptions")
            ?: throw IllegalArgumentException("В резервной копии отсутствует список подписок")
        val profsArr = root.optJSONArray("profiles")
            ?: throw IllegalArgumentException("В резервной копии отсутствует список серверов")

        val subscriptions = parseSubscriptions(subsArr)
        val profiles = parseProfiles(profsArr)
        val rawSettings = parseSettings(root.optJSONObject("settings"))

        val resolvedSelected = rawSettings.selectedProfileId?.takeIf { id ->
            profiles.any { it.id == id }
        } ?: profiles.firstOrNull()?.id

        BackupPayload(
            settings = rawSettings.copy(selectedProfileId = resolvedSelected),
            subscriptions = subscriptions,
            profiles = profiles,
            exportedAtMs = root.optLong("exportedAtMs", 0L),
        )
    }

    private fun serializeSettings(s: AppSettings): JSONObject = JSONObject()
        .put("mtu", s.mtu.coerceIn(1200, 1500))
        .put("dnsServer", s.dnsServer)
        .put("dnsCustomSet", s.dnsCustomSet)
        .put("ipv6Enabled", s.ipv6Enabled)
        .put("bypassLan", s.bypassLan)
        .put("bypassRu", s.bypassRu)
        .put("hy2ViaXray", s.hy2ViaXray)
        .put("excludedApps", JSONArray(s.excludedApps.toList()))
        .put("splitTunnelMode", s.splitTunnelMode.name)
        .put("allowedApps", JSONArray(s.allowedApps.toList()))
        .put("geoAutoUpdate", s.geoAutoUpdate)
        .put("geoLastUpdatedMs", s.geoLastUpdatedMs)
        .put("autoConnectOnBoot", s.autoConnectOnBoot)
        .put("monitorEnabled", s.monitorEnabled)
        .put("notifyLoss", s.notifyLoss)
        .put("notifyRecovery", s.notifyRecovery)
        .put("checkIntervalSec", s.checkIntervalSec)
        .put("autoFailoverEnabled", s.autoFailoverEnabled)
        .put("selectedProfileId", s.selectedProfileId ?: "")
        .put("favoritesCollapsed", s.favoritesCollapsed)
        .put("autoUpdateEnabled", s.autoUpdateEnabled)
        .put("autoUpdateMode", s.autoUpdateMode.name)
        .put("autoUpdateIntervalMinutes", s.autoUpdateIntervalMinutes)
        .put("autoUpdateDailyHour", s.autoUpdateDailyHour)
        .put("autoUpdateDailyMinute", s.autoUpdateDailyMinute)

    private fun parseSettings(obj: JSONObject?): AppSettings {
        if (obj == null) return AppSettings()
        val excluded = buildSet {
            val arr = obj.optJSONArray("excludedApps")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i)
                    if (pkg.isNotBlank()) add(pkg)
                }
            }
        }
        val allowed = buildSet {
            val arr = obj.optJSONArray("allowedApps")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i)
                    if (pkg.isNotBlank()) add(pkg)
                }
            }
        }
        val splitMode = runCatching {
            SplitTunnelMode.valueOf(obj.optString("splitTunnelMode", SplitTunnelMode.EXCLUDE.name))
        }.getOrDefault(SplitTunnelMode.EXCLUDE)
        val updateMode = runCatching {
            AutoUpdateMode.valueOf(obj.optString("autoUpdateMode", AutoUpdateMode.INTERVAL.name))
        }.getOrDefault(AutoUpdateMode.INTERVAL)

        return AppSettings(
            mtu = obj.optInt("mtu", 1240).coerceIn(1200, 1500),
            dnsServer = obj.optString("dnsServer", NetworkValidators.DEFAULT_DNS_STRING)
                .ifBlank { NetworkValidators.DEFAULT_DNS_STRING },
            dnsCustomSet = obj.optBoolean("dnsCustomSet", false),
            ipv6Enabled = obj.optBoolean("ipv6Enabled", false),
            bypassLan = obj.optBoolean("bypassLan", true),
            bypassRu = obj.optBoolean("bypassRu", false),
            hy2ViaXray = obj.optBoolean("hy2ViaXray", true),
            excludedApps = excluded,
            splitTunnelMode = splitMode,
            allowedApps = allowed,
            geoAutoUpdate = obj.optBoolean("geoAutoUpdate", false),
            geoLastUpdatedMs = obj.optLong("geoLastUpdatedMs", 0L),
            autoConnectOnBoot = obj.optBoolean("autoConnectOnBoot", false),
            monitorEnabled = obj.optBoolean("monitorEnabled", true),
            notifyLoss = obj.optBoolean("notifyLoss", true),
            notifyRecovery = obj.optBoolean("notifyRecovery", true),
            checkIntervalSec = obj.optInt("checkIntervalSec", 15).takeIf { it in checkIntervals } ?: 15,
            autoFailoverEnabled = obj.optBoolean("autoFailoverEnabled", false),
            selectedProfileId = obj.optString("selectedProfileId", "").ifBlank { null },
            favoritesCollapsed = obj.optBoolean("favoritesCollapsed", false),
            autoUpdateEnabled = obj.optBoolean("autoUpdateEnabled", false),
            autoUpdateMode = updateMode,
            autoUpdateIntervalMinutes = obj.optInt("autoUpdateIntervalMinutes", 360).coerceIn(15, 7 * 24 * 60),
            autoUpdateDailyHour = obj.optInt("autoUpdateDailyHour", 4).coerceIn(0, 23),
            autoUpdateDailyMinute = obj.optInt("autoUpdateDailyMinute", 0).coerceIn(0, 59),
        )
    }

    private fun serializeSubscriptions(groups: List<SubscriptionGroup>): JSONArray {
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

    private fun parseSubscriptions(arr: JSONArray): List<SubscriptionGroup> = buildList(arr.length()) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").ifBlank { continue }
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

    private fun serializeProfiles(profiles: List<VpnProfile>): JSONArray {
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
            arr.put(obj)
        }
        return arr
    }

    private fun parseProfiles(arr: JSONArray): List<VpnProfile> = buildList(arr.length()) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").ifBlank { continue }
            val configJson = obj.optString("configJson").ifBlank { continue }
            val proto = runCatching {
                ProfileProtocol.valueOf(obj.optString("protocol"))
            }.getOrDefault(ProfileProtocol.XRAY_JSON)
            val latency = if (obj.has("latencyMs") && !obj.isNull("latencyMs")) {
                obj.optLong("latencyMs", -1L).takeIf { it >= 0L }
            } else {
                null
            }
            val pingStatus = runCatching {
                PingStatus.valueOf(obj.optString("pingStatus", ""))
            }.getOrElse {
                if (latency != null) PingStatus.REACHABLE else PingStatus.UNTESTED
            }
            val rawUri = obj.optString("rawUri", "")
            val dedupKey = obj.optString("dedupKey", "").ifBlank {
                ShareLinkParsers.canonicalDedupKey(rawUri, configJson)
            }
            add(
                VpnProfile(
                    id = id,
                    name = obj.optString("name", "Сервер").ifBlank { "Сервер" },
                    protocol = proto,
                    address = obj.optString("address", ""),
                    port = obj.optInt("port", 0),
                    rawUri = rawUri,
                    configJson = configJson,
                    latencyMs = latency,
                    subscriptionId = obj.optString("subscriptionId", SubscriptionGroup.MANUAL_GROUP_ID)
                        .ifBlank { SubscriptionGroup.MANUAL_GROUP_ID },
                    isFavorite = obj.optBoolean("isFavorite", false),
                    pingStatus = pingStatus,
                    lastPingError = obj.optString("lastPingError", "").ifBlank { null },
                    originalOrder = obj.optInt("originalOrder", i),
                    dedupKey = dedupKey,
                ),
            )
        }
    }
}
