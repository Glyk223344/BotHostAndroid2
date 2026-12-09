package com.bothost.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bothost.app.model.BotProject
import com.bothost.app.model.BotRuntimeInfo
import com.bothost.app.model.BotStatus
import com.bothost.app.ui.theme.BotColors

class BotActions(
    val onStart: (BotProject) -> Unit,
    val onStop: (BotProject) -> Unit,
    val onRestart: (BotProject) -> Unit,
    val onForceStop: (BotProject) -> Unit,
    val onOpenLogs: (BotProject) -> Unit,
    val onOpenFiles: (BotProject) -> Unit,
    val onEditEnv: (BotProject) -> Unit,
    val onRename: (BotProject) -> Unit,
    val onPickEntry: (BotProject) -> Unit,
    val onUpdateZip: (BotProject) -> Unit,
    val onExport: (BotProject) -> Unit,
    val onInstallDeps: (BotProject) -> Unit,
    val onDelete: (BotProject) -> Unit,
    val onToggleAutoStart: (BotProject, Boolean) -> Unit,
    val onToggleAutoRestart: (BotProject, Boolean) -> Unit,
    val onToggleAutoDeps: (BotProject, Boolean) -> Unit
)

@Composable
fun BotsTab(
    bots: List<BotProject>,
    statuses: Map<String, BotStatus>,
    runtime: Map<String, BotRuntimeInfo>,
    pythonReady: Boolean,
    pythonError: String?,
    actions: BotActions,
    onImport: () -> Unit,
    onStopAll: () -> Unit
) {
    if (bots.isEmpty()) {
        EmptyBots(pythonReady, pythonError, onImport)
        return
    }
    val aliveCount = bots.count { statuses[it.id]?.isAlive == true }
    val errorCount = bots.count { statuses[it.id] == BotStatus.ERROR }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SummaryDashboardCard(
                total = bots.size,
                alive = aliveCount,
                errors = errorCount,
                pythonReady = pythonReady,
                pythonError = pythonError,
                onStopAll = onStopAll
            )
        }
        items(bots, key = { it.id }) { bot ->
            BotCard(bot, statuses[bot.id] ?: BotStatus.STOPPED, runtime[bot.id], actions)
        }
        item { Spacer(Modifier.height(80.dp)) }
    }
}

