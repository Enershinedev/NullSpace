package com.mirage.vpn.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.hasAutoNativeHy2Consent
import com.mirage.vpn.data.hasDualSlotConsent
import com.mirage.vpn.data.hasExperimentsConsent
import com.mirage.vpn.data.withAutoNativeHy2Consent
import com.mirage.vpn.data.withDualSlotConsent
import com.mirage.vpn.data.withExperimentsConsent
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import com.mirage.vpn.data.AutoUpdateMode
import com.mirage.vpn.data.AutoUpdateScheduleCalc
import com.mirage.vpn.data.BackupRestorePreview
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.parser.NetworkValidators
import com.mirage.vpn.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private data class DnsPreset(
    val label: String,
    val value: String,
)

private val dnsPresets = listOf(
    DnsPreset("По умолчанию", NetworkValidators.DEFAULT_DNS_STRING),
    DnsPreset("Cloudflare", "1.1.1.1, 1.0.0.1"),
    DnsPreset("Google", "8.8.8.8, 8.8.4.4"),
    DnsPreset("Quad9", "9.9.9.9"),
)

private val intervalPresets = listOf(
    60 to "Раз в час",
    360 to "Каждые 6 ч",
    720 to "Каждые 12 ч",
    1440 to "Раз в сутки",
)

private val mtuPresets = listOf(1220, 1240, 1280, 1400)

