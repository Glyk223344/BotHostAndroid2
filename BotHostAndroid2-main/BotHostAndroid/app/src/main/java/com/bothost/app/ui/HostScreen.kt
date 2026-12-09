package com.bothost.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import com.bothost.app.service.BotHostService
import com.bothost.app.ui.theme.BotColors
import com.bothost.app.util.HostPrefs
import com.bothost.app.util.LocalAddress
import com.bothost.app.util.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private fun openUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
    }
}

@Composable
fun HostTab(
    pythonReady: Boolean,
    pythonError: String?,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val resumeTick by UiSignals.resume.collectAsState()
    val webPort by BotHostService.webPort.collectAsState()
    val webError by BotHostService.webError.collectAsState()

    var portText by rememberSaveable { mutableStateOf(HostPrefs.getWebPort(context).toString()) }
    var authEnabled by remember { mutableStateOf(HostPrefs.isWebAuthEnabled(context)) }
    var autoWeb by remember { mutableStateOf(HostPrefs.isAutoStartWeb(context)) }
    var pin by remember { mutableStateOf(HostPrefs.getWebPin(context)) }
    var showPin by rememberSaveable { mutableStateOf(false) }

    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val ignoringBattery = remember(resumeTick) { pm.isIgnoringBatteryOptimizations(context.packageName) }
    val notificationsOn = remember(resumeTick) { NotificationManagerCompat.from(context).areNotificationsEnabled() }
    val addresses by produceState<List<LocalAddress>>(initialValue = emptyList(), webPort, resumeTick) {
        while (true) {
            value = withContext(Dispatchers.IO) { NetworkUtils.getLocalAddresses() }
            delay(5_000)
        }
    }

    val running = webPort != null
    val portValue = portText.toIntOrNull()
    val portValid = portValue != null && portValue in 1024..65535

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SectionCard(borderColor = if (running) BotColors.AccentEmerald.copy(alpha = 0.55f) else BotColors.BorderSubtle) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Language,
                    contentDescription = null,
                    tint = if (running) BotColors.AccentEmerald else BotColors.TextMuted
                )
                Spacer(Modifier.width(10.dp))
                Text("Веб-студия для ПК", fontWeight = FontWeight.ExtraBold, fontSize = 17.sp, modifier = Modifier.weight(1f))
                StatusChip(running)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Полноценная IDE-панель в браузере компьютера: живые логи, редактор кода с горячими клавишами, терминал и загрузка ZIP по локальной Wi-Fi.",
                color = BotColors.TextMuted, fontSize = 13.sp, lineHeight = 18.sp
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                    label = { Text("Порт") },
                    singleLine = true,
                    enabled = !running,
                    isError = !portValid,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(120.dp)
                )
                Spacer(Modifier.width(12.dp))
                if (running) {
                    Button(
                        onClick = { BotHostService.toggleWeb(context, false) },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BotColors.DangerCoral, contentColor = BotColors.TextPrimary)
                    ) { Text("Остановить сервер", fontWeight = FontWeight.Bold) }
                } else {
                    Button(
                        enabled = portValid,
                        shape = RoundedCornerShape(12.dp),
                        onClick = { BotHostService.toggleWeb(context, true, portValue ?: 8080) }
                    ) { Text("Запустить сервер", fontWeight = FontWeight.Bold) }
                }
            }
            if (!portValid) Text("Допустимый диапазон портов: 1024–65535", color = BotColors.DangerCoral, fontSize = 12.sp)
            webError?.let { Text(it, color = BotColors.DangerCoral, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }

            if (running) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    color = BotColors.BgElevatedDark,
                    border = BorderStroke(1.dp, BotColors.AccentSky.copy(alpha = 0.35f)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        if (addresses.isEmpty()) {
                            Text("Wi-Fi интерфейс не найден. Подключитесь к Wi-Fi или включите точку доступа.", color = BotColors.AccentAmber, fontSize = 13.sp)
                        } else {
                            Text("Локальные адреса панели:", color = BotColors.TextMuted, fontSize = 11.sp)
                            addresses.forEach { addr ->
                                val url = "http://${addr.ip}:$webPort"
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(url, color = BotColors.AccentSky, fontFamily = FontFamily.Monospace, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                    IconButton(onClick = { clipboard.setText(AnnotatedString(url)); onToast("URL скопирован") }) {
                                        Icon(Icons.Default.ContentCopy, contentDescription = "Копировать адрес", tint = BotColors.AccentSky, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = BotColors.BorderSubtle, modifier = Modifier.padding(vertical = 12.dp))

            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Авторизация по PIN-коду", fontWeight = FontWeight.SemiBold)
                    Text(
                        if (authEnabled) "Защищённая сессия HttpOnly + защита от брутфорса" else "ОТКЛЮЧЕНА: доступ открыт всем устройствам в сети",
                        color = if (authEnabled) BotColors.TextMuted else BotColors.DangerCoral, fontSize = 12.sp
                    )
                }
                Switch(checked = authEnabled, onCheckedChange = { authEnabled = it; HostPrefs.setWebAuthEnabled(context, it) })
            }
            if (authEnabled) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    color = BotColors.BgElevatedDark,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, BotColors.BorderSubtle),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                        Text(
                            text = if (showPin) pin else "••••••",
                            fontFamily = FontFamily.Monospace, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 4.sp,
                            color = BotColors.AccentEmerald, modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { showPin = !showPin }) {
                            Icon(if (showPin) Icons.Default.VisibilityOff else Icons.Default.Visibility, contentDescription = "Показать PIN")
                        }
                        IconButton(onClick = { clipboard.setText(AnnotatedString(pin)); onToast("PIN скопирован") }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "Копировать PIN")
                        }
                        IconButton(onClick = { pin = HostPrefs.regenerateWebPin(context); onToast("Новый PIN создан, старые сессии сброшены") }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Сгенерировать новый PIN")
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Автозапуск веб-панели при старте Android", fontSize = 13.sp, color = BotColors.TextSecondary, modifier = Modifier.weight(1f))
                Switch(checked = autoWeb, onCheckedChange = { autoWeb = it; HostPrefs.setAutoStartWeb(context, it) })
            }
        }

        SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CyberCoreEmblem(size = 34.dp, active = pythonReady)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("Среда выполнения Python 3.11", fontWeight = FontWeight.Bold)
                    Text(
                        when {
                            pythonError != null -> "Ошибка запуска: $pythonError"
                            pythonReady -> "Chaquopy Runtime активен · aiogram 3.13 / pyTelegramBotAPI"
                            else -> "Инициализация…"
                        },
                        color = if (pythonError != null) BotColors.DangerCoral else BotColors.TextMuted, fontSize = 12.sp
                    )
                }
            }
        }

        SectionCard(borderColor = if (ignoringBattery) BotColors.BorderSubtle else BotColors.AccentAmber.copy(alpha = 0.6f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.BatteryChargingFull, contentDescription = null, tint = if (ignoringBattery) BotColors.AccentEmerald else BotColors.AccentAmber)
                Spacer(Modifier.width(8.dp))
                Text("Энергосбережение и фон", fontWeight = FontWeight.Bold, fontSize = 17.sp)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (ignoringBattery) "Исключение из Doze-режима активно — система не усыпит ботов в фоне."
                else "Оптимизация батареи включена: Android может выгрузить службу при блокировке экрана.",
                color = BotColors.TextMuted, fontSize = 13.sp
            )
            if (!ignoringBattery) {
                Spacer(Modifier.height(10.dp))
                Button(
                    shape = RoundedCornerShape(10.dp),
                    onClick = {
                        try {
                            context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:${context.packageName}")
                            })
                        } catch (_: Exception) {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }
                ) { Text("Разрешить работу без ограничений") }
            }
            if (!notificationsOn) {
                HorizontalDivider(color = BotColors.BorderSubtle, modifier = Modifier.padding(vertical = 10.dp))
                Text(
                    "Уведомления отключены. Рекомендуется включить постоянное уведомление службы для максимального приоритета процесса.",
                    color = BotColors.AccentAmber, fontSize = 13.sp
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    shape = RoundedCornerShape(10.dp),
                    onClick = {
                        val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        }
                        try { context.startActivity(i) } catch (_: Exception) { }
                    }
                ) { Text("Настройки уведомлений") }
            }
        }

        SectionCard {
            Text("Защита от агрессивных прошивок", fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "На устройствах Xiaomi (MIUI/HyperOS), Huawei, Samsung и Realme закрепите BotHost в меню недавних приложений (замок) и разрешите «Автозапуск» в настройках безопасности.",
                color = BotColors.TextMuted, fontSize = 13.sp
            )
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                shape = RoundedCornerShape(10.dp),
                onClick = { openUrl(context, "https://dontkillmyapp.com/") }
            ) {
                Text("Гайд для ${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }}")
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun StatusChip(running: Boolean) {
    val color = if (running) BotColors.AccentEmerald else BotColors.TextMuted
    Surface(
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f)),
        shape = RoundedCornerShape(999.dp)
    ) {
        Text(
            if (running) "ОНЛАЙН" else "ВЫКЛ",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = color
        )
    }
}