@Composable
private fun EmptyBots(pythonReady: Boolean, pythonError: String?, onImport: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(104.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(
                    Brush.radialGradient(
                        listOf(BotColors.AccentEmerald.copy(alpha = 0.22f), BotColors.SurfaceCard)
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            CyberCoreEmblem(size = 68.dp, active = pythonReady)
        }
        Spacer(Modifier.height(20.dp))
        Text("Серверный узел готов", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = BotColors.TextPrimary)
        Spacer(Modifier.height(8.dp))
        Text(
            "Загрузите ZIP-архив с проектом или одиночный .py файл. " +
                "Точка входа определится автоматически, а зависимости из requirements.txt установятся сами.",
            color = BotColors.TextMuted,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
            lineHeight = 20.sp
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = onImport,
            shape = RoundedCornerShape(14.dp),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp)
        ) {
            Icon(Icons.Default.UploadFile, contentDescription = null)
            Spacer(Modifier.width(10.dp))
            Text("Развернуть бота", fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
        if (!pythonReady) {
            Spacer(Modifier.height(18.dp))
            PythonNote(pythonError)
        }
    }
}

@Composable
private fun PythonNote(error: String?) {
    if (error != null) {
        Surface(
            color = BotColors.DangerCoral.copy(alpha = 0.14f),
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, BotColors.DangerCoral.copy(alpha = 0.4f))
        ) {
            Text(
                "Ошибка ядра Python: $error",
                color = BotColors.DangerCoral,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = BotColors.AccentSky)
            Spacer(Modifier.width(8.dp))
            Text("Инициализация ядра Python 3.11…", color = BotColors.TextMuted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun SummaryDashboardCard(
    total: Int,
    alive: Int,
    errors: Int,
    pythonReady: Boolean,
    pythonError: String?,
    onStopAll: () -> Unit
) {
    SectionCard(
        borderColor = if (alive > 0) BotColors.AccentEmerald.copy(alpha = 0.4f) else BotColors.BorderSubtle,
        containerColor = BotColors.SurfaceCard
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CyberCoreEmblem(size = 38.dp, active = alive > 0 || pythonReady)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("Кластер ботов", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = BotColors.TextPrimary)
                Text(
                    if (alive > 0) "WakeLock активен · фоновый режим 24/7" else "Ожидание запуска инстансов",
                    color = BotColors.TextMuted,
                    fontSize = 12.sp
                )
            }
            if (alive > 0) {
                FilledTonalButton(
                    onClick = onStopAll,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = BotColors.DangerCoral.copy(alpha = 0.18f),
                        contentColor = BotColors.DangerCoral
                    ),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("Стоп все", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            MetricChip("Всего", total.toString(), BotColors.TextPrimary, Modifier.weight(1f))
            MetricChip("В сети", alive.toString(), BotColors.AccentEmerald, Modifier.weight(1f))
            MetricChip("Сбои", errors.toString(), if (errors > 0) BotColors.DangerCoral else BotColors.TextMuted, Modifier.weight(1f))
        }
        if (!pythonReady) {
            Spacer(Modifier.height(10.dp))
            PythonNote(pythonError)
        }
    }
}

@Composable
private fun BotCard(bot: BotProject, status: BotStatus, info: BotRuntimeInfo?, actions: BotActions) {
    val border = when (status) {
        BotStatus.RUNNING -> BotColors.AccentEmerald.copy(alpha = 0.55f)
        BotStatus.ERROR -> BotColors.DangerCoral.copy(alpha = 0.6f)
        BotStatus.INSTALLING, BotStatus.RESTARTING -> BotColors.AccentAmber.copy(alpha = 0.5f)
        else -> BotColors.BorderSubtle
    }
    var showAutomation by remember(bot.id) { mutableStateOf(false) }

    SectionCard(borderColor = border) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(bot.name, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(2.dp))
                Surface(
                    color = BotColors.BgElevatedDark,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, BotColors.BorderSubtle)
                ) {
                    Text(
                        text = bot.entryFile,
                        color = BotColors.AccentSky,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            StatusPill(status)
            BotMenu(bot, actions)
        }

        val runningInfo = status == BotStatus.RUNNING && info != null && info.startedAt > 0
        if (runningInfo || (info != null && (info.restarts > 0 || info.lastExit.isNotEmpty()))) {
            Spacer(Modifier.height(10.dp))
            Surface(
                color = BotColors.BgElevatedDark,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (runningInfo) UptimeText(info!!.startedAt)
                    if (info != null && info.restarts > 0) {
                        Text("↻ рестартов: ${info.restarts}", fontSize = 12.sp, color = BotColors.AccentAmber)
                    }
                    if (status != BotStatus.RUNNING && info != null && info.lastExit.isNotEmpty()) {
                        Text(
                            "выход: ${info.lastExit}",
                            fontSize = 12.sp,
                            color = if (status == BotStatus.ERROR) BotColors.DangerCoral else BotColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            when (status) {
                BotStatus.STOPPED, BotStatus.ERROR -> Button(
                    onClick = { actions.onStart(bot) },
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Запуск", fontWeight = FontWeight.Bold)
                }
                BotStatus.STOPPING -> OutlinedButton(
                    onClick = { actions.onForceStop(bot) },
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, BotColors.DangerCoral)
                ) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = BotColors.DangerCoral, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Убить", color = BotColors.DangerCoral)
                }
                else -> Button(
                    onClick = { actions.onStop(bot) },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = BotColors.DangerCoral, contentColor = BotColors.TextPrimary),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Стоп", fontWeight = FontWeight.Bold)
                }
            }
            FilledTonalIconButton(
                onClick = { actions.onRestart(bot) },
                enabled = status != BotStatus.STOPPING,
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(Icons.Default.RestartAlt, contentDescription = "Перезапустить")
            }
            Spacer(Modifier.weight(1f))
            OutlinedButton(
                onClick = { actions.onOpenLogs(bot) },
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Icon(Icons.Default.Terminal, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("Логи", fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = { actions.onOpenFiles(bot) },
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("Код", fontSize = 12.sp)
            }
        }

        Spacer(Modifier.height(6.dp))
        TextButton(
            onClick = { showAutomation = !showAutomation },
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            modifier = Modifier.height(30.dp)
        ) {
            Icon(
                if (showAutomation) Icons.Default.ExpandLess else Icons.Default.Tune,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = BotColors.TextMuted
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (showAutomation) "Скрыть параметры автозапуска" else "Автозапуск и зависимости",
                fontSize = 12.sp,
                color = BotColors.TextMuted
            )
        }

        if (showAutomation) {
            HorizontalDivider(color = BotColors.BorderSubtle, modifier = Modifier.padding(vertical = 4.dp))
            SwitchRow("Автозапуск при включении телефона", bot.autoStartOnBoot) { actions.onToggleAutoStart(bot, it) }
            SwitchRow("Авторестарт при падении (5с → 5м)", bot.autoRestartOnCrash) { actions.onToggleAutoRestart(bot, it) }
            SwitchRow("Автоустановка из requirements.txt", bot.autoInstallDeps) { actions.onToggleAutoDeps(bot, it) }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, fontSize = 13.sp, color = BotColors.TextSecondary, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.scale(0.82f))
    }
}

@Composable
private fun MenuEntry(text: String, icon: ImageVector, danger: Boolean = false, onClick: () -> Unit) {
    val tint = if (danger) BotColors.DangerCoral else BotColors.TextMuted
    DropdownMenuItem(
        text = { Text(text, color = if (danger) BotColors.DangerCoral else BotColors.TextPrimary) },
        leadingIcon = { Icon(icon, contentDescription = null, tint = tint) },
        onClick = onClick
    )
}

@Composable
private fun BotMenu(bot: BotProject, actions: BotActions) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, contentDescription = "Меню") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuEntry("Редактировать .env (токен)", Icons.Default.Key) { open = false; actions.onEditEnv(bot) }
            MenuEntry("Переименовать", Icons.Default.Edit) { open = false; actions.onRename(bot) }
            MenuEntry("Выбрать файл запуска", Icons.Default.Code) { open = false; actions.onPickEntry(bot) }
            MenuEntry("Установить зависимости", Icons.Default.Download) { open = false; actions.onInstallDeps(bot) }
            MenuEntry("Обновить код из ZIP", Icons.Default.Refresh) { open = false; actions.onUpdateZip(bot) }
            MenuEntry("Экспорт в ZIP (бэкап)", Icons.Default.Share) { open = false; actions.onExport(bot) }
            HorizontalDivider()
            MenuEntry("Удалить бота", Icons.Default.Delete, danger = true) { open = false; actions.onDelete(bot) }
        }
    }
}