@Composable
fun SettingsScreen(
    accent: Int,
    amoled: Boolean,
    onAppearance: (Int, Boolean) -> Unit,
    onLogs: () -> Unit,
    settings: AppSettings,
    dnsDraft: String = settings.dnsServer,
    confirmedDns: String = settings.dnsServer,
    reconnectSections: ReconnectSections = ReconnectSections(),
    onDnsDraftChange: (String) -> Unit = {},
    onDnsPresetSelected: (String) -> Unit = {},
    onDnsResetToDefault: () -> Unit = {},
    onDnsDebounce: () -> Unit = {},
    onDnsDone: () -> Unit = {},
    onDnsLeaveScreen: (Boolean) -> Unit = {},
    packageRevision: Long = 0L,
    connectionRuntime: ConnectionRuntimeState = ConnectionRuntimeState(),
    needsReconnect: Boolean = false,
    tunReplacement: com.mirage.vpn.vpn.TunReplacementKind = com.mirage.vpn.vpn.TunReplacementKind.NONE,
    lockdownEnabled: Boolean = false,
    invalidSplitTunnelMessage: String? = null,
    onReconnectNow: () -> Unit = {},
    onUpdateSettings: (AppSettings) -> Unit,
    onResetAdaptiveHistory: () -> Unit = {},
    onExportBackup: () -> Unit = {},
    onImportBackup: () -> Unit = {},
    backupInProgress: Boolean = false,
    splitAppCatalogLoader: SplitAppCatalogLoader? = null,
    appIconLoader: AppIconLoader<LoadedAppIcon>? = null,
    filterDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val latestSettings by rememberUpdatedState(settings)
    val catalogLoader = splitAppCatalogLoader ?: remember(context) {
        PackageManagerSplitAppCatalogLoader(context.applicationContext)
    }
    val iconLoader = appIconLoader ?: remember(context) {
        AppIconRegistry.get(context.applicationContext)
    }
    var splitDraft by rememberSaveable(stateSaver = SplitPickerDraftSaver) { mutableStateOf<SplitPickerDraft?>(null) }
    var resumeCount by remember { mutableIntStateOf(0) }
    var splitCheckJob by remember { mutableStateOf<Job?>(null) }
    fun requestSplitChange(enabled: Boolean? = null, mode: SplitTunnelMode? = null) {
        val snapshot = latestSettings
        splitCheckJob?.cancel()
        splitCheckJob = coroutineScope.launch {
            val outcome = try {
                if (mode != null) {
                    SplitSelection.evaluateSelectMode(snapshot, mode, catalogLoader::hasAvailableExternalUid) { latestSettings }
                } else {
                    SplitSelection.evaluateToggleEnabled(snapshot, requireNotNull(enabled), catalogLoader::hasAvailableExternalUid) { latestSettings }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Leave the original settings intact and allow a fresh catalog query.
                SplitActionOutcome.OpenDraft(SplitSelection.openFixIncludeDraft(snapshot).copy(targetEnabled = true))
            }
            ensureActive()
            if (latestSettings.adaptiveResetGeneration != snapshot.adaptiveResetGeneration) return@launch
            when (outcome) {
                is SplitActionOutcome.Save -> onUpdateSettings(outcome.updatedSettings)
                is SplitActionOutcome.OpenDraft -> splitDraft = outcome.draft
                SplitActionOutcome.NoChange, SplitActionOutcome.StaleLibrary -> Unit
            }
        }
    }
    DisposableEffect(packageRevision, resumeCount, catalogLoader) {
        onDispose { splitCheckJob?.cancel() }
    }
    var showCustomIntervalDialog by remember { mutableStateOf(false) }
    var showDailyTimeDialog by remember { mutableStateOf(false) }
    var showBackupExportDialog by rememberSaveable { mutableStateOf(false) }

    if (showBackupExportDialog) {
        AlertDialog(
            onDismissRequest = { showBackupExportDialog = false },
            title = { Text("Сохранить в файл") },
            text = {
                Text("В файле есть ссылки на подписки, ключи доступа и список отмеченных приложений. Храните его в безопасном месте и никому не отправляйте.")
            },
            confirmButton = {
                TextButton(onClick = {
                    showBackupExportDialog = false
                    onExportBackup()
                }) { Text("Продолжить") }
            },
            dismissButton = {
                TextButton(onClick = { showBackupExportDialog = false }) { Text("Отмена") }
            },
        )
    }

    val pm = remember { context.getSystemService(PowerManager::class.java) }
    var ignoringBattery by remember {
        mutableStateOf(pm?.isIgnoringBatteryOptimizations(context.packageName) == true)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) splitCheckJob?.cancel()
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeCount++
                ignoringBattery = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val dateTimeFormat = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(if (amoled) Color.Black else ProfileStyle.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp).padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            ProfileText("Настройки", 22, bold = true, modifier = Modifier.weight(1f).semantics { heading() })
        }
        if (invalidSplitTunnelMessage != null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = NullSpacePalette.CardSurface),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = invalidSplitTunnelMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.Connecting,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                    )
                    Button(onClick = { splitDraft = SplitSelection.openFixIncludeDraft(latestSettings) }) {
                        Text("Исправить список", maxLines = 1)
                    }
                }
            }
        } else if (needsReconnect) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = NullSpacePalette.CardSurface),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Новые настройки ещё не действуют. Переподключите VPN, чтобы применить их.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.Connecting,
                    )
                    if (!lockdownEnabled && tunReplacement != com.mirage.vpn.vpn.TunReplacementKind.NONE) {
                        Text(
                            text = when (tunReplacement) {
                                com.mirage.vpn.vpn.TunReplacementKind.APP_RULES ->
                                    "Без системной блокировки Android при смене списка приложений возможен краткий прямой выход трафика во время пересоздания TUN. Включите «Блокировать подключения без VPN» в настройках Android для непрерывной защиты (исключённые приложения могут остаться без интернета)."
                                com.mirage.vpn.vpn.TunReplacementKind.LINK_PROPERTIES ->
                                    "Без системной блокировки Android при изменении параметров сети (IPv6, DNS, LAN, MTU) возможен краткий прямой выход трафика во время замены TUN."
                                com.mirage.vpn.vpn.TunReplacementKind.NONE -> ""
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = NullSpacePalette.TextSecondary,
                        )
                    }
                    Button(
                        onClick = onReconnectNow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Переподключить VPN", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        SettingsGroup("Подключение") {
            SettingsSection(
                "Запуск и работа в фоне",
                if (settings.autoConnectOnBoot) "Автозапуск включён" else "Автозапуск выключен",
                R.drawable.ic_power,
            ) {
                SwitchRow(
                    title = "Подключаться после перезагрузки",
                    subtitle = "Когда телефон включится, NullSpace попробует подключиться к выбранному серверу.",
                    checked = settings.autoConnectOnBoot,
                    onCheckedChange = { onUpdateSettings(settings.copy(autoConnectOnBoot = it)) },
                )
                OutlinedButton(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
                        }
                    },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        Text("Настроить постоянный VPN")
                        Text(
                            "В настройках Android можно запретить выход в интернет без VPN.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (ignoringBattery) {
                    Text("Работа в фоне разрешена", color = NullSpacePalette.TextSecondary)
                } else {
                    Text(
                        text = "Android ограничивает работу в фоне",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Из-за экономии заряда VPN может отключаться, а подписки — обновляться с задержкой.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.Connecting,
                    )
                    Button(
                        onClick = {
                            val directIntent = Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${context.packageName}"),
                            )
                            val launched = runCatching { context.startActivity(directIntent) }.isSuccess
                            if (!launched) {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Разрешить работу в фоне", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            val connectionUi = ConnectionSettingsLogic.buildUiState(
                settings = settings,
                runtime = connectionRuntime,
                needsReconnect = needsReconnect,
            )
            SettingsSection(
                "Проверка связи",
                connectionUi.sectionSummary,
                R.drawable.ic_pulse,
            ) {
                Text(
                    text = "Проверять связь",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Выберите, как часто проверять доступ в интернет через VPN.",
                    style = MaterialTheme.typography.bodySmall,
                    color = NullSpacePalette.TextSecondary,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ConnectionCheckMode.entries.forEach { mode ->
                        SplitRadioRow(
                            title = mode.title,
                            subtitle = mode.subtitle,
                            selected = connectionUi.checkMode == mode,
                            onClick = {
                                val next = ConnectionSettingsLogic.applyCheckMode(settings, mode)
                                if (next != settings) {
                                    onUpdateSettings(next)
                                }
                            },
                        )
                    }
                }
                connectionUi.checkModeNote?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.TextSecondary,
                    )
                }
                SwitchRow(
                    title = "Сменить сервер при сбое",
                    subtitle = connectionUi.failoverSubtitle,
                    checked = settings.autoFailoverEnabled,
                    onCheckedChange = {
                        onUpdateSettings(ConnectionSettingsLogic.applyAutoFailover(settings, it))
                    },
                )
                Text(
                    text = "Уведомления",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ConnectionAlertMode.entries.forEach { mode ->
                        SplitRadioRow(
                            title = mode.title,
                            subtitle = null,
                            selected = connectionUi.alertMode == mode,
                            enabled = connectionUi.alertsEnabled,
                            onClick = {
                                val next = ConnectionSettingsLogic.applyAlertMode(settings, mode)
                                if (next != settings) {
                                    onUpdateSettings(next)
                                }
                            },
                        )
                    }
                }
                Text(
                    text = connectionUi.alertsNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = NullSpacePalette.TextSecondary,
                )
                Advanced("Расширенные") {
                    if (connectionUi.showCheckInterval) {
                        Text(
                            "Как часто проверять",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "Частые проверки быстрее замечают сбой, но расходуют больше трафика.",
                            style = MaterialTheme.typography.bodySmall,
                            color = NullSpacePalette.TextSecondary,
                        )
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            com.mirage.vpn.data.checkIntervals.forEach { seconds ->
                                FilterChip(
                                    selected = settings.checkIntervalSec == seconds,
                                    onClick = {
                                        val next = ConnectionSettingsLogic.applyCheckInterval(settings, seconds)
                                        if (next != settings) {
                                            onUpdateSettings(next)
                                        }
                                    },
                                    label = { Text("$seconds с") },
                                )
                            }
                        }
                        connectionUi.intervalNote?.let { note ->
                            Text(
                                text = note,
                                style = MaterialTheme.typography.bodySmall,
                                color = NullSpacePalette.TextSecondary,
                            )
                        }
                    }
                    SwitchRow(
                        title = "Записывать качество связи",
                        subtitle = "Сохранять результаты на телефоне. Помогает разобраться, почему связь прерывается.",
                        checked = settings.qualityDiagnosticsEnabled,
                        onCheckedChange = { onUpdateSettings(settings.copy(qualityDiagnosticsEnabled = it)) },
                    )
                }
                if (connectionUi.showAdaptiveSection) {
                    Advanced(if (connectionUi.showDebugControls) "Тестовые функции" else "Восстановление связи") {
                        SwitchRow(
                            title = "Искать рабочее подключение",
                            subtitle = listOfNotNull(
                                "При сбое проверять запасные варианты. Это расходует трафик и может занять ещё одно подключение по подписке.",
                                connectionUi.adaptiveStateNote,
                            ).joinToString(" "),
                            checked = settings.adaptiveRecovery,
                            onCheckedChange = { onUpdateSettings(settings.copy(adaptiveRecovery = it)) },
                        )
                        SwitchRow(
                            title = "Запоминать, что помогло",
                            subtitle = "Если связь дважды подтвердилась, сохранить удачный вариант на телефоне и попробовать его раньше в следующий раз.",
                            checked = settings.adaptiveRemember,
                            onCheckedChange = { onUpdateSettings(settings.copy(adaptiveRemember = it)) },
                        )
                        SwitchRow(
                            title = "Учитывать мобильного оператора",
                            subtitle = if (settings.adaptiveRemember) {
                                "Различать сети по коду оператора, когда активна одна SIM-карта."
                            } else {
                                "Сначала включите запоминание."
                            },
                            checked = settings.adaptiveRemember && settings.adaptiveCarrierHint,
                            enabled = settings.adaptiveRemember,
                            onCheckedChange = { onUpdateSettings(settings.copy(adaptiveCarrierHint = it)) },
                        )
                        SwitchRow(
                            title = "Искать в других подписках",
                            subtitle = if (settings.autoFailoverEnabled) {
                                "Если подходящего сервера нет, разрешить поиск в других подписках."
                            } else {
                                "Сначала включите смену сервера при сбое."
                            },
                            checked = settings.autoFailoverEnabled && settings.adaptiveOtherGroups,
                            enabled = settings.autoFailoverEnabled,
                            onCheckedChange = { onUpdateSettings(settings.copy(adaptiveOtherGroups = it)) },
                        )
                        if (connectionUi.showDebugControls) {
                            SwitchRow(
                                title = "Проверять два варианта одновременно",
                                subtitle = if (AdaptiveFeatures.maxProbeSlots >= 2) {
                                    "Доступно проверок одновременно — ${AdaptiveFeatures.maxProbeSlots}."
                                } else {
                                    "Сейчас доступна одна проверка за раз. Согласие сохранится на будущее."
                                },
                                checked = settings.hasDualSlotConsent(),
                                onCheckedChange = { onUpdateSettings(settings.withDualSlotConsent(it)) },
                            )
                            SwitchRow(
                                title = "Разрешить отдельную проверку Hysteria 2",
                                subtitle = if (AdaptiveRuntimeFeatures.automaticNativeHy2Enabled) {
                                    "В этой сборке автоматическая проверка доступна."
                                } else {
                                    "В этой сборке автоматическая проверка недоступна. Согласие сохранится на будущее."
                                },
                                checked = settings.hasAutoNativeHy2Consent(),
                                onCheckedChange = { onUpdateSettings(settings.withAutoNativeHy2Consent(it)) },
                            )
                            SwitchRow(
                                title = "Пробовать тестовые способы подключения",
                                subtitle = "Для совместимых серверов можно пробовать другие способы соединения. Они могут не сработать.",
                                checked = settings.hasExperimentsConsent(),
                                onCheckedChange = { onUpdateSettings(settings.withExperimentsConsent(it)) },
                            )
                        } else if (connectionUi.showReleaseExperimentsSetting) {
                            SwitchRow(
                                title = "Пробовать тестовые способы подключения",
                                subtitle = "Для совместимых серверов можно пробовать другие способы соединения. Они могут не сработать.",
                                checked = settings.hasExperimentsConsent(),
                                onCheckedChange = { onUpdateSettings(settings.withExperimentsConsent(it)) },
                            )
                        }
                        OutlinedButton(
                            onClick = onResetAdaptiveHistory,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Забыть удачные варианты")
                        }
                    }
                }
            }

            SettingsSection(
                "Сеть и адреса сайтов",
                "Как открывать сайты и подключаться к устройствам рядом",
                R.drawable.ic_servers,
            ) {
                val focusManager = LocalFocusManager.current
                val activity = context as? Activity
                val dnsValid = NetworkValidators.isValidDnsList(dnsDraft)
                val latestOnDebounce by rememberUpdatedState(onDnsDebounce)
                val latestOnLeave by rememberUpdatedState(onDnsLeaveScreen)
                LaunchedEffect(dnsDraft) {
                    if (dnsDraft != settings.dnsServer) {
                        delay(DnsDraftController.DEBOUNCE_MS)
                        latestOnDebounce()
                    }
                }
                DisposableEffect(Unit) {
                    onDispose {
                        latestOnLeave(activity?.isChangingConfigurations == true)
                    }
                }
                if (needsReconnect && reconnectSections.network) ReconnectHint()
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        text = "Поиск адресов сайтов (DNS)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (dnsDraft != NetworkValidators.DEFAULT_DNS_STRING ||
                        settings.dnsServer != NetworkValidators.DEFAULT_DNS_STRING
                    ) {
                        TextButton(onClick = onDnsResetToDefault) {
                            Text("Вернуть стандартные", maxLines = 1)
                        }
                    }
                }
                Text(
                    text = "DNS помогает найти сайт по имени. Если сайты открываются, оставьте стандартный вариант.",
                    style = MaterialTheme.typography.bodySmall,
                    color = NullSpacePalette.TextSecondary,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    dnsPresets.forEach { preset ->
                        FilterChip(
                            selected = dnsDraft.trim() == preset.value,
                            onClick = { onDnsPresetSelected(preset.value) },
                            label = { Text(preset.label, maxLines = 1) },
                        )
                    }
                }
                OutlinedTextField(
                    value = dnsDraft,
                    onValueChange = onDnsDraftChange,
                    label = { Text("Адреса через запятую") },
                    placeholder = { Text("Например, 1.1.1.1, 8.8.8.8") },
                    isError = !dnsValid,
                    supportingText = {
                        Text(
                            when {
                                !dnsValid -> "Используйте адреса IPv4 через запятую. Изменения не сохранены. Сохранено ранее — $confirmedDns."
                                dnsDraft.trim() != confirmedDns.trim() -> "Используйте адреса IPv4. Сохранено ранее — $confirmedDns."
                                confirmedDns.trim() == NetworkValidators.DEFAULT_DNS_STRING ->
                                    "Основные адреса 1.1.1.1 и 8.8.8.8, запасные 1.0.0.1 и 8.8.4.4"
                                else -> "Сохранено — $confirmedDns."
                            },
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            onDnsDone()
                            focusManager.clearFocus()
                        },
                    ),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                )
                SwitchRow(
                    title = "Подключаться к устройствам напрямую",
                    subtitle = "Принтеры, роутер и другие адреса локальной сети будут доступны в обход VPN. Некоторые внутренние адреса оператора тоже пойдут напрямую.",
                    checked = settings.bypassLan,
                    onCheckedChange = { onUpdateSettings(settings.copy(bypassLan = it)) },
                )
                Advanced("Дополнительные настройки сети") {
                    Text(
                        text = "Меняйте их, если есть проблемы с подключением.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.TextSecondary,
                    )
                    SwitchRow(
                        title = "Использовать Xray для Hysteria 2",
                        subtitle = "Если сервер несовместим, приложение попробует другой способ подключения.",
                        checked = settings.hy2ViaXray,
                        onCheckedChange = { onUpdateSettings(settings.copy(hy2ViaXray = it)) },
                    )
                    Text(
                        text = "Как находится VPN-сервер: Xray использует первый адрес DNS из списка. При отдельном запуске Hysteria 2 адрес сервера ищет Android.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.TextSecondary,
                    )
                    SwitchRow(
                        title = "Передавать IPv6 через VPN",
                        subtitle = "Включите, если сайту нужен этот тип адреса. Когда опция выключена, Android блокирует IPv6 для приложений внутри VPN.",
                        checked = settings.ipv6Enabled,
                        onCheckedChange = { onUpdateSettings(settings.copy(ipv6Enabled = it)) },
                    )
                    var sliderMtu by remember(settings.mtu) { mutableFloatStateOf(settings.mtu.toFloat()) }
                    val displayedMtu = sliderMtu.roundToInt()
                    Text(
                        text = "Размер пакета (MTU) · $displayedMtu байт",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        mtuPresets.forEach { preset ->
                            FilterChip(
                                selected = settings.mtu == preset,
                                onClick = {
                                    sliderMtu = preset.toFloat()
                                    if (settings.mtu != preset) {
                                        onUpdateSettings(settings.copy(mtu = preset))
                                    }
                                },
                                label = { Text(preset.toString(), maxLines = 1) },
                            )
                        }
                    }
                    Advanced("Другое значение") {
                        Slider(
                            value = sliderMtu,
                            onValueChange = { raw ->
                                sliderMtu = ((raw / 10f).roundToInt() * 10).coerceIn(1200, 1500).toFloat()
                            },
                            onValueChangeFinished = {
                                val finalMtu = sliderMtu.roundToInt()
                                if (finalMtu != settings.mtu) {
                                    onUpdateSettings(settings.copy(mtu = finalMtu))
                                }
                            },
                            valueRange = 1200f..1500f,
                            steps = 29,
                        )
                        Text("От 1200 до 1500 байт. С IPv6 используется не меньше 1280 байт.",
                            style = MaterialTheme.typography.bodySmall, color = NullSpacePalette.TextSecondary)
                    }
                    Text(
                        text = "Если сайты загружаются не полностью, попробуйте другое значение. Обычно подходит 1240 байт.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.TextSecondary,
                    )
                }
            }

            SettingsSection(
                "VPN по приложениям",
                SplitSelection.sectionSummary(settings),
                R.drawable.ic_swap,
            ) {
                if (needsReconnect && reconnectSections.apps) ReconnectHint()
                val excludedCount = com.mirage.vpn.data.TunnelConfigDigest.canonicalApps(settings.excludedApps).size
                val allowedCount = com.mirage.vpn.data.TunnelConfigDigest.canonicalApps(settings.allowedApps).size

                SwitchRow(
                    title = "Использовать список",
                    subtitle = "Выключите список, чтобы VPN работал для всех приложений. Отметки сохранятся.",
                    checked = settings.splitTunnelEnabled,
                    onCheckedChange = { requestSplitChange(enabled = it) },
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SplitRadioRow(
                        title = "VPN для всех, кроме выбранных",
                        subtitle = "Отметьте приложения, которые должны работать без VPN. Сохранено отметок — $excludedCount.",
                        selected = settings.splitTunnelMode == SplitTunnelMode.EXCLUDE,
                        onClick = { requestSplitChange(mode = SplitTunnelMode.EXCLUDE) },
                    )
                    SplitRadioRow(
                        title = "VPN только для выбранных",
                        subtitle = "Отметьте приложения для VPN. Остальные будут работать без него. Сохранено отметок — $allowedCount.",
                        selected = settings.splitTunnelMode == SplitTunnelMode.INCLUDE,
                        onClick = { requestSplitChange(mode = SplitTunnelMode.INCLUDE) },
                    )
                }
                Advanced("Почему нет NullSpace") {
                    Text("NullSpace подключается к серверу вне своего VPN, чтобы соединение не замыкалось на себе.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    text = "Если Android блокирует интернет без VPN, приложения вне VPN могут остаться без интернета. Это можно изменить в настройках VPN в Android.",
                    style = MaterialTheme.typography.bodySmall,
                    color = NullSpacePalette.TextSecondary,
                )
                OutlinedButton(
                    onClick = {
                        splitCheckJob?.cancel()
                        splitDraft = SplitSelection.openCurrentListDraft(latestSettings)
                    },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (settings.splitTunnelEnabled) {
                            "Выбрать приложения"
                        } else {
                            "Изменить сохранённый список"
                        },
                    )
                }
            }
        }
        SettingsGroup("Приложение") {
            val subscriptionSummary = when {
                !settings.autoUpdateEnabled -> "Обновление вручную"
                settings.autoUpdateMode == AutoUpdateMode.INTERVAL ->
                    "Интервал · ${formatIntervalLabel(settings.autoUpdateIntervalMinutes)}"
                else -> "Ежедневно в ${String.format(Locale.US, "%02d:%02d", settings.autoUpdateDailyHour, settings.autoUpdateDailyMinute)}"
            }
            SettingsSection(
                "Подписки и резервная копия",
                subscriptionSummary,
                R.drawable.ic_layers,
            ) {
                SwitchRow(
                    title = "Обновлять подписки автоматически",
                    subtitle = "Загружать свежие списки серверов по ссылкам без отключения VPN.",
                    checked = settings.autoUpdateEnabled,
                    onCheckedChange = { enabled ->
                        onUpdateSettings(settings.copy(autoUpdateEnabled = enabled))
                    },
                )

                if (settings.autoUpdateEnabled) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = settings.autoUpdateMode == AutoUpdateMode.INTERVAL,
                            onClick = { onUpdateSettings(settings.copy(autoUpdateMode = AutoUpdateMode.INTERVAL)) },
                            label = { Text("Через равные промежутки", maxLines = 1) },
                        )
                        FilterChip(
                            selected = settings.autoUpdateMode == AutoUpdateMode.DAILY_TIME,
                            onClick = { onUpdateSettings(settings.copy(autoUpdateMode = AutoUpdateMode.DAILY_TIME)) },
                            label = { Text("Каждый день", maxLines = 1) },
                        )
                    }

                    if (settings.autoUpdateMode == AutoUpdateMode.INTERVAL) {
                        val isPreset = intervalPresets.any { it.first == settings.autoUpdateIntervalMinutes }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            intervalPresets.forEach { (minutes, label) ->
                                FilterChip(
                                    selected = settings.autoUpdateIntervalMinutes == minutes,
                                    onClick = {
                                        onUpdateSettings(settings.copy(autoUpdateIntervalMinutes = minutes))
                                    },
                                    label = { Text(label, maxLines = 1) },
                                )
                            }
                            FilterChip(
                                selected = !isPreset,
                                onClick = { showCustomIntervalDialog = true },
                                label = {
                                    Text(
                                        text = if (!isPreset) {
                                            formatIntervalLabel(settings.autoUpdateIntervalMinutes)
                                        } else {
                                            "Свой интервал"
                                        },
                                        maxLines = 1,
                                    )
                                },
                            )
                        }
                    } else {
                        Surface(
                            color = NullSpacePalette.ServerSurface,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val timeFormatted = String.format(
                                    Locale.US,
                                    "%02d:%02d",
                                    settings.autoUpdateDailyHour,
                                    settings.autoUpdateDailyMinute,
                                )
                                Text(
                                    text = "Каждый день в $timeFormatted",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                OutlinedButton(onClick = { showDailyTimeDialog = true }) {
                                    Text("Изменить", maxLines = 1)
                                }
                            }
                        }
                    }

                    val lastText = if (settings.lastAutoUpdateMs > 0L) {
                        dateTimeFormat.format(Date(settings.lastAutoUpdateMs))
                    } else {
                        null
                    }
                    val nextText = if (settings.nextAutoUpdateMs > 0L) {
                        dateTimeFormat.format(Date(settings.nextAutoUpdateMs))
                    } else {
                        null
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = if (lastText != null) "Последнее обновление · $lastText" else "Обновлений ещё не было",
                            style = MaterialTheme.typography.bodySmall,
                            color = NullSpacePalette.TextSecondary,
                        )
                        Text(
                            text = if (nextText != null) "Следующее обновление · $nextText" else "Пока не запланировано",
                            style = MaterialTheme.typography.bodySmall,
                            color = NullSpacePalette.TextMuted,
                        )
                    }
                }
                Advanced("Резервная копия") {
                    Text(
                        text = "Сохраните подписки, серверы, избранное и настройки в одном файле. Разрешения на тестовые функции не переносятся.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.TextSecondary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { showBackupExportDialog = true },
                            enabled = !backupInProgress,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Сохранить в файл", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = onImportBackup,
                            enabled = !backupInProgress,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Восстановить из файла", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }

            val names = listOf("Голубой", "Лаймовый", "Сиреневый", "Мятный")
            SettingsSection(
                "Цвет и фон",
                names.getOrNull(accent).orEmpty() + if (amoled) " · Чёрный фон" else " · Тёмный фон",
                R.drawable.ic_palette,
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    accents.forEachIndexed { index, color ->
                        IconButton({ onAppearance(index, amoled) }, Modifier.semantics {
                            contentDescription = names[index] + if (index == accent) ", выбран" else ""
                        }) {
                            Box(Modifier.size(36.dp).background(color, CircleShape), contentAlignment = Alignment.Center) {
                                if (index == accent) Icon(painterResource(R.drawable.ic_secure), null, tint = Color.Black)
                            }
                        }
                    }
                }
                SwitchRow("Чёрный фон", "Заменить тёмно-серый фон на полностью чёрный.", amoled) {
                    onAppearance(accent, it)
                }
            }
            SettingsItem("Журнал работы", "Посмотрите, когда VPN подключался и что помешало подключению.", R.drawable.ic_tab_logs, onLogs)
        }
        Column(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            ProfileText("NullSpace ${BuildConfig.VERSION_NAME} · Сборка ${BuildConfig.VERSION_CODE}", 13, ProfileStyle.dim)
            ProfileText("Способы подключения · Xray и Hysteria 2", 12, ProfileStyle.subtle)
        }
    }

    if (showCustomIntervalDialog) {
        CustomIntervalDialog(
            initialMinutes = settings.autoUpdateIntervalMinutes,
            onDismiss = { showCustomIntervalDialog = false },
            onSave = { totalMinutes ->
                showCustomIntervalDialog = false
                onUpdateSettings(
                    settings.copy(
                        autoUpdateMode = AutoUpdateMode.INTERVAL,
                        autoUpdateIntervalMinutes = AutoUpdateScheduleCalc.clampIntervalMinutes(totalMinutes),
                    ),
                )
            },
        )
    }

    if (showDailyTimeDialog) {
        DailyTimeDialog(
            initialHour = settings.autoUpdateDailyHour,
            initialMinute = settings.autoUpdateDailyMinute,
            onDismiss = { showDailyTimeDialog = false },
            onSave = { h, m ->
                showDailyTimeDialog = false
                onUpdateSettings(
                    settings.copy(
                        autoUpdateMode = AutoUpdateMode.DAILY_TIME,
                        autoUpdateDailyHour = h,
                        autoUpdateDailyMinute = m,
                    ),
                )
            },
        )
    }

    val activeDraft = splitDraft
    if (activeDraft != null) {
        androidx.compose.runtime.key(packageRevision, resumeCount, catalogLoader) {
            AppPickerDialog(
                draft = activeDraft,
                running = connectionRuntime.isRunning,
                loader = catalogLoader,
                iconLoader = iconLoader,
                filterDispatcher = filterDispatcher,
                onDraftChange = { splitDraft = it },
                onDismiss = { splitDraft = null },
                onSave = { submittedDraft, loadedCatalog ->
                    if (splitDraft == submittedDraft) {
                        when (val outcome = SplitSelection.commitDraft(latestSettings, submittedDraft, loadedCatalog)) {
                            is SplitSaveOutcome.Save -> {
                                splitDraft = null
                                onUpdateSettings(outcome.updatedSettings)
                            }
                            SplitSaveOutcome.NoChange,
                            SplitSaveOutcome.StaleLibrary,
                            -> splitDraft = null
                            SplitSaveOutcome.InvalidInclude -> Unit
                        }
                    }
                },
            )
        }
    }
}

