package com.bothost.app.runtime

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Логи ботов: кольцевой буфер в памяти + файл на диске (переживает перезапуск приложения).
 * Все операции потокобезопасны: раньше общий SimpleDateFormat и read-modify-write StateFlow
 * из разных потоков приводили к потере строк и искажённым меткам времени.
 */
object LogStore {
    private const val MAX_LINES = 1000
    private const val RESTORE_LINES = 300
    private const val MAX_FILE_BYTES = 512 * 1024L

    private val _logs = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val logs: StateFlow<Map<String, List<String>>> = _logs.asStateFlow()

    private var dir: File? = null
    private val writes = AtomicInteger(0)
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BotHost-LogWriter").apply { isDaemon = true }
    }
    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    }

    @Synchronized
    fun init(context: Context) {
        if (dir != null) return
        dir = File(context.applicationContext.filesDir, "logs").apply { mkdirs() }
    }

    private fun file(botId: String): File? = dir?.let { File(it, "$botId.log") }

    /** Подгружает хвост лога с диска (при старте приложения). */
    fun restore(botId: String) {
        val f = file(botId) ?: return
        if (!f.exists() || _logs.value.containsKey(botId)) return
        val lines = runCatching { f.readLines().takeLast(RESTORE_LINES) }.getOrDefault(emptyList())
        if (lines.isNotEmpty()) _logs.update { it + (botId to lines) }
    }

    fun append(botId: String, line: String) {
        val formatted = "[${timeFmt.get()!!.format(Date())}] $line"
        _logs.update { map ->
            val cur = map[botId].orEmpty()
            val next = if (cur.size >= MAX_LINES) cur.drop(cur.size - MAX_LINES + 1) + formatted else cur + formatted
            map + (botId to next)
        }
        val f = file(botId) ?: return
        writer.execute {
            runCatching {
                f.appendText(formatted + "\n")
                if (writes.incrementAndGet() % 200 == 0 && f.length() > MAX_FILE_BYTES) {
                    val tail = f.readLines().takeLast(MAX_LINES / 2)
                    f.writeText(tail.joinToString("\n") + "\n")
                }
            }
        }
    }

    fun lines(botId: String): List<String> = _logs.value[botId].orEmpty()

    fun clear(botId: String) {
        _logs.update { it + (botId to emptyList()) }
        file(botId)?.let { f -> writer.execute { runCatching { f.writeText("") } } }
    }

    fun remove(botId: String) {
        _logs.update { it - botId }
        file(botId)?.let { f -> writer.execute { runCatching { f.delete() } } }
    }

    fun exportText(botId: String, maxChars: Int = 200_000): String {
        val text = lines(botId).joinToString("\n")
        return if (text.length > maxChars) text.takeLast(maxChars) else text
    }
}
