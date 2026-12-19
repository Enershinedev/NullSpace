package com.mirage.vpn.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.AutoUpdateMode
import com.mirage.vpn.data.AutoUpdateScheduleCalc
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.parser.NetworkValidators
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private data class InstalledAppItem(
    val packageName: String,
    val label: String,
)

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
    settings: AppSettings,
    needsReconnect: Boolean = false,
    onReconnectNow: () -> Unit = {},
    onUpdateSettings: (AppSettings) -> Unit,
    onExportBackup: () -> Unit = {},
    onImportBackup: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showAppPicker by remember { mutableStateOf(false) }
    var showCustomIntervalDialog by remember { mutableStateOf(false) }
    var showDailyTimeDialog by remember { mutableStateOf(false) }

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

    val dnsValid = NetworkValidators.isValidDnsList(settings.dnsServer)
    val dateTimeFormat = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MiragePalette.Background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (needsReconnect) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
                border = BorderStroke(1.dp, MiragePalette.Connecting),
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
                        color = MiragePalette.Connecting,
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

        SectionLabel("КОНТРОЛЬ СОЕДИНЕНИЯ")

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
            border = BorderStroke(1.dp, MiragePalette.CardBorder),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SwitchRow(
                    title = "Контроль доступности сервера",
                    subtitle = "Проверять доступ в интернет через VPN даже без трафика",
                    checked = settings.monitorEnabled,
                    onCheckedChange = { onUpdateSettings(settings.copy(monitorEnabled = it)) },
                )
                SwitchRow(
                    title = "Уведомлять о потере соединения",
                    subtitle = "Сообщать о подтверждённом сбое",
                    checked = settings.notifyLoss,
                    onCheckedChange = { onUpdateSettings(settings.copy(notifyLoss = it)) },
                )
                SwitchRow(
                    title = "Уведомлять о восстановлении",
                    subtitle = "После успешной проверки через VPN",
                    checked = settings.notifyRecovery,
                    onCheckedChange = { onUpdateSettings(settings.copy(notifyRecovery = it)) },
                )
                Text("Интервал проверки", style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    com.mirage.vpn.data.checkIntervals.forEach { seconds ->
                        FilterChip(
                            selected = settings.checkIntervalSec == seconds,
                            onClick = { onUpdateSettings(settings.copy(checkIntervalSec = seconds)) },
                            label = { Text("$seconds с") },
                        )
                    }
                }
            }
        }

        SectionLabel("ПОДКЛЮЧЕНИЕ И НАДЁЖНОСТЬ")

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
            border = BorderStroke(1.dp, MiragePalette.CardBorder),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SwitchRow(
                    title = "Автовыбор при сбое (Failover)",
                    subtitle = "При повторных сбоях проверки перейти на резервный сервер. Изменение действует после переподключения.",
                    checked = settings.autoFailoverEnabled,
                    onCheckedChange = { onUpdateSettings(settings.copy(autoFailoverEnabled = it)) },
                )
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
                    Text("Системные настройки Always-On VPN", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        SectionLabel("СЕТЬ И DNS")

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
            border = BorderStroke(1.dp, MiragePalette.CardBorder),
        ) {
            var sliderMtu by remember(settings.mtu) { mutableFloatStateOf(settings.mtu.toFloat()) }
            val snappedMtu = ((sliderMtu / 10f).roundToInt() * 10).coerceIn(1200, 1500)
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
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
                    color = MiragePalette.TextSecondary,
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
            border = BorderStroke(1.dp, MiragePalette.CardBorder),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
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
                    if (settings.dnsServer != NetworkValidators.DEFAULT_DNS_STRING) {
                        TextButton(
                            onClick = {
                                onUpdateSettings(
                                    settings.copy(
                                        dnsServer = NetworkValidators.DEFAULT_DNS_STRING,
                                        dnsCustomSet = false,
                                    ),
                                )
                            },
                        ) {
                            Text("Сбросить", maxLines = 1)
                        }
                    }
                }
                Text(
                    text = "Первый IPv4 используется Xray для разрешения имени сервера. Нативная Hysteria 2 использует системную сеть.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MiragePalette.TextSecondary,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    dnsPresets.forEach { preset ->
                        FilterChip(
                            selected = settings.dnsServer.trim() == preset.value,
                            onClick = {
                                onUpdateSettings(
                                    settings.copy(
                                        dnsServer = preset.value,
                                        dnsCustomSet = preset.value != NetworkValidators.DEFAULT_DNS_STRING,
                                    ),
                                )
                            },
                            label = { Text(preset.label, maxLines = 1) },
                        )
                    }
                }
                OutlinedTextField(
                    value = settings.dnsServer,
                    onValueChange = { raw ->
                        onUpdateSettings(
                            settings.copy(
                                dnsServer = raw,
                                dnsCustomSet = raw.trim() != NetworkValidators.DEFAULT_DNS_STRING,
                            ),
                        )
                    },
                    label = { Text("IPv4 через запятую") },
                    isError = !dnsValid,
                    supportingText = {
                        Text(
                            if (!dnsValid) {
                                "Некорректный список IPv4 — будет использован ${NetworkValidators.DEFAULT_DNS_STRING}"
                            } else {
                                "По умолчанию: ${NetworkValidators.DEFAULT_DNS_STRING} (с fallback 1.0.0.1, 8.8.4.4)"
                            },
                        )
                    },
                    singleLine = true,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        SectionLabel("ОБНОВЛЕНИЕ ПОДПИСОК")

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
            border = BorderStroke(1.dp, MiragePalette.CardBorder),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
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
                            color = MiragePalette.ServerSurface,
                            shape = MaterialTheme.shapes.small,
                            border = BorderStroke(1.dp, MiragePalette.ServerBorder),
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
                            color = MiragePalette.TextSecondary,
                        )
                        Text(
                            text = "Следующее по расписанию: $nextText",
                            style = MaterialTheme.typography.bodySmall,
                            color = MiragePalette.TextMuted,
                        )
                    }
                }
            }
        }

        SectionLabel("МАРШРУТИЗАЦИЯ И ПРИЛОЖЕНИЯ")

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
            border = BorderStroke(1.dp, MiragePalette.CardBorder),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SwitchRow(
                    title = "Обход LAN-подсетей",
                    subtitle = "192.168.0.0/16, 10.0.0.0/8, 100.64.0.0/10 и др. напрямую",
                    checked = settings.bypassLan,
                    onCheckedChange = { onUpdateSettings(settings.copy(bypassLan = it)) },
                )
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
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
            border = BorderStroke(1.dp, MiragePalette.CardBorder),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Раздельное туннелирование (Split Tunneling)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = settings.splitTunnelMode == SplitTunnelMode.EXCLUDE,
                        onClick = { onUpdateSettings(settings.copy(splitTunnelMode = SplitTunnelMode.EXCLUDE)) },
                        label = { Text("Исключить выбранные", maxLines = 1) },
                    )
                    FilterChip(
                        selected = settings.splitTunnelMode == SplitTunnelMode.INCLUDE,
                        onClick = { onUpdateSettings(settings.copy(splitTunnelMode = SplitTunnelMode.INCLUDE)) },
                        label = { Text("Только выбранные", maxLines = 1) },
                    )
                }
                val isIncludeMode = settings.splitTunnelMode == SplitTunnelMode.INCLUDE
                val count = if (isIncludeMode) settings.allowedApps.size else settings.excludedApps.size
                Text(
                    text = if (isIncludeMode) {
                        "Через VPN идут только выбранные приложения ($count). Для подключения выберите хотя бы одно приложение кроме NullSpace."
                    } else {
                        "Из VPN исключены выбранные приложения ($count) и NullSpace."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MiragePalette.TextSecondary,
                )
                Text(
                    text = "Чтобы блокировать трафик при разрыве, в настройках VPN Android включите «Постоянная VPN» и «Блокировать соединения без VPN». Исключённые приложения могут потерять доступ к сети.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MiragePalette.TextSecondary,
                )
                OutlinedButton(
                    onClick = { showAppPicker = true },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (isIncludeMode) {
                            "Выбрать разрешённые ($count)"
                        } else {
                            "Выбрать исключённые ($count + NullSpace)"
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        SectionLabel("РЕЗЕРВНОЕ КОПИРОВАНИЕ")

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
            border = BorderStroke(1.dp, MiragePalette.CardBorder),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Экспорт и импорт конфигурации",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Сохраняет подписки, серверы, избранное и все настройки в единый JSON-файл.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MiragePalette.TextSecondary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onExportBackup,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Экспорт JSON", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = onImportBackup,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Импорт JSON", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        SectionLabel("СИСТЕМА И О ПРИЛОЖЕНИИ")

        if (ignoringBattery) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MiragePalette.CardSurface,
                border = BorderStroke(1.dp, MiragePalette.Connected.copy(alpha = 0.35f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Фоновая работа",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Без ограничений",
                        style = MaterialTheme.typography.labelMedium,
                        color = MiragePalette.Connected,
                    )
                }
            }
        } else {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
                border = BorderStroke(1.dp, MiragePalette.CardBorder),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Фоновая работа ограничена",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Система может останавливать VPN или автообновление в фоне.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MiragePalette.Connecting,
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
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MiragePalette.ServerSurface),
            border = BorderStroke(1.dp, MiragePalette.ServerBorder),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "NullSpace VPN",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Версия ${BuildConfig.VERSION_NAME} • Сборка ${BuildConfig.VERSION_CODE}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MiragePalette.TextSecondary,
                )
                Text(
                    text = "Xray-core + Hysteria 2",
                    style = MaterialTheme.typography.bodySmall,
                    color = MiragePalette.TextSecondary,
                )
            }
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

    if (showAppPicker) {
        val isIncludeMode = settings.splitTunnelMode == SplitTunnelMode.INCLUDE
        AppPickerDialog(
            selfPackage = context.packageName,
            isIncludeMode = isIncludeMode,
            initialSelected = if (isIncludeMode) settings.allowedApps else settings.excludedApps,
            onDismiss = { showAppPicker = false },
            onSave = { updated ->
                val clean = updated - context.packageName
                onUpdateSettings(
                    if (isIncludeMode) {
                        settings.copy(allowedApps = clean)
                    } else {
                        settings.copy(excludedApps = clean)
                    },
                )
                showAppPicker = false
            },
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = MiragePalette.TextMuted,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
    )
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
                    color = if (valid) MiragePalette.TextSecondary else MiragePalette.Error,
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
                        color = MiragePalette.Error,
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
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge, softWrap = true)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MiragePalette.TextSecondary,
                softWrap = true,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun AppPickerDialog(
    selfPackage: String,
    isIncludeMode: Boolean,
    initialSelected: Set<String>,
    onDismiss: () -> Unit,
    onSave: (Set<String>) -> Unit,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var selected by remember(initialSelected, isIncludeMode) { mutableStateOf(initialSelected) }

    val apps = remember {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        resolved
            .map { info ->
                val pkg = info.activityInfo.packageName
                val label = info.loadLabel(pm).toString()
                InstalledAppItem(pkg, label)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    val filtered = remember(apps, query, selected) {
        val base = if (query.isBlank()) apps else apps.filter {
            it.label.contains(query, ignoreCase = true) ||
                it.packageName.contains(query, ignoreCase = true)
        }
        base.sortedByDescending { selected.contains(it.packageName) }
    }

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
                        text = "Выбрано: ${selected.size}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MiragePalette.TextSecondary,
                    )
                    if (selected.isNotEmpty()) {
                        TextButton(
                            onClick = { selected = emptySet() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("Сбросить все")
                        }
                    }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Поиск приложения") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(filtered, key = { it.packageName }) { app ->
                        val isSelf = app.packageName == selfPackage
                        val isChecked = if (isIncludeMode) {
                            !isSelf && selected.contains(app.packageName)
                        } else {
                            isSelf || selected.contains(app.packageName)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !isSelf) {
                                    selected = if (selected.contains(app.packageName)) {
                                        selected - app.packageName
                                    } else {
                                        selected + app.packageName
                                    }
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = isChecked,
                                enabled = !isSelf,
                                onCheckedChange = { checked ->
                                    if (!isSelf) {
                                        selected = if (checked) {
                                            selected + app.packageName
                                        } else {
                                            selected - app.packageName
                                        }
                                    }
                                },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                val suffix = when {
                                    isSelf && isIncludeMode -> " (нельзя пустить в VPN)"
                                    isSelf -> " (всегда исключено)"
                                    else -> ""
                                }
                                Text(
                                    text = "${app.label}$suffix",
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = app.packageName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MiragePalette.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(selected) }) {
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