@Composable
internal fun BackupRestoreDialog(
    preview: BackupRestorePreview,
    currentProfiles: Int,
    currentGroups: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Восстановить из файла") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Заменить текущие данные?")
                Text("Сейчас серверов — $currentProfiles, групп — $currentGroups.")
                Text("В копии серверов — ${preview.profileCount}, групп — ${preview.groupCount}.")
                Text("Подписки, серверы и настройки будут заменены.")
                preview.warningText()?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(preview.confirmButtonLabel())
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@Composable
private fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ProfileText(title, 14, ProfileStyle.dim, true, Modifier.padding(start = 5.dp).semantics { heading() })
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(ProfileStyle.radius)).background(ProfileStyle.line),
            verticalArrangement = Arrangement.spacedBy(1.dp)) { content() }
    }
}

@Composable
private fun SettingsItem(title: String, summary: String, @DrawableRes icon: Int, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(ProfileStyle.surface).clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 74.dp).padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(38.dp).background(ProfileStyle.accent.copy(.10f), RoundedCornerShape(13.dp)),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, Modifier.size(21.dp), tint = ProfileStyle.accent)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            ProfileText(title, 16, bold = true)
            ProfileText(summary, 13, ProfileStyle.dim)
        }
        Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(19.dp), tint = ProfileStyle.dim)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSection(
    title: String,
    summary: String,
    @DrawableRes icon: Int,
    content: @Composable () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingsItem(title, summary, icon) { expanded = true }
    if (expanded) {
        ModalBottomSheet(onDismissRequest = { expanded = false },
            containerColor = if (MaterialTheme.colorScheme.background == Color.Black) Color.Black else ProfileStyle.background,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
                .padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ProfileText(title, 22, bold = true, modifier = Modifier.weight(1f).semantics { heading() })
                    IconButton({ expanded = false }) { Icon(painterResource(R.drawable.ic_close), "Закрыть") }
                }
                content()
            }
        }
    }
}

