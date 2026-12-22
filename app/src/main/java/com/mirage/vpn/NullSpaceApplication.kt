package com.mirage.vpn

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.Process
import com.mirage.vpn.data.NullSpaceLogger
import java.util.concurrent.atomic.AtomicBoolean

class NullSpaceApplication : Application() {

    private val crashHandling = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        val proc = currentProcessName()
        if (!shouldInstallAppCrashHandler(proc)) return
        installCrashHandler()
        NullSpaceLogger.i(
            this,
            "SYS",
            "Старт приложения",
            mapOf(
                "version" to BuildConfig.VERSION_NAME,
                "buildType" to BuildConfig.BUILD_TYPE,
                "api" to Build.VERSION.SDK_INT,
                "proc" to proc,
                "pid" to Process.myPid(),
            ),
        )
        logLastProcessExitReason()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val levelName = when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
            else -> return
        }
        NullSpaceLogger.w(
            this,
            "SYS",
            "Давление памяти системы (onTrimMemory)",
            mapOf("level" to levelName, "code" to level, "proc" to currentProcessName()),
        )
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                if (crashHandling.compareAndSet(false, true)) {
                    NullSpaceLogger.eSync(
                        applicationContext,
                        "Crash",
                        "Необработанное исключение",
                        mapOf("thread" to thread.name, "proc" to currentProcessName()),
                        throwable,
                    )
                }
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun logLastProcessExitReason() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val am = getSystemService(ActivityManager::class.java) ?: return
            val info = am.getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull() ?: return
            val prefs = getSharedPreferences("nullspace_diag_prefs", Context.MODE_PRIVATE)
            val lastTs = prefs.getLong("last_exit_ts", 0L)
            if (info.timestamp <= lastTs) return
            prefs.edit().putLong("last_exit_ts", info.timestamp).commit()

            val reasonName = exitReasonName(info.reason)
            val pssMb = info.pss / 1024L
            val desc = info.description?.replace('\n', ' ')?.trim()?.take(200).orEmpty()
            val params = linkedMapOf<String, Any?>(
                "reason" to reasonName,
                "status" to info.status,
                "pssMb" to pssMb,
                "description" to desc,
                "proc" to info.processName,
            )
            val isNormal = info.reason == ApplicationExitInfo.REASON_EXIT_SELF ||
                info.reason == ApplicationExitInfo.REASON_USER_REQUESTED ||
                info.reason == ApplicationExitInfo.REASON_USER_STOPPED
            if (isNormal) {
                NullSpaceLogger.i(this, "Exit", "Предыдущее завершение процесса", params)
            } else {
                NullSpaceLogger.w(this, "Exit", "Предыдущее завершение процесса", params)
            }
        }
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "UNKNOWN($reason)"
    }

    private fun currentProcessName(): String =
        runCatching { getProcessName() }.getOrDefault(packageName)

    companion object {
        internal fun isAdaptiveWorkerProcess(processName: String): Boolean =
            processName.endsWith(":adaptive0") || processName.endsWith(":adaptive1")

        internal fun shouldInstallAppCrashHandler(processName: String): Boolean =
            !isAdaptiveWorkerProcess(processName)
    }
}
