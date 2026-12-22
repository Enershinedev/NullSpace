package com.mirage.vpn

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import com.mirage.vpn.ui.OrbitNavigation
import com.mirage.vpn.ui.logExportText
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.mirage.vpn.data.BackupManager
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.ui.AutomaticConnection
import com.mirage.vpn.ui.BackupRestoreDialog
import com.mirage.vpn.ui.HomeScreen
import com.mirage.vpn.ui.LogsScreen
import com.mirage.vpn.ui.MainViewModel
import com.mirage.vpn.ui.NullSpaceTab
import com.mirage.vpn.ui.NullSpaceTheme
import com.mirage.vpn.ui.QrCodeHelper
import com.mirage.vpn.ui.SettingsScreen
import kotlinx.coroutines.Dispatchers
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    companion object {
        private const val KEY_PENDING_PROFILE_ID = "pending_profile_id"
        private const val KEY_PENDING_AUTO_GENERATION = "pending_auto_generation"
    }

    private data class VpnStart(val profileId: String, val automatic: AutomaticConnection.Request? = null)

    private var startPreparation: kotlinx.coroutines.Job? = null
    private var pendingStart: VpnStart? = null
    private val pendingUiNotice = mutableStateOf<String?>(null)
    private val viewModel by lazy { ViewModelProvider(this)[MainViewModel::class.java] }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val request = pendingStart ?: return@registerForActivityResult
        pendingStart = null
        if (!canStartVpn(request)) return@registerForActivityResult
        if (result.resultCode == RESULT_OK) {
            NullSpaceLogger.i(applicationContext, "Perm", "Разрешение VPN получено", mapOf("profileId" to request.profileId))
            dispatchVpnStart(request)
        } else {
            request.automatic?.let(viewModel::finishAutomaticStart)
            NullSpaceLogger.w(applicationContext, "Perm", "Пользователь отклонил разрешение VPN", mapOf("resultCode" to result.resultCode))
            pendingUiNotice.value = "Разрешение VPN не предоставлено"
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        NullSpaceLogger.i(applicationContext, "Perm", "Результат POST_NOTIFICATIONS", mapOf("granted" to granted))
        val request = pendingStart ?: return@registerForActivityResult
        if (canStartVpn(request)) launchVpnWithPrepare(request) else pendingStart = null
    }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents?.trim().orEmpty()
        if (contents.isNotEmpty()) {
            viewModel.importBatch(contents)
        }
    }

    private val qrGalleryLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val decoded = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeStream(stream, null, bounds)
                        val options = BitmapFactory.Options()
                        while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize > 2048) {
                            options.inSampleSize *= 2
                        }
                        contentResolver.openInputStream(uri)?.use {
                            BitmapFactory.decodeStream(it, null, options)
                        }?.let { bmp ->
                            try {
                                QrCodeHelper.decodeQrFromBitmap(bmp)
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }
                }.getOrNull()
            }
            if (!decoded.isNullOrBlank()) {
                viewModel.importBatch(decoded)
            } else {
                viewModel.showMessage("QR-код на изображении не найден")
            }
        }
    }

    private val exportLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        val snapshot = viewModel.exportLines
        viewModel.exportLines = null
        if (uri != null && snapshot != null) {
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val output = checkNotNull(contentResolver.openOutputStream(uri, "wt"))
                        output.bufferedWriter(Charsets.UTF_8).use { it.write(logExportText(snapshot)) }
                    }
                }
                viewModel.showMessage(if (result.isSuccess) "Логи сохранены" else "Ошибка записи. Выберите другую папку")
            }
        }
    }

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        viewModel.exportBackup { json ->
            withContext(Dispatchers.IO) {
                contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: throw IllegalStateException("Не удалось открыть файл для записи")
            }
        }
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val resolver = contentResolver
        viewModel.importBackup { resolver.openInputStream(uri) }
    }

    private fun launchQrScanner() {
        val options = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("Наведите камеру на QR-код")
            .setBeepEnabled(false)
            .setOrientationLocked(true)
        qrScanLauncher.launch(options)
    }

    private fun startServiceSafe(profileId: String): Boolean {
        val res = VpnIpc.startVpn(applicationContext, profileId)
        res.onFailure { err ->
            val msg = err.message ?: "Не удалось запустить VPN-сервис"
            NullSpaceLogger.e(applicationContext, "UI", "Сбой запуска CoreVpnService", mapOf("profileId" to profileId), err)
            viewModel.showMessage(msg)
            viewModel.refreshVpnState()
        }
        return res.isSuccess
    }

    private fun clearStartPreparation() {
        startPreparation?.cancel()
        startPreparation = null
        pendingStart = null
    }

    private fun canStartVpn(request: VpnStart): Boolean =
        request.automatic == null || request.automatic == viewModel.currentAutomaticStart()

    private fun dispatchVpnStart(request: VpnStart) {
        if (request.automatic == null || viewModel.finishAutomaticStart(request.automatic)) {
            startServiceSafe(request.profileId)
        }
    }

    private fun startVpnFlow(profileId: String, automatic: AutomaticConnection.Request? = null) {
        if (automatic == null) viewModel.cancelAutoSelection()
        clearStartPreparation()
        val request = VpnStart(profileId, automatic)
        startPreparation = lifecycleScope.launch {
            try {
                if (!viewModel.awaitSaved()) {
                    return@launch
                }
                val settings = viewModel.settings
                if (settings.splitTunnelMode == com.mirage.vpn.data.SplitTunnelMode.INCLUDE) {
                    val validation = withContext(Dispatchers.IO) { runCatching { TunPolicy.resolve(applicationContext, settings) } }
                    if (validation.isFailure) {
                        if (canStartVpn(request)) viewModel.showMessage(validation.exceptionOrNull()?.message ?: "Проверьте список приложений")
                        return@launch
                    }
                }
                if (canStartVpn(request) && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    requestPermissions(request)
                }
            } finally {
                if (automatic != null && pendingStart != request) viewModel.finishAutomaticStart(automatic)
            }
        }
    }

    private fun requestPermissions(request: VpnStart) {
        pendingStart = request
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        launchVpnWithPrepare(request)
    }

    private fun launchVpnWithPrepare(request: VpnStart) {
        val prepareIntent = VpnService.prepare(applicationContext)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            pendingStart = null
            dispatchVpnStart(request)
        }
    }

    private fun importFromClipboard() {
        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm?.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        } else {
            ""
        }
        if (text.isEmpty()) {
            viewModel.showMessage("Буфер обмена пуст")
            return
        }
        viewModel.importBatch(text)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingStart?.let { request ->
            outState.putString(KEY_PENDING_PROFILE_ID, request.profileId)
            request.automatic?.let { outState.putLong(KEY_PENDING_AUTO_GENERATION, it.generation) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.dataString?.let(viewModel::handleDeepLink)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        savedInstanceState?.getString(KEY_PENDING_PROFILE_ID)?.let { profileId ->
            if (savedInstanceState.containsKey(KEY_PENDING_AUTO_GENERATION)) {
                val automatic = AutomaticConnection.Request(savedInstanceState.getLong(KEY_PENDING_AUTO_GENERATION), profileId)
                if (viewModel.currentAutomaticStart() == automatic) pendingStart = VpnStart(profileId, automatic)
            } else {
                pendingStart = VpnStart(profileId)
            }
        }
        if (savedInstanceState == null) {
            intent?.dataString?.let(viewModel::handleDeepLink)
        }
        val appearance = getSharedPreferences("appearance", MODE_PRIVATE)
        if (appearance.contains("accent") || appearance.contains("amoled")) {
            val legacyAccent = appearance.getInt("accent", 0).coerceIn(0, 3)
            val legacyAmoled = appearance.getBoolean("amoled", false)
            viewModel.migrateLegacyAppearance(legacyAccent, legacyAmoled)
            appearance.edit().clear().apply()
        }
        setContent {
            val settings = viewModel.settings
            NullSpaceTheme(settings.accent, settings.amoled) {
                val snackbarHostState = remember { SnackbarHostState() }
                val lifecycleOwner = LocalLifecycleOwner.current
                val activityNotice by pendingUiNotice
                val vmNotice = viewModel.uiNotice

                LaunchedEffect(activityNotice) {
                    val msg = activityNotice ?: return@LaunchedEffect
                    snackbarHostState.showSnackbar(msg)
                    pendingUiNotice.value = null
                }

                LaunchedEffect(vmNotice) {
                    val msg = vmNotice ?: return@LaunchedEffect
                    snackbarHostState.showSnackbar(msg)
                    viewModel.consumeNotice()
                }

                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            viewModel.onResumeSync()
                        } else if (event == Lifecycle.Event.ON_PAUSE) {
                            viewModel.onPauseSync()
                        } else if (event == Lifecycle.Event.ON_STOP) {
                            viewModel.cancelUnclaimedAutoSelection()
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                val vpnState = viewModel.vpnState
                LaunchedEffect(lifecycleOwner) {
                    lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        while (true) {
                            delay(5_000)
                            viewModel.pollVpnState()
                        }
                    }
                }
                val pendingConnection = viewModel.pendingConnection
                LaunchedEffect(pendingConnection, lifecycleOwner) {
                    val request = pendingConnection ?: return@LaunchedEffect
                    if (!viewModel.claimConnection(request)) return@LaunchedEffect
                    if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        startVpnFlow(request.profileId, request)
                    } else {
                        viewModel.finishAutomaticStart(request)
                    }
                }

                DisposableEffect(Unit) {
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            when (intent?.action) {
                                VpnIpc.ACTION_STATE_CHANGED -> {
                                    viewModel.onStateChangedBroadcast(VpnIpc.parseSnapshotFromIntent(intent))
                                }

                                VpnIpc.ACTION_TRAFFIC_STATS -> {
                                    viewModel.onTrafficStatsBroadcast(VpnIpc.parseTrafficStatsFromIntent(intent))
                                }

                                VpnIpc.ACTION_LOGS_UPDATED -> {
                                    viewModel.onLogsBroadcastReceived()
                                }

                                VpnIpc.ACTION_LIBRARY_UPDATED -> {
                                    viewModel.onLibraryBroadcastReceived()
                                }
                            }
                        }
                    }
                    VpnIpc.registerInternalReceiver(
                        this@MainActivity,
                        receiver,
                        VpnIpc.ACTION_STATE_CHANGED,
                        VpnIpc.ACTION_TRAFFIC_STATS,
                        VpnIpc.ACTION_LOGS_UPDATED,
                        VpnIpc.ACTION_LIBRARY_UPDATED,
                    )
                    VpnIpc.requestStateSync(this@MainActivity)
                    onDispose {
                        runCatching { unregisterReceiver(receiver) }.onFailure { err ->
                            NullSpaceLogger.w(this@MainActivity, "UI", "Ошибка unregisterReceiver", throwable = err)
                        }
                    }
                }

                val currentTab = viewModel.currentTab
                val subscriptions = viewModel.subscriptions
                val profiles = viewModel.profiles

                if (viewModel.settingsSaveFailed) {
                    AlertDialog(
                        onDismissRequest = viewModel::useSavedSettings,
                        title = { Text("Не удалось сохранить настройки") },
                        text = { Text("Продолжите с сохранёнными значениями. Изменения можно внести повторно.") },
                        confirmButton = {
                            TextButton(onClick = viewModel::useSavedSettings) { Text("Использовать сохранённые") }
                        },
                    )
                }

                viewModel.backupRestorePreview?.let { preview ->
                    BackupRestoreDialog(
                        preview = preview,
                        currentProfiles = profiles.size,
                        currentGroups = subscriptions.size,
                        onConfirm = { viewModel.finishBackupRestore(preview, confirmed = true) },
                        onDismiss = { viewModel.finishBackupRestore(preview, confirmed = false) },
                    )
                }

                var previous by rememberSaveable { mutableStateOf(NullSpaceTab.HOME) }
                val openLogs = {
                    previous = currentTab
                    viewModel.selectTab(NullSpaceTab.LOGS)
                }
                BackHandler(currentTab != NullSpaceTab.HOME) {
                    viewModel.selectTab(if (currentTab == NullSpaceTab.LOGS) previous else NullSpaceTab.HOME)
                }
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                    bottomBar = {
                        OrbitNavigation(if (currentTab == NullSpaceTab.LOGS) previous else currentTab,
                            viewModel.needsVpnReconnect) { viewModel.selectTab(it) }
                    },
                ) { innerPadding ->
                    Box(modifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding).imePadding()) {
                        when (currentTab) {
                            NullSpaceTab.HOME, NullSpaceTab.SERVERS -> HomeScreen(
                                home = currentTab == NullSpaceTab.HOME,
                                onLogs = openLogs,
                                onServers = { viewModel.selectTab(NullSpaceTab.SERVERS) },
                                vpnState = vpnState,
                                trafficStats = viewModel.trafficStats,
                                dns = settings.dnsServer,
                                needsReconnect = viewModel.needsVpnReconnect,
                                needsBaseReturn = viewModel.needsBaseReturn,
                                subscriptions = subscriptions,
                                profiles = profiles,
                                selectedProfileId = settings.selectedProfileId,
                                favoritesCollapsed = settings.favoritesCollapsed,
                                isBusy = viewModel.isBusy,
                                isPinging = viewModel.isPinging,
                                testingProfileIds = viewModel.testingProfileIds,
                                tunnelLatencyText = viewModel.tunnelLatency,
                                onToggleConnect = {
                                    val now = System.currentTimeMillis()
                                    if (!viewModel.markToggleClick(now)) {
                                        NullSpaceLogger.d(this@MainActivity, "UI", "Нажатие кнопки подключения проигнорировано (debounce)", mapOf("state" to vpnState.state.name))
                                    } else {
                                        NullSpaceLogger.i(this@MainActivity, "UI", "Нажатие кнопки подключения", mapOf("state" to vpnState.state.name, "profileId" to settings.selectedProfileId))
                                        if (vpnState.state == VpnConnectionState.RUNNING ||
                                            vpnState.state == VpnConnectionState.STARTING
                                        ) {
                                            viewModel.cancelAutoSelection()
                                            clearStartPreparation()
                                            VpnIpc.stopVpn(applicationContext)
                                        } else if (vpnState.state == VpnConnectionState.STOPPED) {
                                            val target = profiles.firstOrNull { it.id == settings.selectedProfileId }
                                                ?: profiles.firstOrNull()
                                            if (target != null) {
                                                startVpnFlow(target.id)
                                            } else {
                                                NullSpaceLogger.w(this@MainActivity, "UI", "Нажатие подключения без доступных профилей")
                                            }
                                        } else {
                                            NullSpaceLogger.w(this@MainActivity, "UI", "Нажатие проигнорировано в состоянии STOPPING")
                                        }
                                    }
                                },
                                onReconnectNow = {
                                    val targetId = vpnState.profileId ?: settings.selectedProfileId
                                    if (targetId != null) {
                                        startVpnFlow(targetId)
                                    }
                                },
                                onAutoSelectFastest = viewModel::autoSelectFastest,
                                onScanQrCamera = { launchQrScanner() },
                                onScanQrGallery = { qrGalleryLauncher.launch("image/*") },
                                onSelectProfile = { profile ->
                                    clearStartPreparation()
                                    viewModel.selectProfile(profile)
                                    if (vpnState.state == VpnConnectionState.RUNNING) {
                                        startVpnFlow(profile.id)
                                    }
                                    viewModel.selectTab(NullSpaceTab.HOME)
                                },
                                onToggleProfileFavorite = viewModel::toggleProfileFavorite,
                                onRenameProfile = viewModel::renameProfile,
                                onDeleteProfile = viewModel::deleteProfile,
                                hy2ViaXray = settings.hy2ViaXray,
                                onDeepProfileTest = viewModel::startDeepProfileTest,
                                onPingSingleProfile = { profile ->
                                    viewModel.startUrlTest(listOf(profile), label = profile.name)
                                },
                                onToggleSubscriptionCollapsed = viewModel::toggleSubscriptionCollapsed,
                                onToggleSubscriptionFavorite = viewModel::toggleSubscriptionFavorite,
                                onRenameSubscription = viewModel::renameSubscription,
                                onDeleteSubscription = viewModel::deleteSubscription,
                                onRefreshSubscription = viewModel::refreshSingleSubscription,
                                onPingSubscription = { group ->
                                    val groupProfiles = profiles.filter { it.subscriptionId == group.id }
                                    viewModel.startUrlTest(groupProfiles, label = group.name)
                                },
                                onChangeSubscriptionSort = viewModel::setSubscriptionSort,
                                onToggleFavoritesCollapsed = viewModel::toggleFavoritesCollapsed,
                                onImportClipboard = { importFromClipboard() },
                                onImportBatch = viewModel::importBatch,
                                onPingAll = { viewModel.startUrlTest(profiles, label = "all") },
                                onCancelPing = viewModel::cancelUrlTest,
                                onActiveTunnelTest = viewModel::testActiveTunnel,
                                onCopied = { viewModel.showMessage("Скопировано в буфер") },
                            )

                            NullSpaceTab.SETTINGS -> SettingsScreen(
                                onLogs = openLogs,
                                accent = settings.accent,
                                amoled = settings.amoled,
                                onAppearance = { index, black ->
                                    viewModel.updateSettings(
                                        settings.copy(accent = index.coerceIn(0, 3), amoled = black),
                                    )
                                },
                                settings = settings,
                                failoverChecking = vpnState.state == VpnConnectionState.RUNNING &&
                                    vpnState.socksPort > 0 && vpnState.failoverActive,
                                adaptiveActive = vpnState.state == VpnConnectionState.RUNNING && vpnState.adaptiveActive,
                                needsReconnect = viewModel.needsVpnReconnect,
                                onReconnectNow = {
                                    val targetId = vpnState.profileId ?: settings.selectedProfileId
                                    if (targetId != null) {
                                        startVpnFlow(targetId)
                                    }
                                },
                                onUpdateSettings = viewModel::updateSettings,
                                onResetAdaptiveHistory = viewModel::resetAdaptiveHistory,
                                backupInProgress = viewModel.backupInProgress,
                                onExportBackup = {
                                    exportBackupLauncher.launch(BackupManager.defaultBackupFileName())
                                },
                                onImportBackup = {
                                    importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                                },
                            )

                            NullSpaceTab.LOGS -> LogsScreen(
                                logs = viewModel.logs,
                                onBack = { viewModel.selectTab(previous) },
                                onExport = { lines ->
                                    viewModel.exportLines = lines
                                    exportLogsLauncher.launch("NullSpace-${System.currentTimeMillis()}.txt")
                                },
                                onClear = viewModel::clearLogs,
                                onCopied = {
                                    viewModel.showMessage("Логи скопированы в буфер")
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