@Composable
private fun Advanced(title: String, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Disclosure(title, expanded, { expanded = !expanded })
    if (expanded) content()
}

@Composable
private fun ReconnectHint() {
    Text("До переподключения действуют прежние настройки.",
        style = MaterialTheme.typography.bodySmall, color = NullSpacePalette.Connecting)
}

internal fun formatIntervalLabel(minutes: Int): String {
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h > 0 && m > 0 -> "$h ч $m мин"
        h > 0 -> "$h ч"
        else -> "$m мин"
    }
}

@Composable
private fun CustomIntervalDialog(
    initialMinutes: Int,
    onDismiss: () -> Unit,
    onSave: (Int) -> Unit,
) {
    var hoursText by remember { mutableStateOf((initialMinutes / 60).toString()) }
    var minutesText by remember { mutableStateOf((initialMinutes % 60).toString()) }

    val hours = hoursText.toIntOrNull()
    val minutes = minutesText.toIntOrNull()
    val totalMinutes = if (hours != null && minutes != null && hours >= 0 && minutes >= 0) {
        hours * 60 + minutes
    } else {
        -1
    }
    val valid = totalMinutes in AutoUpdateScheduleCalc.MIN_INTERVAL_MINUTES..AutoUpdateScheduleCalc.MAX_INTERVAL_MINUTES

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Как часто обновлять") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = hoursText,
                        onValueChange = { if (it.length <= 3) hoursText = it.filter(Char::isDigit) },
                        label = { Text("Часы") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = minutesText,
                        onValueChange = { if (it.length <= 3) minutesText = it.filter(Char::isDigit) },
                        label = { Text("Минуты") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    text = if (valid) {
                        "Повторять через ${formatIntervalLabel(totalMinutes)}."
                    } else {
                        "От 15 минут до 7 дней."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (valid) NullSpacePalette.TextSecondary else NullSpacePalette.Error,
                )
            }
        },
        confirmButton = {
            Button(enabled = valid, onClick = { onSave(totalMinutes) }) {
                Text("Сохранить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Отмена")
            }
        },
    )
}

