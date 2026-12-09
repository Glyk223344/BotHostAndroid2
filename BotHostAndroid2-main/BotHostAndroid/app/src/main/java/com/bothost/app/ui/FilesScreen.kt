package com.bothost.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bothost.app.model.BotFileEntry
import com.bothost.app.runtime.BotManager
import com.bothost.app.ui.theme.BotColors
import com.bothost.app.util.ZipManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Файловый менеджер и текстовый редактор для одного бота (код, .env, requirements.txt).
 * openPath - сразу открыть файл (если его нет, откроется пустой буфер для создания).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilesScreen(botId: String, openPath: String?, onClose: () -> Unit) {
    val bot = BotManager.findBot(botId)
    if (bot == null) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val root = remember(bot.directoryPath) { File(bot.directoryPath) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    var dir by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<BotFileEntry>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }

    var editing by remember { mutableStateOf<String?>(null) } // не saveable: текст не переживает пересоздание, иначе можно сохранить пустой файл поверх настоящего
    var text by remember { mutableStateOf("") }
    var original by remember { mutableStateOf("") }
    val dirty = editing != null && text != original

    var askDiscard by remember { mutableStateOf(false) }
    var askNew by remember { mutableStateOf<Boolean?>(null) } // true = файл, false = папка
    var askDelete by remember { mutableStateOf<BotFileEntry?>(null) }

    fun say(msg: String) {
        scope.launch { snackbar.showSnackbar(msg) }
    }

    fun openFile(path: String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val f = ZipManager.resolveSafeFile(root, path)
                    when {
                        !f.exists() -> ""
                        f.length() > ZipManager.MAX_EDIT_BYTES -> error("Файл больше ${ZipManager.MAX_EDIT_BYTES / 1024} КБ - откройте его через веб-панель на ПК")
                        ZipManager.looksBinary(f) -> error("Бинарный файл нельзя редактировать")
                        else -> f.readText()
                    }
                }
            }
            result.onSuccess { content ->
                text = content
                original = content
                editing = path
            }.onFailure { say(it.message ?: "Не удалось открыть файл") }
        }
    }

    fun save() {
        val path = editing ?: return
        val content = text
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val f = ZipManager.resolveSafeFile(root, path)
                    f.parentFile?.mkdirs()
                    f.writeText(content)
                }
            }
            r.onSuccess {
                original = content
                reload++
                say("Сохранено. Перезапустите бота, чтобы изменения вступили в силу.")
            }.onFailure { say(it.message ?: "Ошибка сохранения") }
        }
    }

    LaunchedEffect(dir, reload) {
        entries = withContext(Dispatchers.IO) { runCatching { ZipManager.listDir(root, dir) }.getOrDefault(emptyList()) }
    }
    LaunchedEffect(Unit) {
        if (openPath != null && editing == null) openFile(openPath)
    }

    fun goBack() {
        when {
            editing != null -> if (dirty) askDiscard = true else editing = null
            dir.isNotEmpty() -> dir = dir.substringBeforeLast('/', "")
            else -> onClose()
        }
    }
    BackHandler { goBack() }

    Scaffold(
        containerColor = BotColors.BgObsidian,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(editing ?: bot.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 17.sp)
                        Text(
                            if (editing != null) (if (dirty) "● есть несохранённые изменения" else "сохранено") else "/" + dir,
                            fontSize = 11.sp, color = if (dirty) BotColors.AccentAmber else BotColors.TextMuted
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { goBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") }
                },
                actions = {
                    if (editing != null) {
                        IconButton(onClick = { save() }, enabled = dirty) {
                            Icon(Icons.Default.Save, contentDescription = "Сохранить", tint = if (dirty) BotColors.AccentEmerald else BotColors.TextMuted)
                        }
                    } else {
                        IconButton(onClick = { askNew = true }) { Icon(Icons.Default.NoteAdd, contentDescription = "Новый файл") }
                        IconButton(onClick = { askNew = false }) { Icon(Icons.Default.CreateNewFolder, contentDescription = "Новая папка") }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = BotColors.SurfaceCard)
            )
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            if (editing != null) {
                Column(modifier = Modifier.fillMaxSize().imePadding()) {
                    if (editing!!.endsWith(".env")) {
                        Text(
                            "Формат: КЛЮЧ=значение, по одной переменной в строке. Токен бота: BOT_TOKEN=123456:ABC…",
                            color = BotColors.TextMuted, fontSize = 12.sp, modifier = Modifier.padding(12.dp, 8.dp)
                        )
                    }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxSize().padding(8.dp),
                        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp)
                    )
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    if (entries.isEmpty()) {
                        item {
                            Text("Папка пуста", color = BotColors.TextMuted, modifier = Modifier.padding(24.dp))
                        }
                    }
                    items(entries, key = { it.relativePath }) { e ->
                        FileRow(
                            entry = e,
                            onClick = { if (e.isDirectory) dir = e.relativePath else openFile(e.relativePath) },
                            onDelete = { askDelete = e }
                        )
                    }
                }
            }
        }
    }

    if (askDiscard) {
        AlertDialog(
            onDismissRequest = { askDiscard = false },
            title = { Text("Несохранённые изменения") },
            text = { Text("Закрыть файл без сохранения?") },
            confirmButton = {
                TextButton(onClick = { askDiscard = false; editing = null }) { Text("Не сохранять", color = BotColors.DangerCoral) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { askDiscard = false }) { Text("Отмена") }
                    TextButton(onClick = { askDiscard = false; save() }) { Text("Сохранить") }
                }
            }
        )
    }

    askNew?.let { isFile ->
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { askNew = null },
            title = { Text(if (isFile) "Новый файл" else "Новая папка") },
            text = {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("Имя") })
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    val rel = if (dir.isEmpty()) name.trim() else "$dir/${name.trim()}"
                    askNew = null
                    if (isFile) {
                        openFile(rel)
                    } else {
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { runCatching { ZipManager.resolveSafeFile(root, rel).mkdirs() } }
                            r.onFailure { say(it.message ?: "Ошибка") }
                            reload++
                        }
                    }
                }) { Text("Создать") }
            },
            dismissButton = { TextButton(onClick = { askNew = null }) { Text("Отмена") } }
        )
    }

    askDelete?.let { e ->
        AlertDialog(
            onDismissRequest = { askDelete = null },
            title = { Text("Удалить?") },
            text = { Text("«${e.relativePath}» будет удалён безвозвратно" + if (e.isDirectory) " вместе со всем содержимым." else ".") },
            confirmButton = {
                TextButton(onClick = {
                    askDelete = null
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { runCatching { ZipManager.resolveSafeFile(root, e.relativePath).deleteRecursively() } }
                        r.onFailure { say(it.message ?: "Ошибка") }
                        reload++
                    }
                }) { Text("Удалить", color = BotColors.DangerCoral) }
            },
            dismissButton = { TextButton(onClick = { askDelete = null }) { Text("Отмена") } }
        )
    }
}

@Composable
private fun FileRow(entry: BotFileEntry, onClick: () -> Unit, onDelete: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (entry.isDirectory) Icons.Default.Folder else Icons.Default.Description,
            contentDescription = null,
            tint = if (entry.isDirectory) BotColors.AccentAmber else BotColors.TextMuted
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(entry.relativePath.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!entry.isDirectory) Text(formatSize(entry.sizeBytes), fontSize = 11.sp, color = BotColors.TextMuted)
        }
        IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, contentDescription = "Удалить", tint = BotColors.TextMuted) }
    }
}
