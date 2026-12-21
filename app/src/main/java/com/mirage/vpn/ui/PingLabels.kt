package com.mirage.vpn.ui

import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus

internal fun PingStatus.failureLabel(): String? = when (this) {
    PingStatus.INCONCLUSIVE -> "Доступ не подтверждён"
    PingStatus.CONFIG_ERROR -> "Ошибка конфигурации"
    else -> null
}

internal fun PingMeasurement?.details(nowMs: Long = System.currentTimeMillis()): String {
    val network = when (this?.networkType) {
        PingNetworkType.WIFI -> "Wi-Fi"
        PingNetworkType.CELLULAR -> "Мобильная сеть"
        PingNetworkType.ETHERNET -> "Ethernet"
        null -> "Сеть неизвестна"
    }
    val minutes = this?.measuredAtMs?.takeIf { it in 1..nowMs }?.let { (nowMs - it) / 60_000 }
    val age = when {
        minutes == null -> "время замера неизвестно"
        minutes == 0L -> "менее минуты назад"
        minutes < 60 -> "$minutes мин назад"
        minutes < 1440 -> "${minutes / 60} ч назад"
        else -> "${minutes / 1440} дн. назад"
    }
    return "$network · $age"
}