@Composable
private fun DailyTimeDialog(
    initialHour: Int,
    initialMinute: Int,
    onDismiss: () -> Unit,
    onSave: (Int, Int) -> Unit,
) {
    var hourText by remember { mutableStateOf(String.format(Locale.US, "%02d", initialHour)) }
    var minuteText by remember { mutableStateOf(String.format(Locale.US, "%02d", initialMinute)) }

    val h = hourText.toIntOrNull()
    val m = minuteText.toIntOrNull()
    val valid = h != null && m != null && h in 0..23 && m in 0..59

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Время обновления") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = hourText,
                        onValueChange = { if (it.length <= 2) hourText = it.filter(Char::isDigit) },
                        label = { Text("Часы (0–23)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = minuteText,
                        onValueChange = { if (it.length <= 2) minuteText = it.filter(Char::isDigit) },
                        label = { Text("Минуты (0–59)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                if (!valid) {
                    Text(
                        text = "Укажите время от 00:00 до 23:59.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.Error,
                    )
                }
            }
        },
        confirmButton = {
            Button(enabled = valid, onClick = { onSave(h!!, m!!) }) {
                Text("Сохранить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Отмена")
            }
        },
    )
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(ProfileStyle.rowShape)
            .background(ProfileStyle.surface)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .alpha(if (enabled) 1f else .55f)
            .heightIn(min = 64.dp).padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ProfileText(title, 15, bold = true)
            ProfileText(subtitle, 13, ProfileStyle.dim)
        }
        OrbitSwitch(checked)
    }
}

