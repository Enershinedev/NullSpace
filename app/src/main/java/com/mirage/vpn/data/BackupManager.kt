package com.mirage.vpn.data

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
            .put("settings", LibraryJsonCodec.serializeSettings(settings, includeRuntimeTimestamps = false))
            .put("subscriptions", LibraryJsonCodec.serializeSubscriptions(subscriptions))
            .put("profiles", LibraryJsonCodec.serializeProfiles(profiles))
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

        val subscriptions = LibraryJsonCodec.parseSubscriptions(subsArr, skipInvalidEntries = true)
        val profiles = LibraryJsonCodec.parseProfiles(profsArr, skipInvalidEntries = true)
        val (rawSettings, _) = LibraryJsonCodec.parseSettings(
            obj = root.optJSONObject("settings"),
            migrateLegacyDefaultDns = false,
            includeRuntimeTimestamps = false,
        )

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
}
