package com.bothost.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bothost.app.model.BotProject
import com.bothost.app.model.BotStatus
import com.bothost.app.runtime.BotManager
import com.bothost.app.runtime.LogStore
import com.bothost.app.service.BotHostService
import com.bothost.app.ui.*
import com.bothost.app.ui.theme.BotColors
import com.bothost.app.ui.theme.BotHostTheme
import com.bothost.app.util.ZipManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* состояние перечитывается в onResume */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        BotManager.init(this)
        BotManager.warmUpPython() // тяжёлый старт интерпретатора - в фоне, не блокируя интерфейс
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { BotHostTheme { BotHostApp() } }
    }

    override fun onResume() {
        super.onResume()
        UiSignals.tickResume()
    }
}

private fun queryFileName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
}

private fun shareText(context: Context, title: String, text: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, title)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(send, title))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotHostApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    val bots by BotManager.bots.collectAsState()
    val statuses by BotManager.statuses.collectAsState()
    val runtime by BotManager.runtime.collectAsState()
    val logsMap by BotManager.logs.collectAsState()
    val terminalMap by BotManager.terminal.collectAsState()
    val cwdMap by BotManager.terminalCwd.collectAsState()
    val pythonReady by BotManager.pythonReady.collectAsState()
    val pythonError by BotManager.pythonError.collectAsState()
    val webPort by BotHostService.webPort.collectAsState()

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selectedBotId by rememberSaveable { mutableStateOf<String?>(null) }
    var consoleTerminal by rememberSaveable { mutableStateOf(false) }
    var filesBotId by rememberSaveable { mutableStateOf<String?>(null) }
    var filesOpenPath by rememberSaveable { mutableStateOf<String?>(null) }

    var busyMessage by remember { mutableStateOf<String?>(null) }
    var errorDialog by remember { mutableStateOf<String?>(null) }
    var renameTarget by remember { mutableStateOf<BotProject?>(null) }
    var entryTarget by remember { mutableStateOf<BotProject?>(null) }
    var deleteTarget by remember { mutableStateOf<BotProject?>(null) }
    var forceTarget by remember { mutableStateOf<BotProject?>(null) }
    var pendingUpdateBotId by remember { mutableStateOf<String?>(null) }
    var pendingExportBotId by remember { mutableStateOf<String?>(null) }
    var commandRunning by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }

    fun toast(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }

    // Выбранный бот всегда должен существовать (кроме режима «Общий терминал»).
    LaunchedEffect(bots) {
        val sel = selectedBotId
        if (sel != null && bots.none { it.id == sel }) selectedBotId = bots.firstOrNull()?.id
        else if (sel == null && bots.isNotEmpty() && !consoleTerminal) selectedBotId = bots.first().id
    }

    // ------------------------------------------------------------ импорт / экспорт
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val updateId = pendingUpdateBotId
        pendingUpdateBotId = null
        scope.launch {
            busyMessage = if (updateId != null) "Обновление кода…" else "Распаковка архива…"
            val open = { context.contentResolver.openInputStream(uri) }
            if (updateId != null) {
                val r = withContext(Dispatchers.IO) { BotManager.updateFromZip(updateId, open) }
                busyMessage = null
                r.onSuccess { toast("Код обновлён. .env и данные сохранены.") }
                    .onFailure { errorDialog = it.message ?: "Не удалось обновить" }
            } else {
                val r = withContext(Dispatchers.IO) {
                    BotManager.importAuto(open, queryFileName(context, uri) ?: "bot.zip")
                }
                busyMessage = null
                r.onSuccess { bot ->
                    selectedBotId = bot.id
                    toast("Бот «${bot.name}» добавлен. Точка входа: ${bot.entryFile}")
                }.onFailure { errorDialog = it.message ?: "Не удалось импортировать" }
            }
        }
    }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
        val id = pendingExportBotId
        pendingExportBotId = null
        if (uri == null || id == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyMessage = "Создание архива…"
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val out = context.contentResolver.openOutputStream(uri) ?: error("Не удалось открыть файл для записи")
                    out.use { BotManager.exportZip(id, it).getOrThrow() }
                }
            }
            busyMessage = null
            r.onSuccess { toast("Архив сохранён") }.onFailure { errorDialog = it.message ?: "Ошибка экспорта" }
        }
    }
    fun pickImport() {
        pendingUpdateBotId = null
        importPicker.launch(arrayOf("*/*"))
    }

    fun runCommand(botId: String?, command: String) {
        scope.launch {
            commandRunning = true
            withContext(Dispatchers.IO) { BotManager.runTerminalCommand(botId, command) }
            commandRunning = false
        }
    }

    val actions = remember {
        BotActions(
            onStart = { bot ->
                if (!BotHostService.startHost(context)) toast("Не удалось запустить фоновую службу: проверьте разрешения")
                BotManager.startBot(bot.id)
            },
            onStop = { bot -> BotManager.stopBot(bot.id) },
            onRestart = { bot ->
                if (!BotHostService.startHost(context)) toast("Не удалось запустить фоновую службу: проверьте разрешения")
                BotManager.restartBot(bot.id)
            },
            onForceStop = { bot -> forceTarget = bot },
            onOpenLogs = { bot -> selectedBotId = bot.id; consoleTerminal = false; tab = 1 },
            onOpenFiles = { bot -> filesOpenPath = null; filesBotId = bot.id },
            onEditEnv = { bot -> filesOpenPath = ".env"; filesBotId = bot.id },
            onRename = { bot -> renameTarget = bot },
            onPickEntry = { bot -> entryTarget = bot },
            onUpdateZip = { bot ->
                if (statuses[bot.id]?.isAlive == true) toast("Сначала остановите бота")
                else { pendingUpdateBotId = bot.id; importPicker.launch(arrayOf("*/*")) }
            },
            onExport = { bot -> pendingExportBotId = bot.id; exportPicker.launch("${bot.name}.zip") },
            onInstallDeps = { bot ->
                if (!File(bot.directoryPath, "requirements.txt").isFile) {
                    toast("В боте нет файла requirements.txt")
                } else {
                    selectedBotId = bot.id; consoleTerminal = true; tab = 1
                    runCommand(bot.id, "pip install -r requirements.txt")
                }
            },
            onDelete = { bot -> deleteTarget = bot },
            onToggleAutoStart = { bot, v -> BotManager.setAutoStartOnBoot(bot.id, v) },
            onToggleAutoRestart = { bot, v -> BotManager.setAutoRestartOnCrash(bot.id, v) },
            onToggleAutoDeps = { bot, v -> BotManager.setAutoInstallDeps(bot.id, v) }
        )
    }

    val aliveCount = statuses.values.count { it.isAlive }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = BotColors.BgObsidian,
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CyberCoreEmblem(size = 32.dp, active = aliveCount > 0 || pythonReady)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text("BotHost Studio", fontWeight = FontWeight.ExtraBold, color = BotColors.TextPrimary, fontSize = 18.sp)
                                Text(
                                    buildString {
                                        append(if (aliveCount > 0) "Активно: $aliveCount" else "Ожидание запуска")
                                        webPort?.let { append(" · Web :$it") }
                                    },
                                    fontSize = 12.sp, color = if (aliveCount > 0) BotColors.AccentEmerald else BotColors.TextMuted
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = BotColors.SurfaceCard)
                )
            },
            floatingActionButton = {
                if (tab == 0 && bots.isNotEmpty()) {
                    ExtendedFloatingActionButton(
                        onClick = { pickImport() },
                        icon = { Icon(Icons.Default.UploadFile, contentDescription = null) },
                        text = { Text("Загрузить бота") },
                        containerColor = BotColors.AccentEmerald,
                        contentColor = androidx.compose.ui.graphics.Color(0xFF041F16)
                    )
                }
            },
            bottomBar = {
                NavigationBar(containerColor = BotColors.SurfaceCard) {
                    NavigationBarItem(
                        selected = tab == 0, onClick = { tab = 0 },
                        icon = { Icon(Icons.Default.SmartToy, contentDescription = null) }, label = { Text("Боты") }
                    )
                    NavigationBarItem(
                        selected = tab == 1, onClick = { tab = 1 },
                        icon = { Icon(Icons.Default.Terminal, contentDescription = null) }, label = { Text("Консоль") }
                    )
                    NavigationBarItem(
                        selected = tab == 2, onClick = { tab = 2 },
                        icon = { Icon(Icons.Default.Dns, contentDescription = null) }, label = { Text("Хост и ПК") }
                    )
                }
            }
        ) { padding ->
            Box(modifier = Modifier.padding(padding).fillMaxSize()) {
                when (tab) {
                    0 -> BotsTab(
                        bots = bots, statuses = statuses, runtime = runtime,
                        pythonReady = pythonReady, pythonError = pythonError,
                        actions = actions, onImport = { pickImport() }, onStopAll = { BotManager.stopAll() }
                    )
                    1 -> {
                        val termKey = selectedBotId ?: "_global"
                        val botName = bots.find { it.id == selectedBotId }?.name
                        ConsoleTab(
                            bots = bots,
                            selectedBotId = selectedBotId,
                            onSelectBot = { selectedBotId = it },
                            showTerminal = consoleTerminal,
                            onShowTerminal = { consoleTerminal = it },
                            logs = selectedBotId?.let { logsMap[it] }.orEmpty(),
                            terminalLines = terminalMap[termKey].orEmpty(),
                            prompt = BotManager.promptFor(botName, cwdMap[termKey].orEmpty()),
                            commandRunning = commandRunning,
                            onClearLogs = { selectedBotId?.let { BotManager.clearLogs(it) } },
                            onClearTerminal = { BotManager.clearTerminal(selectedBotId) },
                            onRunCommand = { cmd -> runCommand(selectedBotId, cmd) },
                            onCopyLogs = {
                                selectedBotId?.let {
                                    clipboard.setText(AnnotatedString(LogStore.exportText(it)))
                                    toast("Лог скопирован")
                                }
                            },
                            onShareLogs = {
                                selectedBotId?.let { shareText(context, "Лог бота $botName", LogStore.exportText(it)) }
                            }
                        )
                    }
                    else -> HostTab(pythonReady = pythonReady, pythonError = pythonError, onToast = { toast(it) })
                }
            }
        }

        filesBotId?.let { id ->
            FilesScreen(botId = id, openPath = filesOpenPath, onClose = { filesBotId = null; filesOpenPath = null })
        }
    }

    // ------------------------------------------------------------ диалоги
    busyMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp))
                    Spacer(Modifier.width(16.dp))
                    Text(msg)
                }
            }
        )
    }

    errorDialog?.let { msg ->
        AlertDialog(
            onDismissRequest = { errorDialog = null },
            title = { Text("Не получилось") },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = { errorDialog = null }) { Text("OK") } }
        )
    }

    renameTarget?.let { bot ->
        var name by remember(bot.id) { mutableStateOf(bot.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Название бота") },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = { BotManager.renameBot(bot.id, name); renameTarget = null }) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Отмена") } }
        )
    }

    entryTarget?.let { bot ->
        EntryPickerDialog(
            bot = bot,
            onPick = { BotManager.updateEntryFile(bot.id, it); entryTarget = null },
            onDismiss = { entryTarget = null }
        )
    }

    deleteTarget?.let { bot ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Удалить «${bot.name}»?") },
            text = { Text("Бот будет остановлен, его файлы (включая .env и базы данных) и логи удалены безвозвратно. Сделайте экспорт в ZIP, если нужна копия.") },
            confirmButton = {
                TextButton(onClick = {
                    if (filesBotId == bot.id) filesBotId = null
                    BotManager.deleteBot(bot.id)
                    deleteTarget = null
                }) { Text("Удалить", color = BotColors.DangerCoral) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Отмена") } }
        )
    }

    forceTarget?.let { bot ->
        AlertDialog(
            onDismissRequest = { forceTarget = null },
            title = { Text("Принудительная остановка") },
            text = {
                Text(
                    "Бот «${bot.name}» завис во внешнем вызове и не реагирует на остановку. " +
                        "Единственный способ - перезапустить процесс BotHost: остальные боты, работавшие до этого, поднимутся автоматически через несколько секунд."
                )
            },
            confirmButton = {
                TextButton(onClick = { forceTarget = null; BotHostService.forceRestartHost() }) {
                    Text("Перезапустить хост", color = BotColors.DangerCoral)
                }
            },
            dismissButton = { TextButton(onClick = { forceTarget = null }) { Text("Отмена") } }
        )
    }
}

@Composable
private fun EntryPickerDialog(bot: BotProject, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val files = remember(bot.id) { ZipManager.listPythonFiles(File(bot.directoryPath)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Файл запуска") },
        text = {
            if (files.isEmpty()) {
                Text("В проекте нет .py файлов")
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(files) { f ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { onPick(f) }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = f == bot.entryFile, onClick = { onPick(f) })
                            Spacer(Modifier.width(8.dp))
                            Text(f)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } }
    )
}