@Composable
private fun SplitRadioRow(
    title: String,
    subtitle: String? = null,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ProfileStyle.rowShape)
            .background(ProfileStyle.surface)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .alpha(if (enabled) 1f else .55f)
            .heightIn(min = if (subtitle != null) 64.dp else 52.dp)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = enabled,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = NullSpacePalette.TextSecondary,
                )
            }
        }
    }
}

private sealed interface AppCatalogLoadState {
    data object Loading : AppCatalogLoadState
    data class Loaded(val catalog: SplitAppCatalog) : AppCatalogLoadState
    data object Error : AppCatalogLoadState
}

@Composable
private fun AppIconBox(
    label: String,
    iconKey: AppIconKey,
    iconLoader: AppIconLoader<LoadedAppIcon>,
) {
    var loadedIcon by remember(iconKey, iconLoader) {
        mutableStateOf(iconLoader.getCached(iconKey))
    }
    LaunchedEffect(iconKey, iconLoader) {
        val cached = iconLoader.getCached(iconKey)
        if (cached != null) {
            loadedIcon = cached
            return@LaunchedEffect
        }
        val fetched = iconLoader.load(iconKey)
        if (fetched == null || fetched.key == iconKey) {
            loadedIcon = fetched
        }
    }
    val currentIcon = loadedIcon?.takeIf { it.key == iconKey }
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(ProfileStyle.surface),
        contentAlignment = Alignment.Center,
    ) {
        if (currentIcon != null) {
            Image(
                bitmap = currentIcon.imageBitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(36.dp),
            )
        } else {
            val initial = label.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            Text(
                text = initial,
                style = MaterialTheme.typography.labelMedium,
                color = NullSpacePalette.TextSecondary,
            )
        }
    }
}

