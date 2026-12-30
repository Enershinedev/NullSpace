package com.mirage.vpn

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import com.mirage.vpn.ui.backTarget
import com.mirage.vpn.ui.bottomTabs
import com.mirage.vpn.ui.logExportText
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Column
import com.mirage.vpn.core.PingScope
import com.mirage.vpn.core.PingScanMode
import com.mirage.vpn.ui.PinnedPingStatus
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.edit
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
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.ui.AutomaticConnection
import com.mirage.vpn.ui.BackupRestoreDialog
import com.mirage.vpn.ui.HomeScreen
import com.mirage.vpn.ui.LogsScreen
import com.mirage.vpn.ui.MainViewModel
import com.mirage.vpn.ui.isToggleStopState
import com.mirage.vpn.ui.NullSpaceTab
import com.mirage.vpn.ui.NullSpaceTheme
import com.mirage.vpn.ui.QrCodeHelper
import com.mirage.vpn.ui.PendingProfileSwitch
import com.mirage.vpn.ui.ReconnectPlan
import com.mirage.vpn.ui.ReconnectTargetPolicy
import com.mirage.vpn.ui.SettingsScreen
import com.mirage.vpn.ui.VpnStartCoordinator
import kotlinx.coroutines.Dispatchers
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val pendingUiNotice = mutableStateOf<String?>(null)
    private val viewModel by lazy { ViewModelProvider(this)[MainViewModel::class.java] }
    private val startCoordinator: VpnStartCoordinator by lazy {
        VpnStartCoordinator(
            scope = lifecycleScope,
            ioDispatcher = Dispatchers.IO,
            captureStopStamp = VpnIpc::captureStartStamp,
            isStopStampCurrent = VpnIpc::isStartStampCurrent,
            subscribeStop = VpnIpc::addStopListener,
            currentVpnState = { viewModel.vpnState.state },
            cancelAutoSelection = viewModel::cancelAutoSelection,
            currentAutomaticStart = viewModel::currentAutomaticStart,
            finishAutomaticStart = viewModel::finishAutomaticStart,
            awaitSaved = viewModel::awaitSaved,
            validateTunPolicy = {
                val settings = viewModel.settings
                if (TunPolicy.effectiveMode(settings) == com.mirage.vpn.vpn.EffectiveSplitTunnelMode.OFF) {
                    Result.success(Unit)
                } else {
                    withContext(Dispatchers.IO) { runCatching { TunPolicy.resolve(applicationContext, settings); Unit } }
                }
            },
            validateTunPolicyWithOptions = { allowTunReplacement ->
                val settings = viewModel.settings
                if ((!allowTunReplacement && viewModel.vpnState.state == VpnConnectionState.RUNNING) ||
                    TunPolicy.effectiveMode(settings) == com.mirage.vpn.vpn.EffectiveSplitTunnelMode.OFF
                ) {
                    Result.success(Unit)
                } else {
                    withContext(Dispatchers.IO) { runCatching { TunPolicy.resolve(applicationContext, settings); Unit } }
                }
            },
            hasNotificationPermission = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) == PackageManager.PERMISSION_GRANTED
                } else {
                    true
                }
            },
            needsVpnPrepare = { VpnService.prepare(applicationContext) != null },
            launchNotificationPermission = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    startCoordinator.onNotificationPermissionResult(granted = true)
                }
            },
            launchVpnPermission = {
                val prepareIntent = VpnService.prepare(applicationContext)
                if (prepareIntent != null) {
                    vpnPermissionLauncher.launch(prepareIntent)
                } else {
                    startCoordinator.onVpnPermissionResult(granted = true)
                }
            },
            canShowPermissionPrompt = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
            dispatchStart = { profileId, stamp, expectedConfigDigest, canCommit ->
                VpnIpc.startVpnIfCurrent(
                    context = applicationContext,
                    profileId = profileId,
                    stamp = stamp,
                    canCommit = canCommit,
                    expectedConfigDigest = expectedConfigDigest,
                )
            },
            dispatchStartWithAutomatic = { profileId, stamp, automatic, canCommit ->
                val immutableExpectation = automatic?.expectation
                    ?: automatic?.let { req ->
                        com.mirage.vpn.vpn.AutomaticStartExpectation(
                            expectedConfigDigest = req.expectedConfigDigest.orEmpty(),
                            hasNetworkExpectation = true,
                            selectionGeneration = req.generation,
                            expectedSubscriptionId = req.candidate?.profile?.subscriptionId,
                            expectedNetworkRevision = req.candidate?.boundary?.routeSnapshot?.revision,
                            expectedNetworkHandle = req.candidate?.boundary?.routeSnapshot?.networkHandle,
                        )
                    }
                VpnIpc.startVpnIfCurrent(
                    context = applicationContext,
                    profileId = profileId,
                    stamp = stamp,
                    canCommit = canCommit,
                    expectedConfigDigest = automatic?.expectedConfigDigest,
                    automaticExpectation = immutableExpectation,
                    isAutomaticStart = automatic != null,
                )
            },
            dispatchStartWithOptions = { profileId, stamp, automatic, allowTunReplacement, canCommit ->
                val immutableExpectation = automatic?.expectation
                    ?: automatic?.let { req ->
                        com.mirage.vpn.vpn.AutomaticStartExpectation(
                            expectedConfigDigest = req.expectedConfigDigest.orEmpty(),
                            hasNetworkExpectation = true,
                            selectionGeneration = req.generation,
                            expectedSubscriptionId = req.candidate?.profile?.subscriptionId,
                            expectedNetworkRevision = req.candidate?.boundary?.routeSnapshot?.revision,
                            expectedNetworkHandle = req.candidate?.boundary?.routeSnapshot?.networkHandle,
                        )
                    }
                VpnIpc.startVpnIfCurrent(
                    context = applicationContext,
                    profileId = profileId,
                    stamp = stamp,
                    canCommit = canCommit,
                    expectedConfigDigest = automatic?.expectedConfigDigest,
                    automaticExpectation = immutableExpectation,
                    isAutomaticStart = automatic != null,
                    allowTunReplacement = allowTunReplacement,
                )
            },
            isAutomaticCurrentForCommit = viewModel::isAutomaticRequestCurrentForCommitOnIo,
            onMessage = { msg -> pendingUiNotice.value = msg },
            onDispatchFailure = { profileId, err ->
                val msg = com.mirage.vpn.data.LogSanitizer.safeUiErrorMessage(err, "Не удалось запустить VPN-сервис")
                NullSpaceLogger.e(applicationContext, "UI", "Сбой запуска CoreVpnService", mapOf("profileId" to profileId, "code" to com.mirage.vpn.data.LogSanitizer.classifyFailureCode(err)))
                viewModel.showMessage(msg)
                viewModel.refreshVpnState()
            },
            persistSelectionBeforeStart = { profileId, canCommit ->
                viewModel.persistProfileSelectionForStart(profileId, canCommit)
            },
            resolveProfileConfigDigest = { profileId ->
                viewModel.profiles.firstOrNull { it.id == profileId }
                    ?.connectionConfigDigest(viewModel.settings.hy2ViaXray)
            },
            verifyAutomaticCandidate = viewModel::verifyAutomaticRequest,
            currentResetGeneration = viewModel::currentResetGeneration,
        )
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val granted = result.resultCode == RESULT_OK
        if (granted) {
            NullSpaceLogger.i(applicationContext, "Perm", "Разрешение VPN получено")
        } else {
            NullSpaceLogger.w(applicationContext, "Perm", "Пользователь отклонил разрешение VPN", mapOf("resultCode" to result.resultCode))
        }
        startCoordinator.onVpnPermissionResult(granted)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        NullSpaceLogger.i(applicationContext, "Perm", "Результат POST_NOTIFICATIONS", mapOf("granted" to granted))
        startCoordinator.onNotificationPermissionResult(granted)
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

    private fun clearStartPreparation() {
        startCoordinator.clear()
    }

    private fun startVpnFlow(
        profileId: String,
        automatic: AutomaticConnection.Request? = null,
        selectBeforeStart: Boolean = false,
        allowTunReplacement: Boolean = true,
    ) {
        startCoordinator.start(profileId, automatic, selectBeforeStart, allowTunReplacement)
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

    override fun onDestroy() {
        startCoordinator.close()
        super.onDestroy()
    }

    private fun handleIncomingDeepLink(incoming: Intent?) {
        if (incoming == null) return
        if ((incoming.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val uri = incoming.dataString
        incoming.data = null
        if (!uri.isNullOrBlank()) {
            viewModel.requestDeepLinkImport(uri)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingDeepLink(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        if (savedInstanceState == null) {
            handleIncomingDeepLink(intent)
        }
        val appearance = getSharedPreferences("appearance", MODE_PRIVATE)
        if (appearance.contains("accent") || appearance.contains("amoled")) {
            val legacyAccent = appearance.getInt("accent", 0).coerceIn(0, 3)
            val legacyAmoled = appearance.getBoolean("amoled", false)
            viewModel.migrateLegacyAppearance(legacyAccent, legacyAmoled) {
                appearance.edit { clear() }
            }
        }
        setContent {
            val settings = viewModel.settings
            NullSpaceTheme(settings.accent, settings.amoled, settings.reduceMotion) {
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
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            when (intent?.action) {
                                VpnIpc.ACTION_STATE_CHANGED -> {
                                    viewModel.onStateChangedBroadcast(VpnIpc.parseSnapshotWithMeta(intent))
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
                    val packageReceiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            val pkg = intent?.data?.schemeSpecificPart?.trim()?.ifBlank { null }
                            viewModel.onPackageChanged(pkg)
                        }
                    }
                    val packageFilter = IntentFilter().apply {
                        addAction(Intent.ACTION_PACKAGE_ADDED)
                        addAction(Intent.ACTION_PACKAGE_REMOVED)
                        addAction(Intent.ACTION_PACKAGE_REPLACED)
                        addAction(Intent.ACTION_PACKAGE_CHANGED)
                        addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
                        addDataScheme("package")
                    }
                    var receiversRegistered = false
                    fun registerForegroundReceivers() {
                        if (receiversRegistered) return
                        receiversRegistered = true
                        VpnIpc.registerInternalReceiver(
                            this@MainActivity,
                            receiver,
                            VpnIpc.ACTION_STATE_CHANGED,
                            VpnIpc.ACTION_TRAFFIC_STATS,
                            VpnIpc.ACTION_LOGS_UPDATED,
                            VpnIpc.ACTION_LIBRARY_UPDATED,
                        )
                        VpnIpc.requestStateSync(this@MainActivity)
                        runCatching {
                            ContextCompat.registerReceiver(
                                this@MainActivity,
                                packageReceiver,
                                packageFilter,
                                ContextCompat.RECEIVER_NOT_EXPORTED,
                            )
                        }.onFailure { err ->
                            NullSpaceLogger.w(this@MainActivity, "UI", "Ошибка registerReceiver(packageReceiver)", mapOf("code" to com.mirage.vpn.data.LogSanitizer.classifyFailureCode(err)))
                        }
                    }
                    fun unregisterForegroundReceivers() {
                        if (!receiversRegistered) return
                        receiversRegistered = false
                        runCatching { unregisterReceiver(receiver) }.onFailure { err ->
                            NullSpaceLogger.w(this@MainActivity, "UI", "Ошибка unregisterReceiver", mapOf("code" to com.mirage.vpn.data.LogSanitizer.classifyFailureCode(err)))
                        }
                        runCatching { unregisterReceiver(packageReceiver) }.onFailure { err ->
                            NullSpaceLogger.w(this@MainActivity, "UI", "Ошибка unregisterReceiver(packageReceiver)", mapOf("code" to com.mirage.vpn.data.LogSanitizer.classifyFailureCode(err)))
                        }
                    }
                    if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        registerForegroundReceivers()
                    }
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_START -> registerForegroundReceivers()
                            Lifecycle.Event.ON_RESUME -> viewModel.onResumeSync()
                            Lifecycle.Event.ON_PAUSE -> viewModel.onPauseSync()
                            Lifecycle.Event.ON_STOP -> {
                                unregisterForegroundReceivers()
                                viewModel.cancelUnclaimedAutoSelection()
                            }
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                        unregisterForegroundReceivers()
                    }
                }

                val vpnState = viewModel.vpnState
                LaunchedEffect(vpnState.state) {
                    startCoordinator.onVpnStateChanged(vpnState.state)
                }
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
                        startVpnFlow(
                            profileId = request.profileId,
                            automatic = request,
                            allowTunReplacement = viewModel.vpnState.state != VpnConnectionState.RUNNING,
                        )
                    } else {
                        viewModel.finishAutomaticStart(request)
                    }
                }

                val currentTab = viewModel.currentTab
                val subscriptions = viewModel.subscriptions
                val profiles = viewModel.profiles
                LaunchedEffect(profiles, settings.hy2ViaXray, settings.adaptiveResetGeneration) {
                    startCoordinator.onLibraryUpdated { profileId ->
                        profiles.firstOrNull { it.id == profileId }
                            ?.connectionConfigDigest(settings.hy2ViaXray)
                    }
                }

                if (viewModel.settingsSaveFailed) {
                    AlertDialog(
                        onDismissRequest = viewModel::useSavedSettings,
                        title = { Text("Не удалось сохранить настройки") },
                        text = {
                            Text(
                                "Продолжите с сохранёнными значениями. Изменения можно внести повторно.",
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                            )
                        },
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
                        onConfirm = {
                            clearStartPreparation()
                            viewModel.finishBackupRestore(preview, confirmed = true)
                        },
                        onDismiss = { viewModel.finishBackupRestore(preview, confirmed = false) },
                    )
                }

                viewModel.pendingDeepLinkImport?.let { preview ->
                    AlertDialog(
                        onDismissRequest = viewModel::dismissDeepLinkImport,
                        title = { Text("Импортировать по ссылке?") },
                        text = {
                            Text(
                                text = "Внешнее приложение передало: ${preview.targetSummary}. Добавить в библиотеку?",
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { viewModel.confirmDeepLinkImport(preview) }) {
                                Text("Импортировать")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = viewModel::dismissDeepLinkImport) {
                                Text("Отмена")
                            }
                        },
                    )
                }

                var switch by retain { mutableStateOf<PendingProfileSwitch?>(null) }
                var switchAllowsTunReplacement by retain { mutableStateOf(false) }
                val requestProfile: (VpnProfile, Boolean, Boolean) -> Unit = { target, select, allowTunReplacement ->
                    val source = viewModel.vpnState.activeSession()
                    if (source != null && source.profileId != target.id &&
                        viewModel.vpnState.state == VpnConnectionState.RUNNING
                    ) {
                        clearStartPreparation()
                        viewModel.cancelAutoSelection()
                        switchAllowsTunReplacement = allowTunReplacement
                        switch = PendingProfileSwitch(source, target, settings.hy2ViaXray, VpnIpc.captureStartStamp())
                    } else {
                        startVpnFlow(target.id, selectBeforeStart = select, allowTunReplacement = allowTunReplacement)
                        if (select) viewModel.selectTab(NullSpaceTab.HOME)
                    }
                }
                switch?.let { pending ->
                    AlertDialog(
                        onDismissRequest = { switch = null },
                        title = { Text("Сменить профиль?") },
                        text = {
                            Text(
                                "VPN переподключится к профилю «${pending.name}».",
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                if (switch !== pending) return@TextButton
                                val allowReplacement = switchAllowsTunReplacement
                                switch = null
                                if (pending.isCurrent(viewModel.vpnState, viewModel.profiles,
                                        viewModel.settings.hy2ViaXray, VpnIpc::isStartStampCurrent)
                                ) {
                                    startVpnFlow(
                                        pending.id,
                                        selectBeforeStart = true,
                                        allowTunReplacement = allowReplacement,
                                    )
                                    viewModel.selectTab(NullSpaceTab.HOME)
                                } else viewModel.showMessage("Подключение или профиль изменились. Повторите выбор.")
                            }) { Text("Переподключить") }
                        },
                        dismissButton = { TextButton(onClick = { switch = null }) { Text("Отмена") } },
                    )
                }

                val reconnectNow: () -> Unit = {
                    when (val plan = ReconnectTargetPolicy.resolve(vpnState, profiles, settings.selectedProfileId)) {
                        is ReconnectPlan.StartExisting -> {
                            requestProfile(plan.targetProfile, plan.replacesMissingActiveProfile, true)
                        }

                        ReconnectPlan.EmptyLibrary -> {
                            viewModel.showMessage("Нет доступных серверов. Добавьте профиль или остановите VPN.")
                        }
                    }
                }

                var previous by rememberSaveable { mutableStateOf(NullSpaceTab.HOME) }
                val openLogs = {
                    previous = currentTab
                    viewModel.selectTab(NullSpaceTab.LOGS)
                }
                val goBack = {
                    viewModel.selectTab(currentTab.backTarget(previous))
                }
                val homeList = androidx.compose.foundation.lazy.rememberLazyListState()
                val settingsScroll = androidx.compose.foundation.rememberScrollState()
                BackHandler(currentTab != NullSpaceTab.HOME, onBack = goBack)
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                    bottomBar = {
                        if (currentTab in bottomTabs) {
                            OrbitNavigation(currentTab, viewModel.hasPendingReconnectOrFix) { tab ->
                                if (tab == NullSpaceTab.HOME) homeList.requestScrollToItem(0)
                                viewModel.selectTab(tab)
                            }
                        }
                    },
                ) { innerPadding ->
                    Column(modifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding).imePadding()) {
                        if (currentTab == NullSpaceTab.HOME || currentTab == NullSpaceTab.PICKER) {
                            PinnedPingStatus(viewModel)
                        }
                        when (currentTab) {
                            NullSpaceTab.HOME, NullSpaceTab.PICKER, NullSpaceTab.LIBRARY, NullSpaceTab.SERVERS -> HomeScreen(
                                screen = currentTab,
                                onLogs = openLogs,
                                onBack = goBack,
                                onPick = { viewModel.selectTab(NullSpaceTab.PICKER) },
                                homeList = homeList,
                                vpnState = vpnState,
                                trafficStats = viewModel.trafficStats,
                                dns = settings.dnsServer,
                                needsReconnect = viewModel.needsVpnReconnect,
                                needsBaseReturn = viewModel.needsBaseReturn,
                                tunReplacement = viewModel.pendingTunReplacement,
                                invalidSplitTunnelMessage = viewModel.invalidSplitTunnelMessage,
                                onFixSplitTunnel = { viewModel.selectTab(NullSpaceTab.SETTINGS) },
                                subscriptions = subscriptions,
                                profiles = profiles,
                                selectedProfileId = settings.selectedProfileId,
                                isBusy = viewModel.isBusy,
                                isPinging = viewModel.isPinging,
                                testingProfileIds = viewModel.testingProfileIds,
                                tunnelLatencyText = viewModel.tunnelLatency,
                                isTestingActiveTunnel = viewModel.isTestingActiveTunnel,
                                onToggleConnect = {
                                    val now = System.currentTimeMillis()
                                    val isStopAction = isToggleStopState(vpnState.state)
                                    val isCancelAuto = !isStopAction && viewModel.isAutoSelecting
                                    if (!viewModel.markToggleClick(now, isStop = isStopAction || isCancelAuto)) {
                                        NullSpaceLogger.d(this@MainActivity, "UI", "Нажатие кнопки подключения проигнорировано (debounce)", mapOf("state" to vpnState.state.name))
                                    } else {
                                        NullSpaceLogger.i(this@MainActivity, "UI", "Нажатие кнопки подключения", mapOf("state" to vpnState.state.name, "profileId" to settings.selectedProfileId))
                                        if (isCancelAuto) {
                                            viewModel.cancelAutoSelection()
                                            clearStartPreparation()
                                        } else if (isStopAction) {
                                            viewModel.cancelAutoSelection()
                                            clearStartPreparation()
                                            VpnIpc.stopVpn(applicationContext)
                                        } else if (vpnState.state == VpnConnectionState.STOPPED) {
                                            when (
                                                val intent = com.mirage.vpn.vpn.ServerSelectionPolicy.resolveConnectIntent(
                                                    profiles = profiles,
                                                    subscriptions = subscriptions,
                                                    settings = settings,
                                                )
                                            ) {
                                                is com.mirage.vpn.vpn.ConnectIntent.ManualProfile -> startVpnFlow(intent.profile.id)
                                                is com.mirage.vpn.vpn.ConnectIntent.AutoSelect -> viewModel.autoSelectFastest(fromAutoMode = true)
                                                is com.mirage.vpn.vpn.ConnectIntent.SelectionUnavailable -> {
                                                    val msg = if (intent.groupMissing) {
                                                        "Выбранная группа недоступна. Выберите сервер заново или включите «Авто»"
                                                    } else {
                                                        "Выбранный сервер недоступен. Выберите сервер заново или включите «Авто»"
                                                    }
                                                    viewModel.showMessage(msg)
                                                    viewModel.selectTab(NullSpaceTab.PICKER)
                                                }
                                                com.mirage.vpn.vpn.ConnectIntent.NeedsSelectionOrAuto -> {
                                                    viewModel.selectTab(NullSpaceTab.PICKER)
                                                }
                                                com.mirage.vpn.vpn.ConnectIntent.EmptyLibrary -> {
                                                    NullSpaceLogger.w(this@MainActivity, "UI", "Нажатие подключения без доступных профилей")
                                                }
                                            }
                                        } else {
                                            NullSpaceLogger.w(this@MainActivity, "UI", "Нажатие проигнорировано в состоянии STOPPING")
                                        }
                                    }
                                },
                                onReconnectNow = reconnectNow,
                                onAutoSelectFastest = viewModel::autoSelectFastest,
                                onScanQrCamera = { launchQrScanner() },
                                onScanQrGallery = { qrGalleryLauncher.launch("image/*") },
                                onSelectProfile = { profile ->
                                    if (vpnState.state == VpnConnectionState.RUNNING) {
                                        requestProfile(profile, true, false)
                                    } else {
                                        clearStartPreparation()
                                        viewModel.selectProfile(profile)
                                        viewModel.selectTab(NullSpaceTab.HOME)
                                    }
                                },
                                onToggleProfileFavorite = viewModel::toggleProfileFavorite,
                                onRenameProfile = viewModel::renameProfile,
                                onDeleteProfile = viewModel::deleteProfile,
                                hy2ViaXray = settings.hy2ViaXray,
                                onDeepProfileTest = viewModel::startDeepProfileTest,
                                onPingSingleProfile = { profile ->
                                    viewModel.startPartialUrlTest(PingScope.Single(profile.id, profile.name))
                                },
                                onToggleSubscriptionCollapsed = viewModel::toggleSubscriptionCollapsed,
                                onToggleSubscriptionFavorite = viewModel::toggleSubscriptionFavorite,
                                onRenameSubscription = viewModel::renameSubscription,
                                onDeleteSubscription = viewModel::deleteSubscription,
                                onRefreshSubscription = viewModel::refreshSingleSubscription,
                                onPingSubscription = { group ->
                                    viewModel.startPartialUrlTest(PingScope.Subscription(group.id, group.name))
                                },
                                onChangeSubscriptionSort = viewModel::setSubscriptionSort,
                                onImportClipboard = { importFromClipboard() },
                                isImporting = viewModel.isImporting,
                                onImportBatchWithOutcome = viewModel::importBatch,
                                onPingAll = { viewModel.startPartialUrlTest(PingScope.All, PingScanMode.FAST) },
                                onCancelPing = viewModel::cancelUrlTest,
                                onActiveTunnelTest = viewModel::testActiveTunnel,
                                onCopied = { viewModel.showMessage("Скопировано в буфер") },
                                onPingDeepAll = { viewModel.startPartialUrlTest(PingScope.All, PingScanMode.DEEP) },
                                onPingUnreachable = { viewModel.startPartialUrlTest(PingScope.UnreachableOnly, PingScanMode.DEEP) },
                                onPingFavorites = { viewModel.startPartialUrlTest(PingScope.Favorites, PingScanMode.FAST) },
                                selectionMode = settings.selectionMode,
                                autoSelectGroupId = settings.autoSelectGroupId,
                                isAutoSelecting = viewModel.isAutoSelecting,
                                lastAutoSelectionDetails = viewModel.lastAutoSelectionDetails,
                                historyEnabled = settings.qualityDiagnosticsEnabled,
                                suggestAutoAfterImport = viewModel.suggestAutoAfterImport,
                                onSelectAutoMode = { groupId ->
                                    viewModel.selectAutoMode(groupId)
                                    viewModel.selectTab(NullSpaceTab.HOME)
                                },
                                onDismissAutoSuggestion = viewModel::dismissAutoSuggestion,
                                onCancelAutoSelection = {
                                    viewModel.cancelAutoSelection()
                                    clearStartPreparation()
                                },
                            )

                            NullSpaceTab.SETTINGS -> SettingsScreen(
                                scrollState = settingsScroll,
                                updates = { com.mirage.vpn.ui.ReleaseSettings(viewModel.releaseChecks) },
                                onLogs = openLogs,
                                accent = settings.accent,
                                amoled = settings.amoled,
                                onAppearance = { index, black ->
                                    viewModel.updateSettings(
                                        settings.copy(accent = index.coerceIn(0, 3), amoled = black),
                                    )
                                },
                                settings = settings,
                                dnsDraft = viewModel.dnsDraft,
                                onDnsDraftChange = viewModel::onDnsDraftChanged,
                                onDnsPresetSelected = viewModel::onDnsPresetSelected,
                                onDnsResetToDefault = viewModel::onDnsResetToDefault,
                                onDnsDebounce = viewModel::onDnsDebounceElapsed,
                                onDnsDone = viewModel::onDnsDone,
                                onDnsLeaveScreen = viewModel::onDnsLeaveScreen,
                                confirmedDns = viewModel.confirmedDns,
                                reconnectSections = viewModel.reconnectSections,
                                packageRevision = viewModel.packageRevision,
                                connectionRuntime = com.mirage.vpn.ui.ConnectionRuntimeState.fromSnapshot(vpnState),
                                needsReconnect = viewModel.needsVpnReconnect,
                                tunReplacement = viewModel.pendingTunReplacement,
                                lockdownEnabled = vpnState.lockdown,
                                invalidSplitTunnelMessage = viewModel.invalidSplitTunnelMessage,
                                onReconnectNow = reconnectNow,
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
                                onBack = goBack,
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
