package com.mirage.vpn.data

import android.content.Context

object GeoAssetsManager {

    fun hasValidGeoFiles(context: Context): Boolean = false

    fun shouldAutoUpdate(
        settings: AppSettings,
        hasFiles: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = false

    suspend fun downloadAll(context: Context): Result<Long> =
        Result.failure(IllegalStateException("Geo-базы отключены: используются встроенные RU-суффиксы"))
}
