package com.mirage.vpn.data

import android.content.Context

object LogStore {

    fun append(context: Context, tag: String, message: String) {
        MirageLogger.i(context, tag, message)
    }

    fun readAll(context: Context): List<String> = MirageLogger.readRecentLines(context)

    fun clear(context: Context) = MirageLogger.clear(context)
}
