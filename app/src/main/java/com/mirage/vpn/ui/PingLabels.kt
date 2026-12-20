package com.mirage.vpn.ui

import com.mirage.vpn.data.PingStatus

internal fun PingStatus.failureLabel(): String? = when (this) {
    PingStatus.INCONCLUSIVE -> "Доступ не подтверждён"
    PingStatus.CONFIG_ERROR -> "Ошибка конфигурации"
    else -> null
}
