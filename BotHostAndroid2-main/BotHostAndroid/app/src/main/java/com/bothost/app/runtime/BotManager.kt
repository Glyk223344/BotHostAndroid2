package com.bothost.app.runtime

import android.content.Context
import com.bothost.app.model.BotProject
import com.bothost.app.model.BotRuntimeInfo
import com.bothost.app.model.BotStatus
import com.bothost.app.util.ZipManager
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Управление ботами. Каждый бот работает в собственном потоке-супервизоре, который
 * вызывает bot_runner.run_bot (Python) и при необходимости перезапускает бота с
 * нарастающей паузой. Всё состояние - в атомарно обновляемых StateFlow.
 */
object BotManager {
    private const val STOP_TIMEOUT_SEC = 15.0
    private const val MAX_FAST_CRASHES = 8
    private const val START_BACKOFF_MS = 5_000L
    private const val MAX_BACKOFF_MS = 300_000L
    private const val HEALTHY_RUN_MS = 60_000L
    private const val MAX_TERMINAL_ITEMS = 400

    private const val EXIT_OK = 0
    private const val EXIT_DEPS = 3

    private val _bots = MutableStateFlow<List<BotProject>>(emptyList())
    val bots: StateFlow<List<BotProject>> = _bots.asStateFlow()

    private val _statuses = MutableStateFlow<Map<String, BotStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, BotStatus>> = _statuses.asStateFlow()

    private val _runtime = MutableStateFlow<Map<String, BotRuntimeInfo>>(emptyMap())
    val runtime: StateFlow<Map<String, BotRuntimeInfo>> = _runtime.asStateFlow()

    val logs: StateFlow<Map<String, List<String>>> get() = LogStore.logs

    private val _pythonReady = MutableStateFlow(false)
    val pythonReady: StateFlow<Boolean> = _pythonReady.asStateFlow()

    private val _pythonError = MutableStateFlow<String?>(null)
    val pythonError: StateFlow<String?> = _pythonError.asStateFlow()

    private val _terminal = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val terminal: StateFlow<Map<String, List<String>>> = _terminal.asStateFlow()

    private val _terminalCwd = MutableStateFlow<Map<String, String>>(emptyMap())
    val terminalCwd: StateFlow<Map<String, String>> = _terminalCwd.asStateFlow()

    private class Run(val id: String) {
        @Volatile var stopRequested = false
        val stopLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
    }

