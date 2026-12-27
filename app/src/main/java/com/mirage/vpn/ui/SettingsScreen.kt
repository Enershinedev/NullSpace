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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private data class DnsPreset(
    val label: String,
    val value: String,
)

private val dnsPresets = listOf(
    DnsPreset("Cloudflare + Google", NetworkValidators.DEFAULT_DNS_STRING),
    DnsPreset("Cloudflare", "1.1.1.1, 1.0.0.1"),
    DnsPreset("Google", "8.8.8.8, 8.8.4.4"),
    DnsPreset("Quad9", "9.9.9.9"),
)

private val intervalPresets = listOf(
    60 to "1 ч",
    360 to "6 ч",
    720 to "12 ч",
    1440 to "24 ч",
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
    onDnsDraftChange: (String) -> Unit = {},
    onDnsPresetSelected: (String) -> Unit = {},
    onDnsResetToDefault: () -> Unit = {},
    onDnsDebounce: () -> Unit = {},
    onDnsDone: () -> Unit = {},
    onDnsLeaveScreen: (Boolean) -> Unit = {},
    connectionRuntime: ConnectionRuntimeState = ConnectionRuntimeState(),
    needsReconnect: Boolean = false,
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
    var splitCheckJob by remember { mutableStateOf<Job?>(null) }
    var showCustomIntervalDialog by remember { mutableStateOf(false) }
    var showDailyTimeDialog by remember { mutableStateOf(false) }
    var showBackupExportDialog by rememberSaveable { mutableStateOf(false) }

    if (showBackupExportDialog) {
        AlertDialog(
            onDismissRequest = { showBackupExportDialog = false },
            title = { Text("Экспорт резервной копии") },
            text = {
                Text("Файл содержит данные подключения, включая адреса подписок и ключи доступа. Храните его в безопасном месте.")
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
            if (event == Lifecycle.Event.ON_RESUME) {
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
            IconButton(onLogs) { Icon(painterResource(R.drawable.ic_tab_logs), "Логи", tint = ProfileStyle.dim) }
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Параметры сети изменены. Переподключите VPN для применения.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.Connecting,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                    )
                    Button(onClick = onReconnectNow) {
                        Text("Переподключить", maxLines = 1)
                    }
                }
            }
        }

        SettingsGroup("Соединение") {
            SettingsSection("Подключение", if (settings.autoConnectOnBoot) "Автозапуск включён" else "Автозапуск и работа в фоне",
                R.drawable.ic_power) {
                SwitchRow(
                    title = "Подключать после перезагрузки",
                    subtitle = "Автозапуск последнего выбранного профиля при загрузке Android",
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
                        Text("Постоянное VPN-подключение")
                        Text("Настройки Android", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (ignoringBattery) {
                    Text("Фоновая работа без ограничений", color = NullSpacePalette.TextSecondary)
                } else {
                    Text(
                        text = "Фоновая работа ограничена",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Система может останавливать VPN или автообновление в фоне.",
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
                "Контроль соединения",
                connectionUi.sectionSummary,
                R.drawable.ic_pulse,
            ) {
                Text(
                    text = "Проверять связь",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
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
                    title = "Смена сервера",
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
                Advanced("Дополнительные параметры") {
                    if (connectionUi.showCheckInterval) {
                        Text(
                            if (settings.adaptiveMonitoring) "Базовый интервал" else "Интервал проверки",
                            style = MaterialTheme.typography.titleMedium,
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
                        title = "Диагностика качества",
                        subtitle = "Сохранять локальную историю и отмечать признаки ухудшения в журнале",
                        checked = settings.qualityDiagnosticsEnabled,
                        onCheckedChange = { onUpdateSettings(settings.copy(qualityDiagnosticsEnabled = it)) },
                    )
                    if (connectionUi.showAdaptiveSection) {
                        SwitchRow(
                            title = "Адаптивное восстановление",
                            subtitle = listOfNotNull(
                                "Проверяет резервные подключения при сбое. Дополнительные проверки расходуют трафик и могут занять ещё одну сессию подписки",
                                connectionUi.adaptiveStateNote,
                            ).joinToString(" "),
                            checked = settings.adaptiveRecovery,
                            onCheckedChange = { onUpdateSettings(settings.copy(adaptiveRecovery = it)) },
                        )
                        SwitchRow(
                            title = "Запоминать удачные настройки",
                            subtitle = "Локально ускорять повторный выбор после двух подтверждений основного пути",
                            checked = settings.adaptiveRemember,
                            onCheckedChange = { onUpdateSettings(settings.copy(adaptiveRemember = it)) },
                        )
                        SwitchRow(
                            title = "Учитывать код мобильной сети",
                            subtitle = if (settings.adaptiveRemember) {
                                "Различать сотовые сети по коду оператора при одной активной SIM"
                            } else {
                                "Требует включённого запоминания удачных настроек"
                            },
                            checked = settings.adaptiveRemember && settings.adaptiveCarrierHint,
                            enabled = settings.adaptiveRemember,
                            onCheckedChange = { onUpdateSettings(settings.copy(adaptiveCarrierHint = it)) },
                        )
                        SwitchRow(
                            title = "Разрешить другие подписки",
                            subtitle = if (settings.autoFailoverEnabled) {
                                "Искать резервные подключения также в других группах подписок"
                            } else {
                                "Требует включённой смены сервера"
                            },
                            checked = settings.autoFailoverEnabled && settings.adaptiveOtherGroups,
                            enabled = settings.autoFailoverEnabled,
                            onCheckedChange = { onUpdateSettings(settings.copy(adaptiveOtherGroups = it)) },
                        )
                        if (connectionUi.showDebugControls) {
                            SwitchRow(
                                title = "Второй слот проверки (DEBUG)",
                                subtitle = "Сохраняет согласие на параллельную проверку. Лимит слотов в этой сборке — ${AdaptiveFeatures.maxProbeSlots}.",
                                checked = settings.hasDualSlotConsent(),
                                onCheckedChange = { onUpdateSettings(settings.withDualSlotConsent(it)) },
                            )
                            SwitchRow(
                                title = "Автопроверка нативной Hysteria 2 (DEBUG)",
                                subtitle = "Сохраняет согласие для BASE. В этой сборке автопроверка ${if (AdaptiveRuntimeFeatures.automaticNativeHy2Enabled) "доступна" else "недоступна"}.",
                                checked = settings.hasAutoNativeHy2Consent(),
                                onCheckedChange = { onUpdateSettings(settings.withAutoNativeHy2Consent(it)) },
                            )
                            SwitchRow(
                                title = "Экспериментальные стратегии (DEBUG)",
                                subtitle = "Для совместимых профилей доступны E1 (TLS_RECORD_1), E2 (TCP_WRITE_1) и E3 (TLS_FP_FIREFOX). Только на стенде — E5 (GECKO_XRAY) и E5b (HY2_NO_PARROT).",
                                checked = settings.hasExperimentsConsent(),
                                onCheckedChange = { onUpdateSettings(settings.withExperimentsConsent(it)) },
                            )
                        } else if (connectionUi.showReleaseExperimentsSetting) {
                            SwitchRow(
                                title = "Экспериментальные стратегии",
                                subtitle = "Только утверждённые варианты",
                                checked = settings.hasExperimentsConsent(),
                                onCheckedChange = { onUpdateSettings(settings.withExperimentsConsent(it)) },
                            )
                        }
                        OutlinedButton(
                            onClick = onResetAdaptiveHistory,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Сбросить историю")
                        }
                    }
                }
            }

            SettingsSection("Сеть и DNS", "DNS, локальная сеть, IPv6 и MTU", R.drawable.ic_servers) {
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
                ReconnectHint()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "DNS-серверы VPN",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (dnsDraft != NetworkValidators.DEFAULT_DNS_STRING ||
                        settings.dnsServer != NetworkValidators.DEFAULT_DNS_STRING
                    ) {
                        TextButton(onClick = onDnsResetToDefault) {
                            Text("Сбросить", maxLines = 1)
                        }
                    }
                }
                Text(
                    text = "Первый IPv4 используется Xray для разрешения имени сервера. Нативная Hysteria 2 использует системную сеть.",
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
                    label = { Text("IPv4 через запятую") },
                    isError = !dnsValid,
                    supportingText = {
                        Text(
                            if (!dnsValid) {
                                "Некорректный IPv4 — изменения не сохранены (активный: ${settings.dnsServer}). Исправьте ввод или нажмите «Сбросить»."
                            } else {
                                "По умолчанию: ${NetworkValidators.DEFAULT_DNS_STRING} (с fallback 1.0.0.1, 8.8.4.4)"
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
                    title = "Обход локальных сетей",
                    subtitle = "192.168.0.0/16, 10.0.0.0/8, 100.64.0.0/10 и др. напрямую",
                    checked = settings.bypassLan,
                    onCheckedChange = { onUpdateSettings(settings.copy(bypassLan = it)) },
                )
                Advanced("Параметры туннеля") {
                    SwitchRow(
                        title = "Hysteria 2 через Xray-core",
                        subtitle = "Если конфигурация несовместима с Xray, запустится нативное ядро без перехвата DNS.",
                        checked = settings.hy2ViaXray,
                        onCheckedChange = { onUpdateSettings(settings.copy(hy2ViaXray = it)) },
                    )
                    SwitchRow(
                        title = "Включить IPv6",
                        subtitle = "При выключении Android блокирует IPv6 у приложений внутри активного VPN.",
                        checked = settings.ipv6Enabled,
                        onCheckedChange = { onUpdateSettings(settings.copy(ipv6Enabled = it)) },
                    )
                    var sliderMtu by remember(settings.mtu) { mutableFloatStateOf(settings.mtu.toFloat()) }
                    val snappedMtu = ((sliderMtu / 10f).roundToInt() * 10).coerceIn(1200, 1500)
                    Text(
                        text = "MTU туннеля: $snappedMtu",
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
                    Slider(
                        value = sliderMtu,
                        onValueChange = { raw ->
                            sliderMtu = raw
                        },
                        onValueChangeFinished = {
                            val finalMtu = ((sliderMtu / 10f).roundToInt() * 10).coerceIn(1200, 1500)
                            sliderMtu = finalMtu.toFloat()
                            if (finalMtu != settings.mtu) {
                                onUpdateSettings(settings.copy(mtu = finalMtu))
                            }
                        },
                        valueRange = 1200f..1500f,
                        steps = 29,
                    )
                    Text(
                        text = if (settings.ipv6Enabled && settings.mtu < 1280) {
                            "При включённом IPv6 Android поднимет MTU до 1280."
                        } else {
                            "Диапазон 1200–1500 (по умолчанию 1240 для мобильных сетей)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.TextSecondary,
                    )
                }
            }

            SettingsSection(
                "Раздельное туннелирование",
                SplitSelection.sectionSummary(settings),
                R.drawable.ic_swap,
            ) {
                ReconnectHint()
                val excludedCount = com.mirage.vpn.data.TunnelConfigDigest.canonicalApps(settings.excludedApps).size
                val allowedCount = com.mirage.vpn.data.TunnelConfigDigest.canonicalApps(settings.allowedApps).size
                val activeCount = SplitSelection.activeListCount(settings)
                SwitchRow(
                    title = "Раздельное туннелирование",
                    subtitle = if (settings.splitTunnelEnabled) {
                        if (settings.splitTunnelMode == SplitTunnelMode.INCLUDE) {
                            "Через VPN идут только выбранные приложения"
                        } else {
                            "Из VPN исключены выбранные приложения и NullSpace"
                        }
                    } else {
                        "В паузе · прежний режим: ${SplitSelection.modeLabel(settings.splitTunnelMode)} ($activeCount)"
                    },
                    checked = settings.splitTunnelEnabled,
                    onCheckedChange = { enabled ->
                        val snapshot = latestSettings
                        splitCheckJob?.cancel()
                        splitCheckJob = coroutineScope.launch {
                            when (
                                val outcome = SplitSelection.evaluateToggleEnabled(
                                    currentSettings = snapshot,
                                    enabled = enabled,
                                    checkAvailable = catalogLoader::hasAvailableExternalUid,
                                    readLatestSettings = { latestSettings },
                                )
                            ) {
                                is SplitActionOutcome.Save -> onUpdateSettings(outcome.updatedSettings)
                                is SplitActionOutcome.OpenDraft -> splitDraft = outcome.draft
                                SplitActionOutcome.NoChange,
                                SplitActionOutcome.StaleLibrary,
                                -> Unit
                            }
                        }
                    },
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SplitRadioRow(
                        title = "Исключить выбранные",
                        subtitle = "Через VPN идут все приложения, кроме отмеченных ($excludedCount) и NullSpace.",
                        selected = settings.splitTunnelMode == SplitTunnelMode.EXCLUDE,
                        onClick = {
                            val snapshot = latestSettings
                            splitCheckJob?.cancel()
                            splitCheckJob = coroutineScope.launch {
                                when (
                                    val outcome = SplitSelection.evaluateSelectMode(
                                        currentSettings = snapshot,
                                        mode = SplitTunnelMode.EXCLUDE,
                                        checkAvailable = catalogLoader::hasAvailableExternalUid,
                                        readLatestSettings = { latestSettings },
                                    )
                                ) {
                                    is SplitActionOutcome.Save -> onUpdateSettings(outcome.updatedSettings)
                                    is SplitActionOutcome.OpenDraft -> splitDraft = outcome.draft
                                    SplitActionOutcome.NoChange,
                                    SplitActionOutcome.StaleLibrary,
                                    -> Unit
                                }
                            }
                        },
                    )
                    SplitRadioRow(
                        title = "Только выбранные",
                        subtitle = "Через VPN идут только отмеченные приложения ($allowedCount). Для подключения выберите хотя бы одно приложение кроме NullSpace.",
                        selected = settings.splitTunnelMode == SplitTunnelMode.INCLUDE,
                        onClick = {
                            val snapshot = latestSettings
                            splitCheckJob?.cancel()
                            splitCheckJob = coroutineScope.launch {
                                when (
                                    val outcome = SplitSelection.evaluateSelectMode(
                                        currentSettings = snapshot,
                                        mode = SplitTunnelMode.INCLUDE,
                                        checkAvailable = catalogLoader::hasAvailableExternalUid,
                                        readLatestSettings = { latestSettings },
                                    )
                                ) {
                                    is SplitActionOutcome.Save -> onUpdateSettings(outcome.updatedSettings)
                                    is SplitActionOutcome.OpenDraft -> splitDraft = outcome.draft
                                    SplitActionOutcome.NoChange,
                                    SplitActionOutcome.StaleLibrary,
                                    -> Unit
                                }
                            }
                        },
                    )
                }
                Text(
                    text = "Чтобы блокировать трафик при разрыве, в настройках VPN Android включите постоянное VPN-подключение и «Блокировать соединения без VPN». Исключённые приложения могут потерять доступ к сети.",
                    style = MaterialTheme.typography.bodySmall,
                    color = NullSpacePalette.TextSecondary,
                )
                OutlinedButton(
                    onClick = { splitDraft = SplitSelection.openCurrentListDraft(latestSettings) },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (settings.splitTunnelEnabled) {
                            "Выбрать приложения ($activeCount)"
                        } else {
                            "Изменить сохранённый список ($activeCount)"
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        SettingsGroup("Приложение") {
            SettingsSection(
                "Подписки",
                if (settings.autoUpdateEnabled) "Автообновление включено" else "Обновление вручную",
                R.drawable.ic_layers,
            ) {
                SwitchRow(
                    title = "Автообновление подписок",
                    subtitle = "Только сетевые подписки, не разрывает активный VPN",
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
                            label = { Text("По интервалу", maxLines = 1) },
                        )
                        FilterChip(
                            selected = settings.autoUpdateMode == AutoUpdateMode.DAILY_TIME,
                            onClick = { onUpdateSettings(settings.copy(autoUpdateMode = AutoUpdateMode.DAILY_TIME)) },
                            label = { Text("В заданное время", maxLines = 1) },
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
                                            "Свой"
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
                                    text = "Ежедневно в $timeFormatted",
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
                        "ещё не выполнялось"
                    }
                    val nextText = if (settings.nextAutoUpdateMs > 0L) {
                        dateTimeFormat.format(Date(settings.nextAutoUpdateMs))
                    } else {
                        "—"
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Последнее обновление: $lastText",
                            style = MaterialTheme.typography.bodySmall,
                            color = NullSpacePalette.TextSecondary,
                        )
                        Text(
                            text = "Следующее по расписанию: $nextText",
                            style = MaterialTheme.typography.bodySmall,
                            color = NullSpacePalette.TextMuted,
                        )
                    }
                }
                Advanced("Резервная копия") {
                    Text(
                        text = "Сохраняет подписки, серверы, избранное и все настройки в единый JSON-файл.",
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
                            Text("Экспорт JSON", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = onImportBackup,
                            enabled = !backupInProgress,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Импорт JSON", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }

            val names = listOf("Голубой", "Лайм", "Сиреневый", "Мятный")
            SettingsSection("Оформление", names.getOrNull(accent).orEmpty() + if (amoled) " · AMOLED" else " · Тёмный фон",
                R.drawable.ic_palette) {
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
                SwitchRow("Чёрный фон AMOLED", "Использовать чистый чёрный фон", amoled) {
                    onAppearance(accent, it)
                }
            }
            SettingsItem("Журнал", "События и диагностика", R.drawable.ic_tab_logs, onLogs)
        }
        Column(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            ProfileText("NullSpace ${BuildConfig.VERSION_NAME} · Сборка ${BuildConfig.VERSION_CODE}", 13, ProfileStyle.dim)
            ProfileText("Xray-core + Hysteria 2", 12, ProfileStyle.subtle)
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
        AppPickerDialog(
            draft = activeDraft,
            loader = catalogLoader,
            iconLoader = iconLoader,
            filterDispatcher = filterDispatcher,
            onDraftChange = { splitDraft = it },
            onDismiss = { splitDraft = null },
            onSave = { submittedDraft, loadedCatalog ->
                when (val outcome = SplitSelection.commitDraft(latestSettings, submittedDraft, loadedCatalog)) {
                    is SplitSaveOutcome.Save -> {
                        onUpdateSettings(outcome.updatedSettings)
                        splitDraft = null
                    }
                    SplitSaveOutcome.NoChange,
                    SplitSaveOutcome.StaleLibrary,
                    -> {
                        splitDraft = null
                    }
                    SplitSaveOutcome.InvalidInclude -> Unit
                }
            },
        )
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
        title = { Text("Восстановление резервной копии") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Сейчас профилей $currentProfiles, групп $currentGroups.")
                Text("Будет восстановлено профилей: ${preview.profileCount}, групп: ${preview.groupCount}.")
                Text("Восстановление полностью заменит текущие подписки, профили и настройки.")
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
    Text("Изменения применятся при следующем подключении VPN",
        style = MaterialTheme.typography.bodySmall, color = NullSpacePalette.Connecting)
}

private fun formatIntervalLabel(minutes: Int): String {
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h > 0 && m > 0 -> "$h ч $m м"
        h > 0 -> "$h ч"
        else -> "$m м"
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
        title = { Text("Свой интервал обновления") },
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
                        "Интервал: ${formatIntervalLabel(totalMinutes)}"
                    } else {
                        "Минимум 15 минут, максимум 7 дней"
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
        title = { Text("Ежедневное обновление") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = hourText,
                        onValueChange = { if (it.length <= 2) hourText = it.filter(Char::isDigit) },
                        label = { Text("Час (0–23)") },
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
                        text = "Укажите корректное время от 00:00 до 23:59",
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
            val loaded = loader.loadCatalog(draft.initialSelected)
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
    val filtered by filterController.items.collectAsState()
    LaunchedEffect(loadedCatalog, draft.query, draft.selectedPackages, draft.showSystemApps, filterController) {
        if (loadedCatalog == null) {
            filterController.reset()
        } else {
            filterController.submit(
                catalog = loadedCatalog,
                query = draft.query,
                selected = draft.selectedPackages,
                showSystemApps = draft.showSystemApps,
            )
        }
    }

    val selectedUnavailable = remember(loadedCatalog, draft.selectedPackages) {
        if (loadedCatalog == null) {
            emptyList()
        } else {
            SplitSelection.selectedUnavailablePackages(draft.selectedPackages, loadedCatalog)
        }
    }
    val selectedCount = remember(loadedCatalog, draft.selectedPackages) {
        SplitSelection.selectedAppCount(draft.selectedPackages, loadedCatalog)
    }
    val sharedPeersWarning = remember(loadedCatalog, draft.selectedPackages) {
        if (loadedCatalog == null) {
            emptyList()
        } else {
            SplitSelection.affectedSharedUidPeers(draft.selectedPackages, loadedCatalog)
        }
    }
    val canSave = SplitSelection.canSave(draft, loadedCatalog)
    val iconSizePx = with(LocalDensity.current) { 36.dp.roundToPx().coerceAtLeast(1) }
    val densityDpi = LocalContext.current.resources.displayMetrics.densityDpi

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (isIncludeMode) "Разрешить для VPN" else "Исключить из VPN")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Выбрано: $selectedCount",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.TextSecondary,
                    )
                    if (draft.selectedPackages.isNotEmpty()) {
                        TextButton(
                            onClick = { onDraftChange(draft.copy(selectedPackages = emptySet())) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("Сбросить все")
                        }
                    }
                }
                if (loadedCatalog != null && draft.targetEnabled && isIncludeMode &&
                    !SplitSelection.hasAvailableExternalUid(draft.selectedPackages, loadedCatalog)
                ) {
                    Text(
                        text = "Выберите хотя бы одно доступное приложение кроме NullSpace.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.Connecting,
                    )
                }
                if (sharedPeersWarning.isNotEmpty()) {
                    Text(
                        text = "Общий UID: правило также затронет связанные приложения (${sharedPeersWarning.joinToString(", ") { it.label }}).",
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.Connecting,
                    )
                }
                OutlinedTextField(
                    value = draft.query,
                    onValueChange = { onDraftChange(draft.copy(query = it)) },
                    placeholder = { Text("Поиск приложения") },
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
                        onClick = { onDraftChange(draft.copy(showSystemApps = !draft.showSystemApps)) },
                        label = { Text("Системные") },
                    )
                }
                when (loadState) {
                    AppCatalogLoadState.Loading -> {
                        Text(
                            text = "Загрузка списка приложений…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = NullSpacePalette.TextSecondary,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                    AppCatalogLoadState.Error -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Не удалось загрузить список приложений.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = NullSpacePalette.Error,
                            )
                            OutlinedButton(onClick = { retryToken++ }) {
                                Text("Повторить")
                            }
                        }
                    }
                    is AppCatalogLoadState.Loaded -> {
                        val readyCatalog = loadedCatalog!!
                        LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                            if (selectedUnavailable.isNotEmpty()) {
                                item(key = "unavailable_header") {
                                    Text(
                                        text = "Недоступные приложения (${selectedUnavailable.size})",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = NullSpacePalette.Connecting,
                                        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                                    )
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
                                                onDraftChange(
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
                                val isChecked = SplitSelection.isAppChecked(app, draft.selectedPackages, readyCatalog)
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
                                                onDraftChange(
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
                                        if (!app.hasLauncher) {
                                            Text(
                                                text = "Без ярлыка",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = NullSpacePalette.TextSecondary,
                                            )
                                        }
                                        if (peers.isNotEmpty()) {
                                            Text(
                                                text = "Общий UID: ${peers.joinToString(", ") { it.label }}",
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
            }
        },
        confirmButton = {
            Button(
                enabled = canSave,
                onClick = {
                    val ready = loadedCatalog ?: return@Button
                    onSave(draft, ready)
                },
            ) {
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
