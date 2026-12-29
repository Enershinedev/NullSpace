package com.mirage.vpn

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.Process
import androidx.core.content.edit
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.ui.AppIconRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class NullSpaceApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        val proc = currentProcessName()
        if (!shouldInstallAppCrashHandler(proc)) return
        installCrashHandler(proc)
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
        CoroutineScope(Dispatchers.IO).launch { logLastProcessExitReason() }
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
        AppIconRegistry.clearCache()
        NullSpaceLogger.w(
            this,
            "SYS",
            "Давление памяти системы (onTrimMemory)",
            mapOf("level" to levelName, "code" to level, "proc" to currentProcessName()),
        )
    }

    private fun installCrashHandler(processName: String) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val handler = createAppCrashHandler(
            processName = processName,
            previous = previous,
            onSafeCrash = { params ->
                NullSpaceLogger.eSync(
                    applicationContext,
                    "Crash",
                    "Необработанное исключение",
                    params,
                )
            },
        ) ?: return
        Thread.setDefaultUncaughtExceptionHandler(handler)
    }

    private fun logLastProcessExitReason() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val am = getSystemService(ActivityManager::class.java) ?: return
            val info = am.getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull() ?: return
            val prefs = getSharedPreferences("nullspace_diag_prefs", Context.MODE_PRIVATE)
            val lastTs = prefs.getLong("last_exit_ts", 0L)
            if (info.timestamp <= lastTs) return
            prefs.edit { putLong("last_exit_ts", info.timestamp) }

            val reasonName = exitReasonName(info.reason)
            val pssMb = info.pss / 1024L
            val params = linkedMapOf<String, Any?>(
                "reason" to reasonName,
                "status" to info.status,
                "pssMb" to pssMb,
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

        internal fun buildSafeCrashParams(
            threadName: String,
            processName: String,
            throwable: Throwable,
        ): Map<String, Any?> = linkedMapOf<String, Any?>(
            "stage" to "UNCAUGHT_CRASH",
            "code" to LogSanitizer.classifyFailureCode(throwable),
            "exception" to throwable.javaClass.simpleName,
            "thread" to threadName,
            "proc" to processName,
        ).apply {
            throwable.cause?.let { put("causeCode", LogSanitizer.classifyFailureCode(it)) }
        }

        internal fun createAppCrashHandler(
            processName: String,
            previous: Thread.UncaughtExceptionHandler?,
            onSafeCrash: (Map<String, Any?>) -> Unit,
        ): Thread.UncaughtExceptionHandler? {
            if (!shouldInstallAppCrashHandler(processName)) return null
            val crashRecorded = AtomicBoolean(false)
            val inHandler = ThreadLocal<Boolean>()
            return Thread.UncaughtExceptionHandler { thread, throwable ->
                if (inHandler.get() == true) return@UncaughtExceptionHandler
                inHandler.set(true)
                try {
                    if (crashRecorded.compareAndSet(false, true)) {
                        try {
                            onSafeCrash(buildSafeCrashParams(thread.name, processName, throwable))
                        } catch (_: Throwable) {
                            // Never suppress original crash delivery when diagnostic writer fails.
                        }
                    }
                } finally {
                    try {
                        previous?.uncaughtException(thread, throwable)
                    } finally {
                        inHandler.remove()
                    }
                }
            }
        }
    }
}
