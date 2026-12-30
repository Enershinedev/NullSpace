package com.mirage.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStartDispatchResult

class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val appCtx = context.applicationContext
        val stamp = VpnIpc.captureStartStamp()
        val pending = goAsync()
        bootExecutor.execute {
            try {
                handleBoot(
                    readLibrary = { NullSpaceStorage.readLibrary(appCtx) },
                    networkType = { com.mirage.vpn.core.currentPingNetworkType(appCtx) },
                    qualityScorer = { ServerQualityStore(appCtx.noBackupFilesDir).load() },
                    hasVpnPermission = { VpnService.prepare(appCtx) == null },
                    dispatchStart = { profileId -> VpnIpc.startVpnIfCurrent(appCtx, profileId, stamp = stamp) },
                    logInfo = { msg, params -> NullSpaceLogger.i(appCtx, "Boot", msg, params) },
                    logWarn = { msg, params -> NullSpaceLogger.w(appCtx, "Boot", msg, params) },
                    logError = { msg, params -> NullSpaceLogger.e(appCtx, "Boot", msg, params) },
                )
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val bootExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ns-boot-start").apply { isDaemon = true }
        }
        internal fun handleBoot(
            readLibrary: () -> Triple<List<SubscriptionGroup>, List<VpnProfile>, AppSettings>,
            hasVpnPermission: () -> Boolean,
            dispatchStart: (profileId: String) -> VpnStartDispatchResult,
            logInfo: (String, Map<String, Any?>) -> Unit,
            logWarn: (String, Map<String, Any?>) -> Unit,
            logError: (String, Map<String, Any?>) -> Unit,
            networkType: () -> com.mirage.vpn.data.PingNetworkType? = { null },
            qualityScorer: () -> ServerQualityScorer? = { null },
        ) {
            val (subscriptions, profiles, settings) = runCatching { readLibrary() }.getOrElse { err ->
                logError(
                    "Ошибка чтения библиотеки",
                    mapOf("stage" to "BOOT_READ", "code" to LogSanitizer.classifyFailureCode(err)),
                )
                return
            }
            if (!settings.autoConnectOnBoot) return

            val permissionGranted = try {
                hasVpnPermission()
            } catch (err: Exception) {
                logError(
                    "Не удалось проверить разрешение VPN после загрузки системы",
                    mapOf("stage" to "BOOT_PERMISSION", "code" to LogSanitizer.classifyFailureCode(err)),
                )
                return
            }
            if (!permissionGranted) {
                logWarn(
                    "Автозапуск после перезагрузки пропущен: нет системного разрешения VPN",
                    mapOf("stage" to "BOOT_PERMISSION"),
                )
                return
            }

            val targetId = ServerSelectionPolicy.backgroundProfileId(
                profiles, subscriptions, settings, networkType, qualityScorer,
            )
            if (targetId == null) {
                logWarn(
                    "Автозапуск после перезагрузки пропущен: нет подходящего профиля",
                    mapOf("stage" to "BOOT_TARGET"),
                )
                return
            }

            logInfo(
                "Автозапуск VPN после загрузки системы",
                mapOf("stage" to "BOOT_START", "hasTarget" to true),
            )
            when (val dispatch = dispatchStart(targetId)) {
                is VpnStartDispatchResult.Dispatched -> Unit
                VpnStartDispatchResult.Superseded -> {
                    logInfo("Автозапуск VPN отменён более новой командой", mapOf("stage" to "BOOT_SUPERSEDED"))
                }
                is VpnStartDispatchResult.Failed -> {
                    logError(
                        "Ошибка автозапуска VPN",
                        mapOf("stage" to "BOOT_DISPATCH", "code" to LogSanitizer.classifyFailureCode(dispatch.error)),
                    )
                }
            }
        }
    }
}
