package com.mirage.vpn.data

import android.content.Context
import com.mirage.vpn.parser.NetworkValidators
import com.mirage.vpn.parser.ShareLinkParsers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.net.URL

object MirageStorage {

    private const val TAG = "Storage"
    private val lock = Any()

    private fun settingsFile(context: Context) = File(context.filesDir, "settings.json")
    private fun profilesFile(context: Context) = File(context.filesDir, "profiles.json")
    private fun subscriptionFile(context: Context) = File(context.filesDir, "subscription.json")
    private fun subscriptionsFile(context: Context) = File(context.filesDir, "subscriptions.json")
    private fun vpnStateFile(context: Context) = File(context.filesDir, "vpn_state.json")
    private fun socksAuthFile(context: Context) = File(context.filesDir, "active_socks_auth.json")

    // All library readers (including :vpn) finish interrupted commits first.
    private val libraryFiles = listOf("subscriptions.json", "profiles.json", "settings.json")
    private var libraryLocked = false

    private fun <T> withFileLock(context: Context, name: String, block: () -> T): T = synchronized(lock) {
        val library = "$name.json" in libraryFiles || name == "library"
        if (library && libraryLocked) return@synchronized block()
        val key = if (library) "library" else name
        RandomAccessFile(File(context.filesDir, ".$key.lock"), "rw").use { raf ->
            raf.channel.lock().use {
                if (!library) return@synchronized block()
                libraryLocked = true
                try {
                    completeCommit(context.filesDir)
                    block()
                } finally {
                    libraryLocked = false
                }
            }
        }
    }

    internal fun completeCommit(directory: File) {
        val marker = File(directory, ".library.commit")
        if (!marker.exists()) return
        for (name in libraryFiles) {
            val staged = File(directory, "$name.pending")
            if (staged.exists()) replaceFile(staged, File(directory, name))
        }
        check(marker.delete()) { "Не удалось завершить сохранение библиотеки" }
    }

    fun readLibrary(context: Context) = withFileLock(context, "library") {
        Triple(readSubscriptions(context, strict = true), readProfilesUnlocked(context, strict = true),
            readSettingsUnlocked(context, strict = true))
    }

    fun editLibrary(
        context: Context,
        replacementSettings: AppSettings? = null,
        transform: (LibraryState) -> LibraryState,
    ): LibraryState = withFileLock(context, "library") {
        val settings = replacementSettings ?: readSettingsUnlocked(context, strict = true)
        val current = if (replacementSettings == null) {
            LibraryState(readSubscriptions(context, strict = true), readProfilesUnlocked(context, strict = true), settings.selectedProfileId)
        } else LibraryState(emptyList(), emptyList(), null)
        val next = transform(current)
        if (replacementSettings == null && current == next) return@withFileLock current
        // No marker means an earlier staging attempt failed before commit.
        for (name in libraryFiles) {
            val file = File(context.filesDir, "$name.pending")
            if (file.exists()) check(file.delete())
        }
        if (replacementSettings != null || current.subscriptions != next.subscriptions)
            saveSubscriptionsUnlocked(context, next.subscriptions, staged = true)
        if (replacementSettings != null || current.profiles != next.profiles)
            saveProfilesUnlocked(context, next.profiles, staged = true)
        if (replacementSettings != null || current.selectedProfileId != next.selectedProfileId)
            saveSettingsUnlocked(context, settings.copy(selectedProfileId = next.selectedProfileId), staged = true)
        writeAtomic(File(context.filesDir, ".library.commit"), "ready")
        completeCommit(context.filesDir)
        next
    }

    private fun writeAtomic(target: File, content: String, staged: Boolean = false) {
        val dest = if (staged) File(target.parentFile, target.name + ".pending") else target
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(content, Charsets.UTF_8)
        replaceFile(tmp, dest)
    }

