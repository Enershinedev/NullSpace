package com.mirage.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.mirage.vpn.data.MirageLogger
import com.mirage.vpn.data.MirageStorage
import com.mirage.vpn.data.VpnIpc

class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val appCtx = context.applicationContext
        val (_, profiles, settings) = runCatching { MirageStorage.readLibrary(appCtx) }.getOrElse {
            MirageLogger.e(appCtx, "Boot", "Ошибка чтения библиотеки", throwable = it)
            return
        }
        if (!settings.autoConnectOnBoot) return

        val prepareIntent = runCatching { VpnService.prepare(appCtx) }.getOrNull()
        if (prepareIntent != null) {
            MirageLogger.w(appCtx, "Boot", "Автозапуск после перезагрузки пропущен: нет системного разрешения VPN")
            return
        }

        val target = if (settings.selectedProfileId == null) profiles.firstOrNull()
            else profiles.firstOrNull { it.id == settings.selectedProfileId }
        if (target == null) {
            MirageLogger.w(appCtx, "Boot", "Автозапуск после перезагрузки пропущен: нет профилей")
            return
        }

        MirageLogger.i(appCtx, "Boot", "Автозапуск VPN после загрузки системы", mapOf("profile" to target.name))
        VpnIpc.startVpn(appCtx, target.id).onFailure { err ->
            MirageLogger.e(appCtx, "Boot", "Ошибка автозапуска VPN", mapOf("profileId" to target.id), err)
        }
    }
}
