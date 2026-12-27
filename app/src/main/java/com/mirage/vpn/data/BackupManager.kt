package com.mirage.vpn.data

import com.mirage.vpn.parser.SubscriptionFetcher
import org.json.JSONException
import org.json.JSONObject
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BackupPayload(
    val settings: AppSettings,
    val subscriptions: List<SubscriptionGroup>,
    val profiles: List<VpnProfile>,
    val exportedAtMs: Long,
)

internal class BackupRestorePreview(payload: BackupPayload) {
    val profileCount = payload.profiles.size
    val groupCount = payload.subscriptions.size
    val clearsLibrary = profileCount == 0 && groupCount == 0
    val clearsProfiles = profileCount == 0

    private var pendingPayload: BackupPayload? = payload

    fun warningText(): String? = when {
        clearsLibrary -> "Копия пуста. Продолжение удалит все текущие профили и группы."
        clearsProfiles -> "В копии нет профилей. Продолжение удалит все текущие серверы и оставит только группы подписок ($groupCount)."
        else -> null
    }

    fun confirmButtonLabel(): String = when {
        clearsLibrary -> "Очистить библиотеку"
        clearsProfiles -> "Заменить без серверов"
        else -> "Восстановить"
    }

    fun finish(confirmed: Boolean): BackupPayload? {
        val payload = pendingPayload
        pendingPayload = null
        return payload.takeIf { confirmed }
    }
}

object BackupManager {

    const val BACKUP_VERSION = 1
    const val BACKUP_VERSION_V2 = 2
    private const val MAX_BACKUP_MIB = 32
    internal const val MAX_BACKUP_BYTES = MAX_BACKUP_MIB * 1024 * 1024

    internal fun exportVersionFor(settings: AppSettings): Int {
        val legacyEnabled = LibraryJsonCodec.inferLegacySplitTunnelEnabled(
            mode = settings.splitTunnelMode,
            excludedApps = settings.excludedApps,
        )
        return if (settings.splitTunnelEnabled == legacyEnabled) BACKUP_VERSION else BACKUP_VERSION_V2
    }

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
        val version = exportVersionFor(settings)
        val root = JSONObject()
            .put("backupVersion", version)
            .put("exportedAtMs", nowMs)
            .put("settings", LibraryJsonCodec.serializeSettings(settings, includeRuntimeTimestamps = false))
            .put("subscriptions", LibraryJsonCodec.serializeSubscriptions(subscriptions))
            .put("profiles", LibraryJsonCodec.serializeProfiles(profiles))
        validateBackup(root, version)
        return root.toString(2).also(::requireWithinSize)
    }

    fun parseBackupJson(rawJson: String): Result<BackupPayload> = runCatching {
        requireWithinSize(rawJson)
        parseBackup(rawJson)
    }

    internal fun readBackup(input: InputStream): BackupPayload {
        val rawJson = try {
            SubscriptionFetcher.readBoundedUtf8(input, MAX_BACKUP_BYTES, "резервной копии", strictUtf8 = true)
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Резервная копия должна быть в кодировке UTF-8")
        }
        return parseBackup(rawJson)
    }

    private fun requireWithinSize(json: String) {
        require(json.length <= MAX_BACKUP_BYTES && json.toByteArray(Charsets.UTF_8).size <= MAX_BACKUP_BYTES) {
            "Размер резервной копии превышает лимит ($MAX_BACKUP_MIB МБ)"
        }
    }

    private fun parseBackup(rawJson: String): BackupPayload {
        require(rawJson.isNotBlank()) { "Файл резервной копии пуст" }
        val root = try {
            LibraryJsonCodec.readJsonObject(rawJson.removePrefix("\uFEFF"))
        } catch (_: JSONException) {
            throw IllegalArgumentException("Некорректный JSON резервной копии")
        }
        val version = when (root.opt("backupVersion")) {
            BACKUP_VERSION -> BACKUP_VERSION
            BACKUP_VERSION_V2 -> BACKUP_VERSION_V2
            else -> throw IllegalArgumentException("Неподдерживаемая версия резервной копии")
        }
        return validateBackup(root, version)
    }

    private fun validateBackup(root: JSONObject, backupVersion: Int): BackupPayload {
        val settings = requireNotNull(root.optJSONObject("settings")) {
            "В резервной копии отсутствуют или повреждены настройки"
        }
        val subsArr = root.optJSONArray("subscriptions")
            ?: throw IllegalArgumentException("В резервной копии отсутствует список подписок")
        val profsArr = root.optJSONArray("profiles")
            ?: throw IllegalArgumentException("В резервной копии отсутствует список серверов")

        var subscriptions = LibraryJsonCodec.parseSubscriptions(subsArr, fromBackup = true)
        val profiles = LibraryJsonCodec.parseProfiles(profsArr, fromBackup = true)
        val profileIds = HashSet<String>()
        val subscriptionIds = HashSet<String>()
        for ((index, group) in subscriptions.withIndex()) {
            require(subscriptionIds.add(group.id)) { "Группа №${index + 1}: повторяющийся идентификатор" }
        }
        for ((index, profile) in profiles.withIndex()) {
            require(profileIds.add(profile.id)) { "Профиль №${index + 1}: повторяющийся идентификатор" }
            require(profile.subscriptionId == SubscriptionGroup.MANUAL_GROUP_ID ||
                profile.subscriptionId in subscriptionIds) {
                "Профиль №${index + 1}: отсутствует его группа подписки"
            }
        }
        if (SubscriptionGroup.MANUAL_GROUP_ID !in subscriptionIds &&
            profiles.any { it.subscriptionId == SubscriptionGroup.MANUAL_GROUP_ID }) {
            subscriptions = subscriptions + SubscriptionGroup.manualGroup()
        }
        val (rawSettings, _) = LibraryJsonCodec.parseSettings(
            obj = settings,
            migrateLegacyDefaultDns = false,
            includeRuntimeTimestamps = false,
            fromBackup = true,
            requireExplicitSplitTunnelEnabled = backupVersion == BACKUP_VERSION_V2,
        )

        val resolvedSelected = rawSettings.selectedProfileId?.takeIf { it in profileIds } ?: profiles.firstOrNull()?.id

        return BackupPayload(
            settings = rawSettings.copy(selectedProfileId = resolvedSelected),
            subscriptions = subscriptions,
            profiles = profiles,
            exportedAtMs = root.optLong("exportedAtMs", 0L),
        )
    }
}
