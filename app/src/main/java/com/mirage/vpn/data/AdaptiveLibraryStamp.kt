package com.mirage.vpn.data

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

internal data class AdaptiveLibrarySnapshot(
    val subscriptions: List<SubscriptionGroup>,
    val profiles: List<VpnProfile>,
    val settings: AppSettings,
    val stamp: String?,
)

/**
 * Random per-mutation stamp stored in `noBackupFilesDir`.
 * Failures never abort the underlying library transaction; instead the adaptive
 * path receives `null` ("revision unknown") and refuses to adopt stale plans.
 */
internal object AdaptiveLibraryStamp {
    const val STAMP_FILE_NAME = "adaptive_library.stamp"
    const val HISTORY_FILE_NAME = "adaptive-history-v1.json"

    private val rng = SecureRandom()

    fun stampFile(noBackupDir: File): File = File(noBackupDir, STAMP_FILE_NAME)

    fun rotate(noBackupDir: File): String? {
        val token = generateToken()
        return runCatching {
            if (!noBackupDir.exists()) noBackupDir.mkdirs()
            val target = stampFile(noBackupDir)
            val tmp = File(noBackupDir, "$STAMP_FILE_NAME.tmp")
            java.io.FileOutputStream(tmp).use { out ->
                out.write(token.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            token
        }.getOrElse {
            runCatching { stampFile(noBackupDir).delete() }
            null
        }
    }

    fun readOrInit(noBackupDir: File): String? {
        val target = stampFile(noBackupDir)
        if (!target.exists()) return rotate(noBackupDir)
        return runCatching {
            target.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    fun read(noBackupDir: File): String? {
        val target = stampFile(noBackupDir)
        if (!target.exists()) return null
        return runCatching {
            target.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    fun matches(expected: String?, current: String?): Boolean =
        !expected.isNullOrBlank() && expected == current

    fun clearHistoryBestEffort(noBackupDir: File) {
        runCatching {
            val file = File(noBackupDir, HISTORY_FILE_NAME)
            if (file.exists()) file.delete()
        }
    }

    private fun generateToken(): String =
        ByteArray(16).also(rng::nextBytes).joinToString("") { "%02x".format(it) }
}
