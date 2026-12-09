package com.bothost.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bothost.app.model.BotProject
import com.bothost.app.ui.theme.BotColors
import kotlinx.coroutines.launch

private const val PROMPT_MARK = '\u0001'

@Composable
fun ConsoleTab(
    bots: List<BotProject>,
    selectedBotId: String?,
    onSelectBot: (String?) -> Unit,
    showTerminal: Boolean,
    onShowTerminal: (Boolean) -> Unit,
    logs: List<String>,
    terminalLines: List<String>,
    prompt: String,
    commandRunning: Boolean,
    onClearLogs: () -> Unit,
    onClearTerminal: () -> Unit,
    onRunCommand: (String) -> Unit,
    onCopyLogs: () -> Unit,
    onShareLogs: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = if (showTerminal) 1 else 0, containerColor = BotColors.BgObsidian) {
            Tab(selected = !showTerminal, onClick = { onShowTerminal(false) }, text = { Text("Логи") })
            Tab(selected = showTerminal, onClick = { onShowTerminal(true) }, text = { Text("Терминал") })
        }

        if (bots.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (showTerminal) {
                    FilterChip(selected = selectedBotId == null, onClick = { onSelectBot(null) }, label = { Text("Общий") })
                }
                bots.forEach { bot ->
                    FilterChip(selected = bot.id == selectedBotId, onClick = { onSelectBot(bot.id) }, label = { Text(bot.name, maxLines = 1) })
                }
            }
        }

        if (showTerminal) {
            TerminalPane(terminalLines, prompt, commandRunning, onClearTerminal, onRunCommand)
        } else if (selectedBotId == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Выберите бота, чтобы увидеть его логи", color = BotColors.TextMuted)
            }
        } else {
            LogsPane(logs, onClearLogs, onCopyLogs, onShareLogs)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LogsPane(
    logs: List<String>,
    onClear: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var follow by rememberSaveable { mutableStateOf(true) }
    val filtered = remember(logs, query) {
        if (query.isBlank()) logs else logs.filter { it.contains(query, ignoreCase = true) }
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val atEnd by remember { derivedStateOf { !listState.canScrollForward } }

    // Пользователь потянул список вверх -> перестаём «липнуть» к концу; вернулся вниз -> снова следим.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to atEnd }.collect { (scrolling, end) ->
            if (scrolling && !end) follow = false else if (end) follow = true
        }
    }
    LaunchedEffect(filtered.size, follow) {
        if (follow && filtered.isNotEmpty()) listState.scrollToItem(filtered.lastIndex)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("${filtered.size} строк", color = BotColors.TextMuted, fontSize = 12.sp, modifier = Modifier.weight(1f).padding(start = 4.dp))
            IconButton(onClick = { searchOpen = !searchOpen; if (!searchOpen) query = "" }) {
                Icon(Icons.Default.Search, contentDescription = "Поиск", tint = if (searchOpen) BotColors.AccentEmerald else BotColors.TextMuted)
            }
            IconButton(onClick = onCopy) { Icon(Icons.Default.ContentCopy, contentDescription = "Копировать всё", tint = BotColors.TextMuted) }
            IconButton(onClick = onShare) { Icon(Icons.Default.Share, contentDescription = "Поделиться", tint = BotColors.TextMuted) }
            IconButton(onClick = onClear) { Icon(Icons.Default.DeleteSweep, contentDescription = "Очистить", tint = BotColors.TextMuted) }
        }
        if (searchOpen) {
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                placeholder = { Text("Фильтр по тексту") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
            )
            Spacer(Modifier.height(6.dp))
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Box(
                modifier = Modifier.fillMaxSize().background(BotColors.ConsoleBg, RoundedCornerShape(12.dp)).padding(10.dp)
            ) {
                if (filtered.isEmpty()) {
                    Text(
                        if (logs.isEmpty()) "Логов пока нет. Запустите бота." else "Ничего не найдено",
                        color = BotColors.TextMuted, fontSize = 13.sp
                    )
                } else {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                        itemsIndexed(filtered, key = { index, _ -> index }) { _, line ->
                            Text(
                                text = line,
                                color = logLineColor(line),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                modifier = Modifier.fillMaxWidth().combinedClickable(
                                    onClick = {},
                                    onLongClick = { clipboard.setText(AnnotatedString(line)) }
                                )
                            )
                        }
                    }
                }
            }
            if (!follow && filtered.isNotEmpty()) {
                SmallFloatingActionButton(
                    onClick = { follow = true; scope.launch { listState.scrollToItem(filtered.lastIndex) } },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                    containerColor = BotColors.SurfaceElevated
                ) { Icon(Icons.Default.KeyboardArrowDown, contentDescription = "К последней строке") }
            }
        }
    }
}

@Composable
private fun TerminalPane(
    lines: List<String>,
    prompt: String,
    running: Boolean,
    onClear: () -> Unit,
    onRun: (String) -> Unit
) {
    var input by rememberSaveable { mutableStateOf("") }
    val history = remember { mutableStateListOf<String>() }
    var histPos by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    val shown = if (lines.isEmpty()) listOf("BotHost Terminal. Введите help для списка команд.") else lines

    LaunchedEffect(shown.size) { listState.scrollToItem(shown.lastIndex) }

    fun submit(cmd: String) {
        val c = cmd.trim()
        if (c.isEmpty() || running) return
        history.add(c)
        histPos = history.size
        input = ""
        onRun(c)
    }

    Column(modifier = Modifier.fillMaxSize().imePadding()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
            Box(modifier = Modifier.fillMaxSize().background(BotColors.ConsoleBg, RoundedCornerShape(12.dp)).padding(10.dp)) {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(shown, key = { index, _ -> index }) { _, line ->
                        val isCmd = line.isNotEmpty() && line[0] == PROMPT_MARK
                        Text(
                            text = if (isCmd) line.drop(1) else line,
                            color = if (isCmd) BotColors.AccentEmerald else BotColors.LogDefault,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    }
                }
            }
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("help", "ls", "pwd", "pip list", "cat requirements.txt").forEach { q ->
                AssistChip(onClick = { submit(q) }, label = { Text(q, fontSize = 12.sp) }, enabled = !running)
            }
            AssistChip(onClick = onClear, label = { Text("clear", fontSize = 12.sp) })
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { raw ->
                    input = if (raw.contains('\n')) {
                        raw.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" && ")
                    } else raw
                },
                modifier = Modifier.weight(1f),
                singleLine = true,
                enabled = !running,
                prefix = { Text("$prompt ", color = BotColors.AccentEmerald, fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submit(input) })
            )
            IconButton(onClick = {
                if (history.isNotEmpty()) { histPos = maxOf(0, histPos - 1); input = history[histPos] }
            }) { Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Предыдущая команда") }
            IconButton(onClick = {
                if (history.isNotEmpty()) {
                    histPos = minOf(history.size, histPos + 1)
                    input = if (histPos >= history.size) "" else history[histPos]
                }
            }) { Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Следующая команда") }
            if (running) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                IconButton(onClick = { submit(input) }) { Icon(Icons.Default.PlayArrow, contentDescription = "Выполнить", tint = BotColors.AccentEmerald) }
            }
        }
    }
}