    private fun replaceFile(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun readSettings(context: Context): AppSettings = withFileLock(context, "settings") {
        readSettingsUnlocked(context)
    }

    private fun readSettingsUnlocked(context: Context, strict: Boolean = false): AppSettings {
        val file = settingsFile(context)
        if (!file.exists()) return AppSettings()
        return runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            // Drop the retired routing flag without rewriting unrelated settings.
            if (json.has("bypassRu")) {
                json.remove("bypassRu")
                writeAtomic(file, json.toString())
            }
            val excluded = buildSet {
                val arr = json.optJSONArray("excludedApps")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val pkg = arr.optString(i)
                        if (pkg.isNotBlank()) add(pkg)
                    }
                }
            }
            val allowed = buildSet {
                val arr = json.optJSONArray("allowedApps")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val pkg = arr.optString(i)
                        if (pkg.isNotBlank()) add(pkg)
                    }
                }
            }
            val splitMode = runCatching {
                SplitTunnelMode.valueOf(json.optString("splitTunnelMode", SplitTunnelMode.EXCLUDE.name))
            }.getOrDefault(SplitTunnelMode.EXCLUDE)
            val rawDns = json.optString("dnsServer", NetworkValidators.DEFAULT_DNS_STRING)
                .ifBlank { NetworkValidators.DEFAULT_DNS_STRING }
            val hasCustomFlag = json.has("dnsCustomSet")
            val shouldMigrateDns = !hasCustomFlag && rawDns.trim() == "1.1.1.1"
            val effectiveDns = if (shouldMigrateDns) NetworkValidators.DEFAULT_DNS_STRING else rawDns
            val effectiveCustomDns = if (hasCustomFlag) {
                json.optBoolean("dnsCustomSet", false)
            } else {
                !shouldMigrateDns && rawDns.trim() != NetworkValidators.DEFAULT_DNS_STRING
            }
            val mode = runCatching {
                AutoUpdateMode.valueOf(json.optString("autoUpdateMode", AutoUpdateMode.INTERVAL.name))
            }.getOrDefault(AutoUpdateMode.INTERVAL)

            val loaded = AppSettings(
                mtu = json.optInt("mtu", 1240).coerceIn(1200, 1500),
                dnsServer = effectiveDns,
                dnsCustomSet = effectiveCustomDns,
                ipv6Enabled = json.optBoolean("ipv6Enabled", false),
                bypassLan = json.optBoolean("bypassLan", true),
                hy2ViaXray = json.optBoolean("hy2ViaXray", true),
                excludedApps = excluded,
                splitTunnelMode = splitMode,
                allowedApps = allowed,
                geoAutoUpdate = json.optBoolean("geoAutoUpdate", false),
                geoLastUpdatedMs = json.optLong("geoLastUpdatedMs", 0L),
                autoConnectOnBoot = json.optBoolean("autoConnectOnBoot", false),
                monitorEnabled = json.optBoolean("monitorEnabled", true),
                notifyLoss = json.optBoolean("notifyLoss", true),
                notifyRecovery = json.optBoolean("notifyRecovery", true),
                checkIntervalSec = json.optInt("checkIntervalSec", 15).takeIf { it in checkIntervals } ?: 15,
                autoFailoverEnabled = json.optBoolean("autoFailoverEnabled", false),
                selectedProfileId = json.optString("selectedProfileId", "").ifBlank { null },
                favoritesCollapsed = json.optBoolean("favoritesCollapsed", false),
                autoUpdateEnabled = json.optBoolean("autoUpdateEnabled", false),
                autoUpdateMode = mode,
                autoUpdateIntervalMinutes = json.optInt("autoUpdateIntervalMinutes", 360).coerceIn(15, 7 * 24 * 60),
                autoUpdateDailyHour = json.optInt("autoUpdateDailyHour", 4).coerceIn(0, 23),
                autoUpdateDailyMinute = json.optInt("autoUpdateDailyMinute", 0).coerceIn(0, 59),
                lastAutoUpdateMs = json.optLong("lastAutoUpdateMs", 0L),
                nextAutoUpdateMs = json.optLong("nextAutoUpdateMs", 0L),
            )
            if (shouldMigrateDns) {
                saveSettingsUnlocked(context, loaded)
                MirageLogger.i(
                    context,
                    TAG,
                    "Мягкая миграция DNS по умолчанию",
                    mapOf("from" to "1.1.1.1", "to" to NetworkValidators.DEFAULT_DNS_STRING),
                )
            }
            loaded
        }.onFailure { err ->
            MirageLogger.w(context, TAG, "Ошибка чтения settings.json", throwable = err)
        }.getOrElse { if (strict) throw it else AppSettings() }
    }

    fun saveSettings(context: Context, settings: AppSettings) = withFileLock(context, "settings") {
        saveSettingsUnlocked(context, settings)
    }

    fun updateSettings(context: Context, transform: (AppSettings) -> AppSettings): AppSettings =
        withFileLock(context, "settings") {
            val current = readSettingsUnlocked(context, strict = true)
            val updated = transform(current)
            saveSettingsUnlocked(context, updated)
            updated
        }

    private fun saveSettingsUnlocked(context: Context, settings: AppSettings, staged: Boolean = false) {
        val clamped = settings.copy(
            mtu = settings.mtu.coerceIn(1200, 1500),
            autoUpdateIntervalMinutes = settings.autoUpdateIntervalMinutes.coerceIn(15, 7 * 24 * 60),
            autoUpdateDailyHour = settings.autoUpdateDailyHour.coerceIn(0, 23),
            autoUpdateDailyMinute = settings.autoUpdateDailyMinute.coerceIn(0, 59),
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
            .put("geoAutoUpdate", clamped.geoAutoUpdate)
            .put("geoLastUpdatedMs", clamped.geoLastUpdatedMs)
            .put("autoConnectOnBoot", clamped.autoConnectOnBoot)
            .put("monitorEnabled", clamped.monitorEnabled)
            .put("notifyLoss", clamped.notifyLoss)
            .put("notifyRecovery", clamped.notifyRecovery)
            .put("checkIntervalSec", clamped.checkIntervalSec)
            .put("autoFailoverEnabled", clamped.autoFailoverEnabled)
            .put("selectedProfileId", clamped.selectedProfileId ?: "")
            .put("favoritesCollapsed", clamped.favoritesCollapsed)
            .put("autoUpdateEnabled", clamped.autoUpdateEnabled)
            .put("autoUpdateMode", clamped.autoUpdateMode.name)
            .put("autoUpdateIntervalMinutes", clamped.autoUpdateIntervalMinutes)
            .put("autoUpdateDailyHour", clamped.autoUpdateDailyHour)
            .put("autoUpdateDailyMinute", clamped.autoUpdateDailyMinute)
            .put("lastAutoUpdateMs", clamped.lastAutoUpdateMs)
            .put("nextAutoUpdateMs", clamped.nextAutoUpdateMs)
        writeAtomic(settingsFile(context), json.toString(), staged)
    }

    fun readProfiles(context: Context): List<VpnProfile> = withFileLock(context, "profiles") {
        readProfilesUnlocked(context)
    }

    private fun readProfilesUnlocked(context: Context, strict: Boolean = false): List<VpnProfile> {
        val file = profilesFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val proto = runCatching {
                        ProfileProtocol.valueOf(obj.getString("protocol"))
                    }.getOrDefault(ProfileProtocol.XRAY_JSON)
                    val latency = if (obj.has("latencyMs") && !obj.isNull("latencyMs")) {
                        obj.getLong("latencyMs")
                    } else {
                        null
                    }
                    val pingStatus = runCatching {
                        PingStatus.valueOf(obj.optString("pingStatus", ""))
                    }.getOrElse {
                        if (latency != null && latency >= 0L) PingStatus.REACHABLE else PingStatus.UNTESTED
                    }
                    val rawUri = obj.optString("rawUri", "")
                    val configJson = obj.getString("configJson")
                    val dedupKey = obj.optString("dedupKey", "").ifBlank {
                        ShareLinkParsers.canonicalDedupKey(rawUri, configJson)
                    }
                    add(
                        VpnProfile(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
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
        }.onFailure { err ->
            MirageLogger.w(context, TAG, "Ошибка чтения profiles.json", throwable = err)
        }.getOrElse { if (strict) throw it else emptyList() }
    }

    fun saveProfiles(context: Context, profiles: List<VpnProfile>) = withFileLock(context, "profiles") {
        saveProfilesUnlocked(context, profiles)
    }

    private fun saveProfilesUnlocked(context: Context, profiles: List<VpnProfile>, staged: Boolean = false) {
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
        writeAtomic(profilesFile(context), arr.toString(), staged)
    }

    fun readSubscriptions(context: Context, strict: Boolean = false): List<SubscriptionGroup> = withFileLock(context, "subscriptions") {
        val file = subscriptionsFile(context)
        if (!file.exists()) {
            return@withFileLock migrateLegacyStorageUnlocked(context)
        }
        runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val sortMode = runCatching {
                        ServerSortMode.valueOf(obj.optString("sortMode", ServerSortMode.DEFAULT.name))
                    }.getOrDefault(ServerSortMode.DEFAULT)
                    add(
                        SubscriptionGroup(
                            id = obj.getString("id"),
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
        }.onFailure { err ->
            MirageLogger.w(context, TAG, "Ошибка чтения subscriptions.json", throwable = err)
        }.getOrElse { if (strict) throw it else emptyList() }
    }

    fun saveSubscriptions(context: Context, groups: List<SubscriptionGroup>) = withFileLock(context, "subscriptions") {
        saveSubscriptionsUnlocked(context, groups)
    }

    private fun saveSubscriptionsUnlocked(context: Context, groups: List<SubscriptionGroup>, staged: Boolean = false) {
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
        writeAtomic(subscriptionsFile(context), arr.toString(), staged)
    }

    private fun deriveNameFromUrl(url: String): String {
        val host = runCatching { URL(url).host }.getOrNull().orEmpty()
        return host.ifBlank { "Подписка" }
    }

    private fun migrateLegacyStorageUnlocked(context: Context): List<SubscriptionGroup> {
        val legacy = readSubscription(context)
        val existingProfiles = withFileLock(context, "profiles") { readProfilesUnlocked(context, strict = true) }

        val migratedGroups = if (legacy.url.isNotBlank() || legacy.title.isNotBlank()) {
            val subId = if (legacy.url.isNotBlank()) SubscriptionGroup.idForUrl(legacy.url) else "sub_legacy"
            val group = SubscriptionGroup(
                id = subId,
                name = legacy.title.ifBlank { deriveNameFromUrl(legacy.url) },
                url = SubscriptionGroup.normalizeUrl(legacy.url),
                isManual = false,
                uploadBytes = legacy.uploadBytes,
                downloadBytes = legacy.downloadBytes,
                totalBytes = legacy.totalBytes,
                expireEpochSec = legacy.expireEpochSec,
                updateIntervalHours = legacy.updateIntervalHours,
                lastUpdatedMs = legacy.lastUpdatedMs,
            )
            if (existingProfiles.isNotEmpty()) {
                val updatedProfiles = existingProfiles.mapIndexed { idx, p ->
                    p.copy(subscriptionId = subId, originalOrder = idx)
                }
                withFileLock(context, "profiles") { saveProfilesUnlocked(context, updatedProfiles) }
            }
            MirageLogger.i(
                context,
                TAG,
                "Миграция подписки в новый формат",
                mapOf("subId" to subId, "profiles" to existingProfiles.size),
            )
            listOf(group)
        } else if (existingProfiles.isNotEmpty()) {
            val manual = SubscriptionGroup.manualGroup()
            val updatedProfiles = existingProfiles.mapIndexed { idx, p ->
                p.copy(subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID, originalOrder = idx)
            }
            withFileLock(context, "profiles") { saveProfilesUnlocked(context, updatedProfiles) }
            MirageLogger.i(
                context,
                TAG,
                "Миграция локальных профилей в группу отдельных ключей",
                mapOf("profiles" to existingProfiles.size),
            )
            listOf(manual)
        } else {
            emptyList()
        }

        saveSubscriptionsUnlocked(context, migratedGroups)
        return migratedGroups
    }

    fun readSubscription(context: Context): SubscriptionInfo = withFileLock(context, "subscription") {
        val file = subscriptionFile(context)
        if (!file.exists()) return@withFileLock SubscriptionInfo()
        runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            SubscriptionInfo(
                url = json.optString("url", ""),
                title = json.optString("title", ""),
                uploadBytes = json.optLong("uploadBytes", 0L),
                downloadBytes = json.optLong("downloadBytes", 0L),
                totalBytes = json.optLong("totalBytes", 0L),
                expireEpochSec = json.optLong("expireEpochSec", 0L),
                updateIntervalHours = json.optInt("updateIntervalHours", 0),
                lastUpdatedMs = json.optLong("lastUpdatedMs", 0L),
            )
        }.onFailure { err ->
            MirageLogger.w(context, TAG, "Ошибка чтения subscription.json", throwable = err)
        }.getOrDefault(SubscriptionInfo())
    }

    fun saveSubscription(context: Context, info: SubscriptionInfo) = withFileLock(context, "subscription") {
        val json = JSONObject()
            .put("url", info.url)
            .put("title", info.title)
            .put("uploadBytes", info.uploadBytes)
            .put("downloadBytes", info.downloadBytes)
            .put("totalBytes", info.totalBytes)
            .put("expireEpochSec", info.expireEpochSec)
            .put("updateIntervalHours", info.updateIntervalHours)
            .put("lastUpdatedMs", info.lastUpdatedMs)
        writeAtomic(subscriptionFile(context), json.toString())
    }

    fun readVpnState(context: Context, strict: Boolean = false): VpnStatusSnapshot = withFileLock(context, "vpn_state") {
        val file = vpnStateFile(context)
        if (!file.exists()) return@withFileLock VpnStatusSnapshot()
        runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val state = VpnConnectionState.valueOf(json.getString("state"))
            VpnStatusSnapshot(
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
                health = ConnectionHealth.parse(json.optString("health")),
                failoverActive = json.optBoolean("failoverActive"),
            )
        }.onFailure { err ->
            MirageLogger.w(context, TAG, "Ошибка чтения vpn_state.json", throwable = err)
        }.getOrElse { if (strict) throw it else VpnStatusSnapshot() }
    }

    fun saveVpnState(context: Context, snapshot: VpnStatusSnapshot) = withFileLock(context, "vpn_state") {
        val json = JSONObject()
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
            .put("failoverActive", snapshot.failoverActive)
        writeAtomic(vpnStateFile(context), json.toString())
    }

    fun saveActiveSocksAuth(context: Context, creds: SocksCredentials?) = withFileLock(context, "socks_auth") {
        val file = socksAuthFile(context)
        if (creds == null) {
            if (file.exists()) file.delete()
            return@withFileLock
        }
        val json = JSONObject()
            .put("port", creds.port)
            .put("username", creds.username)
            .put("password", creds.password)
        writeAtomic(file, json.toString())
    }

    fun readActiveSocksAuth(context: Context): SocksCredentials? = withFileLock(context, "socks_auth") {
        val file = socksAuthFile(context)
        if (!file.exists()) return@withFileLock null
        runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val port = json.optInt("port", 0)
            val user = json.optString("username", "")
            val pass = json.optString("password", "")
            if (port <= 0) null else SocksCredentials(port, user, pass)
        }.onFailure { err ->
            MirageLogger.w(context, TAG, "Ошибка чтения active_socks_auth.json", throwable = err)
        }.getOrNull()
    }
}
