package com.mirage.vpn.adaptive

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.data.AdaptiveLibraryStamp
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.TestIsolationGuard
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import java.io.File

/**
 * Prepares clean synthetic state inside the isolated test application package
 * without ever reading or backing up a real user's library.
 */
internal object IsolatedStorageFixture {

    fun requireIsolated(context: Context) {
        val inst = InstrumentationRegistry.getInstrumentation()
        TestIsolationGuard.requireIsolatedTarget(
            targetPackage = context.packageName,
            testPackage = inst.context.packageName,
        )
        TestIsolationGuard.requireIsolatedStoragePaths(
            context.packageName,
            context.filesDir.absolutePath,
            context.noBackupFilesDir.absolutePath,
            context.cacheDir.absolutePath,
        )
    }

    fun <T> seedSyntheticLibrary(
        context: Context,
        prepare: () -> SyntheticLibrarySeed<T>,
    ): T {
        requireIsolated(context)
        return TestIsolationGuard.prepareBeforeWrite(
            targetPackage = context.packageName,
            paths = listOf(
                context.filesDir.absolutePath,
                context.noBackupFilesDir.absolutePath,
                context.cacheDir.absolutePath,
            ),
            validateFixture = {
                val seed = prepare()
                require(seed.subscriptions.isNotEmpty()) { "Synthetic library must contain at least one subscription group" }
                seed
            },
            write = { seed ->
                File(context.noBackupFilesDir, AdaptiveLibraryStamp.HISTORY_FILE_NAME).delete()
                NullSpaceStorage.saveActiveSocksAuth(context, null)
                NullSpaceStorage.saveVpnState(context, VpnStatusSnapshot())
                NullSpaceStorage.editLibrary(context, replacementSettings = seed.settings) {
                    LibraryState(
                        subscriptions = seed.subscriptions,
                        profiles = seed.profiles,
                        selectedProfileId = seed.selectedProfileId,
                    )
                }
            },
        ).payload
    }

    fun seedSyntheticSettings(
        context: Context,
        settings: AppSettings,
    ): AppSettings {
        requireIsolated(context)
        return TestIsolationGuard.prepareBeforeWrite(
            targetPackage = context.packageName,
            paths = listOf(
                context.filesDir.absolutePath,
                context.noBackupFilesDir.absolutePath,
                context.cacheDir.absolutePath,
            ),
            validateFixture = { settings },
            write = { prepared ->
                File(context.noBackupFilesDir, AdaptiveLibraryStamp.HISTORY_FILE_NAME).delete()
                NullSpaceStorage.saveSettings(context, prepared)
            },
        )
    }

    data class SyntheticLibrarySeed<T>(
        val subscriptions: List<SubscriptionGroup> = listOf(SubscriptionGroup.manualGroup()),
        val profiles: List<VpnProfile>,
        val selectedProfileId: String?,
        val settings: AppSettings,
        val payload: T,
    )
}