@Composable
private fun AppPickerDialog(
    draft: SplitPickerDraft,
    running: Boolean,
    loader: SplitAppCatalogLoader,
    iconLoader: AppIconLoader<LoadedAppIcon>,
    filterDispatcher: CoroutineDispatcher = Dispatchers.Default,
    onDraftChange: (SplitPickerDraft) -> Unit,
    onDismiss: () -> Unit,
    onSave: (SplitPickerDraft, SplitAppCatalog) -> Unit,
) {
    var retryToken by remember(draft.initialSelected, draft.baseResetGeneration, loader) {
        mutableIntStateOf(0)
    }
    var loadState by remember(draft.initialSelected, draft.baseResetGeneration, loader) {
        mutableStateOf<AppCatalogLoadState>(AppCatalogLoadState.Loading)
    }
    LaunchedEffect(draft.initialSelected, draft.baseResetGeneration, loader, retryToken) {
        loadState = AppCatalogLoadState.Loading
        try {
            val loaded = loader.loadCatalog(draft.initialSelected + draft.selectedPackages)
            iconLoader.pruneForCatalog(loaded)
            loadState = AppCatalogLoadState.Loaded(loaded)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            loadState = AppCatalogLoadState.Error
        }
    }

    val loadedCatalog = (loadState as? AppCatalogLoadState.Loaded)?.catalog
    val isIncludeMode = draft.targetMode == SplitTunnelMode.INCLUDE
    val filterController = remember(filterDispatcher) { AppListFilterController(filterDispatcher) }
    val results by filterController.items.collectAsState()
    // The catalog is already sorted. Showing all apps needs no filter pass on each tap.
    val showAll = draft.showSystemApps && draft.query.isBlank()
    val filtered = if (showAll) loadedCatalog?.availableApps.orEmpty() else results
    val filterSelection = if (draft.showSystemApps) emptySet() else draft.selectedPackages
    var filterReady by remember(loadedCatalog, draft.query, draft.showSystemApps) { mutableStateOf(false) }
    LaunchedEffect(loadedCatalog, draft.query, filterSelection, draft.showSystemApps, filterController) {
        if (loadedCatalog == null || showAll) {
            filterController.reset()
        } else {
            filterController.submit(loadedCatalog, draft.query, filterSelection, draft.showSystemApps)
            filterReady = true
        }
    }

    val selectedUnavailable = remember(loadedCatalog, draft.selectedPackages) {
        if (loadedCatalog == null) {
            emptyList()
        } else {
            SplitSelection.selectedUnavailablePackages(draft.selectedPackages, loadedCatalog)
        }
    }
    val selectedUids = remember(loadedCatalog, draft.selectedPackages) {
        loadedCatalog?.let { SplitSelection.selectedAvailableUids(draft.selectedPackages, it) }.orEmpty()
    }
    val selectedCount = remember(loadedCatalog, selectedUids) {
        loadedCatalog?.let { SplitSelection.selectedAppCount(draft.selectedPackages, it) } ?: 0
    }
    val sharedPeersWarning = remember(loadedCatalog, draft.selectedPackages) {
        if (loadedCatalog == null) {
            emptyList()
        } else {
            SplitSelection.affectedSharedUidPeers(draft.selectedPackages, loadedCatalog)
        }
    }
    val canSave = loadedCatalog != null && (!draft.targetEnabled || !isIncludeMode || selectedUids.isNotEmpty())
    val iconSizePx = with(LocalDensity.current) { 36.dp.roundToPx().coerceAtLeast(1) }
    val densityDpi = LocalContext.current.resources.displayMetrics.densityDpi

    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf<Job?>(null) }
    val pickerLifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(pickerLifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) saving?.cancel()
        }
        pickerLifecycle.addObserver(observer)
        onDispose { pickerLifecycle.removeObserver(observer) }
    }
    fun cancelCheck() {
        saving?.cancel()
        saving = null
    }
    fun dismiss() {
        cancelCheck()
        onDismiss()
    }
    fun change(next: SplitPickerDraft) {
        cancelCheck()
        onDraftChange(next)
    }
    fun save() {
        val ready = loadedCatalog ?: return
        if (saving?.isActive == true || !canSave) return
        saving = scope.launch {
            if (draft.targetEnabled && isIncludeMode) {
                val available = try {
                    loader.hasAvailableExternalUid(SplitSelection.sanitizeForSave(draft.selectedPackages, ready))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    loadState = AppCatalogLoadState.Error
                    return@launch
                }
                ensureActive()
                if (!available) {
                    loadState = AppCatalogLoadState.Loading
                    retryToken++
                    return@launch
                }
            }
            onSave(draft, ready)
        }
    }

    Dialog(
        onDismissRequest = ::dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.imePadding().padding(12.dp).widthIn(max = 560.dp).fillMaxSize(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    item(key = "controls") {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(if (isIncludeMode) "Через VPN" else "Без VPN",
                                style = MaterialTheme.typography.titleLarge)
                            Text(
                                if (draft.targetEnabled) {
                                    "Если приложение открывает другое, проверьте маршрут обоих. У каждого может быть свой доступ к VPN."
                                } else {
                                    "Список выключен. Отметки сохранятся на будущее."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = NullSpacePalette.TextSecondary,
                            )
                            if (loadedCatalog != null) {
                                Text("Выбрано · $selectedCount. Недоступно · ${selectedUnavailable.size}.",
                                    style = MaterialTheme.typography.bodySmall, color = NullSpacePalette.TextSecondary)
                            }
                            if (draft.selectedPackages.isNotEmpty()) {
                                TextButton(onClick = { change(draft.copy(selectedPackages = emptySet())) }) {
                                    Text("Снять все отметки")
                                }
                            }
                            OutlinedTextField(
                                value = draft.query,
                                onValueChange = { change(draft.copy(query = it)) },
                                placeholder = { Text("Поиск по названию или имени пакета") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Start,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FilterChip(
                                    selected = draft.showSystemApps,
                                    onClick = { change(draft.copy(showSystemApps = !draft.showSystemApps)) },
                                    label = { Text("Показывать системные") },
                                )
                            }
                            if (loadedCatalog != null && draft.targetEnabled && isIncludeMode && selectedUids.isEmpty()) {
                                Text("Выберите хотя бы одно доступное приложение. Иначе VPN не сможет подключиться в этом режиме.",
                                    style = MaterialTheme.typography.bodySmall, color = NullSpacePalette.Connecting)
                            }
                            if (sharedPeersWarning.isNotEmpty()) {
                                Text(
                                    "Связанные приложения · ${sharedPeersWarning.joinToString(", ", limit = 3) { it.label }}. " +
                                        "Android применяет одно правило ко всем приложениям этой группы.",
                                    style = MaterialTheme.typography.bodySmall, color = NullSpacePalette.Connecting,
                                )
                            }
                            if (running && draft.targetEnabled && draft.selectedPackages != draft.initialSelected) {
                                Text("Новые правила начнут действовать после переподключения.",
                                    style = MaterialTheme.typography.bodySmall, color = NullSpacePalette.Connecting)
                            }
                        }
                    }
                    when (val state = loadState) {
                        AppCatalogLoadState.Loading -> item {
                            Text(
                                text = "Загружаем приложения…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = NullSpacePalette.TextSecondary,
                                modifier = Modifier.padding(vertical = 12.dp),
                            )
                        }
                        AppCatalogLoadState.Error -> item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "Не удалось загрузить приложения.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = NullSpacePalette.Error,
                                )
                                OutlinedButton(onClick = { retryToken++ }) {
                                    Text("Повторить")
                                }
                            }
                        }
                        is AppCatalogLoadState.Loaded -> {
                            val readyCatalog = state.catalog
                            if (filtered.isEmpty() && (showAll || filterReady) && (draft.query.isNotBlank() || selectedUnavailable.isEmpty())) {
                                item(key = "empty") { Text("Ничего не найдено", Modifier.padding(vertical = 8.dp)) }
                            }
                            if (selectedUnavailable.isNotEmpty()) {
                                item(key = "unavailable_header") {
                                    Text(
                                        text = "Недоступные приложения (${selectedUnavailable.size})",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = NullSpacePalette.Connecting,
                                        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                                    )
                                }
                                item(key = "unavailable_hint") {
                                    Text("Android не видит эти приложения. Можно снять отметки или оставить их на будущее.",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                items(selectedUnavailable, key = { "unavailable:$it" }) { pkg ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 52.dp)
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = pkg,
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = "Приложение не найдено",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = NullSpacePalette.TextSecondary,
                                            )
                                        }
                                        TextButton(
                                            onClick = {
                                                change(
                                                    draft.copy(
                                                        selectedPackages = SplitSelection.removeUnavailable(
                                                            draft.selectedPackages,
                                                            pkg,
                                                        ),
                                                    ),
                                                )
                                            },
                                            modifier = Modifier.semantics {
                                                contentDescription = "Удалить $pkg"
                                            },
                                        ) {
                                            Text("Удалить")
                                        }
                                    }
                                }
                            }
                            items(filtered, key = { "app:${it.packageName}" }) { app ->
                                val isChecked = app.uid in selectedUids
                                val peers = SplitSelection.sharedUidPeers(app, readyCatalog)
                                val iconKey = app.iconKey(iconSizePx, densityDpi)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 52.dp)
                                        .toggleable(
                                            value = isChecked,
                                            role = Role.Checkbox,
                                            onValueChange = {
                                                change(
                                                    draft.copy(
                                                        selectedPackages = SplitSelection.toggleApp(
                                                            draft.selectedPackages,
                                                            app,
                                                            readyCatalog,
                                                        ),
                                                    ),
                                                )
                                            },
                                        )
                                        .padding(vertical = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = isChecked,
                                        onCheckedChange = null,
                                    )
                                    AppIconBox(
                                        label = app.label,
                                        iconKey = iconKey,
                                        iconLoader = iconLoader,
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = app.packageName,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = NullSpacePalette.TextSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (draft.targetEnabled) {
                                            Text(
                                                text = if (SplitSelection.draftRoutesThroughVpn(draft, isChecked)) {
                                                    "По списку через VPN"
                                                } else {
                                                    "По списку напрямую"
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = NullSpacePalette.TextSecondary,
                                            )
                                        }
                                        if (!app.hasLauncher) {
                                            Text(
                                                text = "Без ярлыка",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = NullSpacePalette.TextSecondary,
                                            )
                                        }
                                        if (peers.isNotEmpty()) {
                                            Text(
                                                text = "В одной группе с ${peers.joinToString(", ", limit = 3) { it.label }}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = NullSpacePalette.Connecting,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = ::dismiss, modifier = Modifier.weight(1f)) { Text("Отмена") }
                    Button(onClick = ::save, enabled = canSave && saving?.isActive != true,
                        modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text("Сохранить")
                    }
                }
            }
        }
    }
}
