package com.mirage.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.VpnIpc

class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val appCtx = context.applicationContext
        val stamp = VpnIpc.captureStartStamp()
        val (_, profiles, settings) = runCatching { NullSpaceStorage.readLibrary(appCtx) }.getOrElse {
            NullSpaceLogger.e(appCtx, "Boot", "Ошибка чтения библиотеки", throwable = it)
            return
        }
        if (!settings.autoConnectOnBoot) return

        val prepareIntent = runCatching { VpnService.prepare(appCtx) }.getOrNull()
        if (prepareIntent != null) {
            NullSpaceLogger.w(appCtx, "Boot", "Автозапуск после перезагрузки пропущен: нет системного разрешения VPN")
            return
        }

        val target = if (settings.selectedProfileId == null) profiles.firstOrNull()
            else profiles.firstOrNull { it.id == settings.selectedProfileId }
        if (target == null) {
            NullSpaceLogger.w(appCtx, "Boot", "Автозапуск после перезагрузки пропущен: нет профилей")
            return
        }

        NullSpaceLogger.i(appCtx, "Boot", "Автозапуск VPN после загрузки системы", mapOf("profile" to target.name))
        when (val dispatch = VpnIpc.startVpnIfCurrent(appCtx, target.id, stamp = stamp)) {
            is com.mirage.vpn.data.VpnStartDispatchResult.Dispatched -> Unit
            com.mirage.vpn.data.VpnStartDispatchResult.Superseded -> {
                NullSpaceLogger.i(appCtx, "Boot", "Автозапуск VPN отменён более новой командой")
            }
            is com.mirage.vpn.data.VpnStartDispatchResult.Failed -> {
                NullSpaceLogger.e(appCtx, "Boot", "Ошибка автозапуска VPN", mapOf("profileId" to target.id), dispatch.error)
            }
        }
    }
}