    private val runs = ConcurrentHashMap<String, Run>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "BotHost-Worker").apply { isDaemon = true }
    }
    private val pyLock = Any()
    private val saveLock = Any()

    @Volatile private var appContext: Context? = null
    @Volatile private var initialized = false

    // ------------------------------------------------------------------ init
    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val ctx = context.applicationContext
        appContext = ctx
        LogStore.init(ctx)
        loadBotsFromDisk()
        runCatching {
            botsRootDir().listFiles()?.filter { it.name.startsWith(".upd_") }?.forEach { it.deleteRecursively() }
        }
        initialized = true
    }

    /** Запускает интерпретатор Python в фоне (первый запуск Chaquopy занимает секунды). */
    fun warmUpPython() {
        if (_pythonReady.value) return
        executor.execute { ensurePython() }
    }

    fun ensurePython(): Boolean {
        synchronized(pyLock) {
            if (_pythonReady.value) return true
            val ctx = appContext ?: return false
            return try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(ctx))
                _pythonReady.value = true
                _pythonError.value = null
                true
            } catch (t: Throwable) {
                _pythonError.value = t.message ?: t.toString()
                false
            }
        }
    }

    private fun botsRootDir(): File {
        val ctx = appContext ?: throw IllegalStateException("BotManager не инициализирован")
        return File(ctx.filesDir, "bots").apply { mkdirs() }
    }

    private fun metadataFile(): File {
        val ctx = appContext ?: throw IllegalStateException("BotManager не инициализирован")
        return File(ctx.filesDir, "bots_meta.json")
    }

    // ------------------------------------------------------------------ persistence
    private fun loadBotsFromDisk() {
        val file = metadataFile()
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            val list = mutableListOf<BotProject>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val bot = BotProject(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    directoryPath = o.getString("directoryPath"),
                    entryFile = o.getString("entryFile"),
                    autoStartOnBoot = o.optBoolean("autoStartOnBoot", false),
                    autoRestartOnCrash = o.optBoolean("autoRestartOnCrash", true),
                    autoInstallDeps = o.optBoolean("autoInstallDeps", true),
                    wantRunning = o.optBoolean("wantRunning", false),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis())
                )
                if (File(bot.directoryPath).exists()) list.add(bot)
            }
            _bots.value = list
            _statuses.value = list.associate { it.id to BotStatus.STOPPED }
            list.forEach { LogStore.restore(it.id) }
        }
    }

    private fun saveBotsToDisk() {
        synchronized(saveLock) {
            runCatching {
                val arr = JSONArray()
                _bots.value.forEach { b ->
                    arr.put(JSONObject().apply {
                        put("id", b.id)
                        put("name", b.name)
                        put("directoryPath", b.directoryPath)
                        put("entryFile", b.entryFile)
                        put("autoStartOnBoot", b.autoStartOnBoot)
                        put("autoRestartOnCrash", b.autoRestartOnCrash)
                        put("autoInstallDeps", b.autoInstallDeps)
                        put("wantRunning", b.wantRunning)
                        put("createdAt", b.createdAt)
                    })
                }
                val target = metadataFile()
                val tmp = File(target.parentFile, target.name + ".tmp")
                tmp.writeText(arr.toString(2))
                if (!tmp.renameTo(target)) {
                    target.writeText(tmp.readText())
                    tmp.delete()
                }
            }
        }
    }

    private fun updateBot(botId: String, transform: (BotProject) -> BotProject) {
        _bots.update { list -> list.map { if (it.id == botId) transform(it) else it } }
        saveBotsToDisk()
    }

    fun findBot(botId: String): BotProject? = _bots.value.find { it.id == botId }

    private fun setStatus(botId: String, status: BotStatus) {
        _statuses.update { it + (botId to status) }
    }

    private fun log(botId: String, line: String) = LogStore.append(botId, line)

    // ------------------------------------------------------------------ import / export
    private fun register(id: String, name: String, dir: File, entry: String): BotProject {
        val bot = BotProject(id = id, name = name, directoryPath = dir.absolutePath, entryFile = entry)
        _bots.update { it + bot }
        _statuses.update { it + (id to BotStatus.STOPPED) }
        saveBotsToDisk()
        log(id, "Бот добавлен. Точка входа: $entry")
        return bot
    }

    /** Принимает .zip или одиночный .py. Вызывать не из главного потока. */
    fun importAuto(openStream: () -> InputStream?, displayName: String): Result<BotProject> {
        return when {
            displayName.endsWith(".py", ignoreCase = true) -> importPy(openStream, displayName)
            displayName.endsWith(".zip", ignoreCase = true) || ZipManager.looksLikeZip(openStream) ->
                importZip(openStream, displayName)
            else -> Result.failure(IllegalArgumentException("Нужен .zip архив с ботом или файл .py"))
        }
    }

    fun importZip(openStream: () -> InputStream?, displayName: String): Result<BotProject> {
        if (appContext == null) return Result.failure(IllegalStateException("Не инициализировано"))
        val id = UUID.randomUUID().toString().take(8)
        val name = displayName.removeSuffix(".zip").removeSuffix(".ZIP").ifBlank { "bot_$id" }
        val dir = File(botsRootDir(), id)
        return ZipManager.extractZip(openStream, dir).map { entry -> register(id, name, dir, entry) }
    }

    fun importPy(openStream: () -> InputStream?, displayName: String): Result<BotProject> {
        if (appContext == null) return Result.failure(IllegalStateException("Не инициализировано"))
        return runCatching {
            val id = UUID.randomUUID().toString().take(8)
            val dir = File(botsRootDir(), id).apply { mkdirs() }
            val safeName = File(displayName).name.ifBlank { "main.py" }
            try {
                val input = openStream() ?: throw IllegalStateException("Не удалось открыть файл")
                input.use { ins -> File(dir, safeName).outputStream().use { ins.copyTo(it) } }
            } catch (t: Throwable) {
                dir.deleteRecursively()
                throw t
            }
            register(id, safeName.removeSuffix(".py"), dir, safeName)
        }
    }

    /** Обновляет код бота из ZIP; .env и пользовательские данные (БД и т.п.) сохраняются. */
    fun updateFromZip(botId: String, openStream: () -> InputStream?): Result<String> = runCatching {
        val bot = findBot(botId) ?: throw IllegalStateException("Бот не найден")
        if (_statuses.value[botId]?.isAlive == true) throw IllegalStateException("Сначала остановите бота")
        val tmp = File(botsRootDir(), ".upd_$botId")
        val entry = ZipManager.extractZip(openStream, tmp).getOrThrow()
        val target = File(bot.directoryPath)
        try {
            tmp.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(tmp).path
                val dest = File(target, rel)
                if (rel == ".env" && dest.exists()) return@forEach
                dest.parentFile?.mkdirs()
                f.copyTo(dest, overwrite = true)
            }
        } finally {
            tmp.deleteRecursively()
        }
        if (!File(target, bot.entryFile).isFile) updateBot(botId) { it.copy(entryFile = entry) }
        log(botId, "Код обновлён из ZIP (.env и данные сохранены).")
        entry
    }

    fun exportZip(botId: String, out: OutputStream): Result<Unit> = runCatching {
        val bot = findBot(botId) ?: throw IllegalStateException("Бот не найден")
        ZipManager.zipDirectory(File(bot.directoryPath), out)
    }

    // ------------------------------------------------------------------ settings
    fun updateEntryFile(botId: String, newEntryFile: String) {
        updateBot(botId) { it.copy(entryFile = newEntryFile) }
        log(botId, "Точка входа изменена на: $newEntryFile")
    }

    fun renameBot(botId: String, newName: String) {
        val name = newName.trim()
        if (name.isNotEmpty()) updateBot(botId) { it.copy(name = name) }
    }

    fun setAutoStartOnBoot(botId: String, enabled: Boolean) = updateBot(botId) { it.copy(autoStartOnBoot = enabled) }
    fun setAutoRestartOnCrash(botId: String, enabled: Boolean) = updateBot(botId) { it.copy(autoRestartOnCrash = enabled) }
    fun setAutoInstallDeps(botId: String, enabled: Boolean) = updateBot(botId) { it.copy(autoInstallDeps = enabled) }

    // ------------------------------------------------------------------ start / stop
    /** После перезагрузки телефона: стартуют только боты с флагом «Автозапуск». */
    fun startAutoStartBots() {
        _bots.update { list -> list.map { it.copy(wantRunning = false) } }
        saveBotsToDisk()
        _bots.value.filter { it.autoStartOnBoot }.forEach { bot ->
            log(bot.id, "Автозапуск после старта системы…")
            startBot(bot.id)
        }
    }

    /** После убийства процесса системой / обновления приложения: поднимаем то, что работало. */
    fun restoreWantedBots() {
        _bots.value.filter { it.wantRunning }.forEach { bot ->
            log(bot.id, "Восстановление после перезапуска процесса…")
            startBot(bot.id)
        }
    }

    fun hasWantedBots(): Boolean = _bots.value.any { it.wantRunning }

    @Synchronized
    fun startBot(botId: String): Boolean {
        val bot = findBot(botId) ?: return false
        if (runs.containsKey(botId)) return false
        val entry = File(bot.directoryPath, bot.entryFile)
        if (!entry.isFile) {
            setStatus(botId, BotStatus.ERROR)
            log(botId, "Ошибка: файл ${bot.entryFile} не найден. Выберите точку входа в меню бота.")
            return false
        }
        val run = Run(botId)
        runs[botId] = run
        updateBot(botId) { it.copy(wantRunning = true) }
        _runtime.update { m -> m + (botId to (m[botId] ?: BotRuntimeInfo()).copy(startedAt = 0L, restarts = 0)) }
        setStatus(botId, BotStatus.RUNNING)
        Thread({ supervise(run) }, "BotThread-$botId").apply { isDaemon = true }.start()
        return true
    }

    private fun supervise(run: Run) {
        val id = run.id
        var backoff = START_BACKOFF_MS
        var fastCrashes = 0
        try {
            if (!ensurePython()) {
                log(id, "Python не запустился: ${_pythonError.value}")
                setStatus(id, BotStatus.ERROR)
                return
            }
            while (!run.stopRequested) {
                val bot = findBot(id) ?: break
                val startedAt = System.currentTimeMillis()
                val code = runPython(bot)
                if (run.stopRequested) break

                val ranMs = System.currentTimeMillis() - startedAt
                val reason = when (code) {
                    EXIT_OK -> "завершился штатно"
                    EXIT_DEPS -> "не установились зависимости"
                    else -> "упал"
                }
                _runtime.update { m ->
                    m + (id to (m[id] ?: BotRuntimeInfo()).copy(lastExit = reason, lastExitAt = System.currentTimeMillis()))
                }
                if (code == EXIT_OK || !bot.autoRestartOnCrash) {
                    setStatus(id, if (code == EXIT_OK) BotStatus.STOPPED else BotStatus.ERROR)
                    updateBot(id) { it.copy(wantRunning = false) }
                    log(id, "Процесс бота завершён ($reason).")
                    break
                }
                if (ranMs > HEALTHY_RUN_MS) {
                    backoff = START_BACKOFF_MS
                    fastCrashes = 0
                } else {
                    fastCrashes++
                }
                if (fastCrashes >= MAX_FAST_CRASHES) {
                    log(id, "Слишком частые падения ($MAX_FAST_CRASHES подряд) - автоперезапуск отключён. Исправьте ошибку и запустите бота вручную.")
                    setStatus(id, BotStatus.ERROR)
                    updateBot(id) { it.copy(wantRunning = false) }
                    break
                }
                setStatus(id, BotStatus.RESTARTING)
                _runtime.update { m -> m + (id to (m[id] ?: BotRuntimeInfo()).let { it.copy(restarts = it.restarts + 1) }) }
                log(id, "Перезапуск через ${backoff / 1000} с (автовосстановление)…")
                if (run.stopLatch.await(backoff, TimeUnit.MILLISECONDS)) break
                backoff = minOf(backoff * 2, MAX_BACKOFF_MS)
            }
        } catch (t: Throwable) {
            log(id, "Внутренняя ошибка супервизора: ${t.message}")
            setStatus(id, BotStatus.ERROR)
        } finally {
            runs.remove(id, run)
            if (run.stopRequested) setStatus(id, BotStatus.STOPPED)
            run.doneLatch.countDown()
        }
    }

    private fun runPython(bot: BotProject): Int {
        val needsInstall = bot.autoInstallDeps && File(bot.directoryPath, "requirements.txt").isFile
        setStatus(bot.id, if (needsInstall) BotStatus.INSTALLING else BotStatus.RUNNING)
        return try {
            val runner = Python.getInstance().getModule("bot_runner")
            runner.callAttr(
                "run_bot", bot.id, bot.directoryPath, bot.entryFile, LogBridge(bot.id), bot.autoInstallDeps
            ).toInt()
        } catch (t: Throwable) {
            log(bot.id, "Ошибка выполнения: ${t.message}")
            1
        }
    }

    fun stopBot(botId: String) {
        if (findBot(botId) != null) updateBot(botId) { it.copy(wantRunning = false) }
        val run = runs[botId]
        if (run == null) {
            if (_statuses.value[botId] != BotStatus.STOPPED) setStatus(botId, BotStatus.STOPPED)
            return
        }
        if (run.stopRequested) return
        run.stopRequested = true
        run.stopLatch.countDown()
        setStatus(botId, BotStatus.STOPPING)
        log(botId, "Остановка…")
        executor.execute {
            var stopped = false
            for (attempt in 1..5) {
                val ok = try {
                    Python.getInstance().getModule("bot_runner")
                        .callAttr("stop_bot", botId, STOP_TIMEOUT_SEC).toBoolean()
                } catch (t: Throwable) {
                    false
                }
                // бот мог только что стартовать в Python уже после запроса - даём шанс и проверяем
                if (run.doneLatch.await(if (ok) 2L else 1L, TimeUnit.SECONDS)) {
                    stopped = true
                    break
                }
                if (!ok && attempt >= 2) break
            }
            if (stopped) log(botId, "Бот остановлен.")
            else log(botId, "Бот не завершился за ${STOP_TIMEOUT_SEC.toInt()} с (заблокирован во внешнем вызове?). Остановка завершится, как только он вернёт управление; либо используйте «Принудительно».")
        }
    }

    fun stopAll() {
        _statuses.value.filter { it.value.isAlive }.keys.forEach { stopBot(it) }
    }

    fun restartBot(botId: String) {
        val run = runs[botId]
        executor.execute {
            if (run != null) {
                stopBot(botId)
                if (!run.doneLatch.await(40L, TimeUnit.SECONDS)) {
                    log(botId, "Перезапуск отменён: бот не остановился.")
                    return@execute
                }
            }
            startBot(botId)
        }
    }

    fun deleteBot(botId: String) {
        val run = runs[botId]
        executor.execute {
            if (run != null) {
                stopBot(botId)
                if (!run.doneLatch.await(40L, TimeUnit.SECONDS)) {
                    log(botId, "Удаление отменено: бот не остановился.")
                    return@execute
                }
            }
            findBot(botId)?.let { File(it.directoryPath).deleteRecursively() }
            _bots.update { list -> list.filterNot { it.id == botId } }
            _statuses.update { it - botId }
            _runtime.update { it - botId }
            LogStore.remove(botId)
            saveBotsToDisk()
        }
    }

    fun clearLogs(botId: String) = LogStore.clear(botId)

    fun appendLog(botId: String, line: String) = LogStore.append(botId, line)

    fun hasRunningBots(): Boolean = _statuses.value.values.any { it.isAlive }

    fun runningCount(): Int = _statuses.value.values.count { it == BotStatus.RUNNING || it == BotStatus.INSTALLING || it == BotStatus.RESTARTING }

    fun runningNames(): List<String> {
        val st = _statuses.value
        return _bots.value.filter { st[it.id]?.isAlive == true }.map { it.name }
    }

    // ------------------------------------------------------------------ terminal
    fun promptFor(botName: String?, cwd: String): String = "${botName ?: "host"}:/$cwd$"

    private fun terminalKey(botId: String?) = botId ?: "_global"

    private fun appendTerminal(key: String, text: String) {
        _terminal.update { m -> m + (key to (m[key].orEmpty() + text).takeLast(MAX_TERMINAL_ITEMS)) }
    }

    fun clearTerminal(botId: String?) {
        _terminal.update { it + (terminalKey(botId) to emptyList()) }
    }

    /** Блокирующий вызов - запускать не из главного потока. */
    fun runTerminalCommand(botId: String?, command: String): String {
        val cmd = command.trim()
        if (cmd.isEmpty()) return ""
        val key = terminalKey(botId)
        if (cmd == "clear" || cmd == "cls") {
            clearTerminal(botId)
            return ""
        }
        val bot = botId?.let { findBot(it) }
        val root = bot?.directoryPath ?: botsRootDir().absolutePath
        val cwd = _terminalCwd.value[key].orEmpty()
        appendTerminal(key, "\u0001${promptFor(bot?.name, cwd)} $cmd")

        var output = ""
        var newCwd = cwd
        if (!ensurePython()) {
            output = "Python не запущен: ${_pythonError.value}"
        } else {
            try {
                val raw = Python.getInstance().getModule("bot_runner")
                    .callAttr("run_terminal_command", root, cwd, cmd, bot != null).toString()
                val json = JSONObject(raw)
                output = json.optString("out")
                newCwd = json.optString("cwd", cwd)
            } catch (t: Throwable) {
                output = "Ошибка: ${t.message}"
            }
        }
        _terminalCwd.update { it + (key to newCwd) }
        if (output.isNotEmpty()) appendTerminal(key, output)
        return output
    }

    fun terminalCwdFor(botId: String?): String = _terminalCwd.value[terminalKey(botId)].orEmpty()

    // ------------------------------------------------------------------ python -> kotlin
    /** Вызывается из Python (bot_runner): строки лога и смена фазы. */
    class LogBridge(private val botId: String) {
        @Suppress("unused")
        fun onLog(message: String) {
            message.lines().filter { it.isNotBlank() }.forEach { LogStore.append(botId, it) }
        }

        @Suppress("unused")
        fun onPhase(phase: String) {
            if (_statuses.value[botId] == BotStatus.STOPPING) return
            when (phase) {
                "install" -> _statuses.update { it + (botId to BotStatus.INSTALLING) }
                "run" -> {
                    _statuses.update { it + (botId to BotStatus.RUNNING) }
                    _runtime.update { m -> m + (botId to (m[botId] ?: BotRuntimeInfo()).copy(startedAt = System.currentTimeMillis())) }
                }
            }
        }
    }
}
