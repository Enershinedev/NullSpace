package com.mirage.vpn

import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner
import com.mirage.vpn.data.TestIsolationGuard

/**
 * Instrumentation runner that blocks execution before any test starts if
 * the target application package is the production client (`com.mirage.vpn`)
 * or if the test APK shares the target UID.
 */
class IsolatedTestRunner : AndroidJUnitRunner() {

    override fun onCreate(arguments: Bundle?) {
        val target = targetContext
        val test = context
        TestIsolationGuard.requireIsolatedTarget(
            targetPackage = target.packageName,
            testPackage = test.packageName,
        )
        TestIsolationGuard.requireIsolatedStoragePaths(
            target.packageName,
            target.filesDir.absolutePath,
            target.noBackupFilesDir.absolutePath,
            target.cacheDir.absolutePath,
        )
        if (target.applicationInfo.uid == test.applicationInfo.uid) {
            throw SecurityException(
                "Refusing to run instrumented tests when test APK shares UID with target package '${target.packageName}'.",
            )
        }
        super.onCreate(arguments)
    }
}
