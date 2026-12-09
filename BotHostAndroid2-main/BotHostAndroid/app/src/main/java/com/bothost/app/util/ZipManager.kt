package com.bothost.app.util

import com.bothost.app.model.BotFileEntry
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object ZipManager {

    const val MAX_ENTRIES = 20_000
    const val MAX_TOTAL_BYTES = 400L * 1024 * 1024
    const val MAX_EDIT_BYTES = 300L * 1024

    private val ENTRY_CANDIDATES = listOf("main.py", "bot.py", "app.py", "run.py", "start.py", "__main__.py")
    private val SKIP_DIRS = setOf("__pycache__", ".pylibs", ".git", "venv", ".venv", "env", "site-packages", "node_modules", "tests", "test")

    private class RetryWithCp866 : Exception()

    /**
     * Распаковывает архив в targetDir. При любой ошибке targetDir удаляется.
     * Защита: zip-slip, лимит числа файлов и суммарного размера (zip-бомба), мусор macOS.
     * Имена в кодировке CP866 (архивы из старых Windows) определяются автоматически.
     */
    fun extractZip(openStream: () -> InputStream?, targetDir: File): Result<String> {
        return runCatching {
            try {
                extractOnce(openStream, targetDir, Charsets.UTF_8)
            } catch (e: RetryWithCp866) {
                extractOnce(openStream, targetDir, Charset.forName("Cp866"))
            }
            flattenSingleRoot(targetDir)
            detectEntryFile(targetDir)
        }.onFailure { targetDir.deleteRecursively() }
    }

    private fun extractOnce(openStream: () -> InputStream?, targetDir: File, charset: Charset) {
        targetDir.deleteRecursively()
        targetDir.mkdirs()
        val canonicalTarget = targetDir.canonicalPath
        val input = openStream() ?: throw IllegalStateException("Не удалось открыть выбранный файл")
        var entries = 0
        var total = 0L
        val buffer = ByteArray(16 * 1024)
        input.use { raw ->
            ZipInputStream(raw.buffered(), charset).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                if (entry == null) throw IllegalStateException("Это не ZIP-архив или он пустой")
                while (entry != null) {
                    val name = entry.name.replace('\\', '/')
                    if (charset == Charsets.UTF_8 && name.contains('\uFFFD')) throw RetryWithCp866()
                    val skip = name.startsWith("__MACOSX/") || name.endsWith(".DS_Store") || name.isBlank()
                    if (!skip) {
                        if (++entries > MAX_ENTRIES) throw IllegalStateException("В архиве слишком много файлов (>$MAX_ENTRIES)")
                        val outFile = File(targetDir, name)
                        val canonicalOut = outFile.canonicalPath
                        if (canonicalOut != canonicalTarget && !canonicalOut.startsWith(canonicalTarget + File.separator)) {
                            throw SecurityException("Небезопасный путь в архиве: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val n = zis.read(buffer)
                                    if (n < 0) break
                                    total += n
                                    if (total > MAX_TOTAL_BYTES) {
                                        throw IllegalStateException("Архив слишком большой после распаковки (>${MAX_TOTAL_BYTES / 1024 / 1024} МБ)")
                                    }
                                    fos.write(buffer, 0, n)
                                }
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
        if (entries == 0) throw IllegalStateException("В архиве нет файлов")
    }

    /** Если всё содержимое лежит в одной папке - поднимает его на уровень выше (без потерь при совпадении имён). */
    fun flattenSingleRoot(dir: File) {
        val children = dir.listFiles()?.filter { it.name != "__MACOSX" } ?: return
        if (children.size != 1 || !children[0].isDirectory) return
        val sub = children[0]
        val tmp = File(dir, ".bh_flatten_${System.nanoTime()}")
        if (!sub.renameTo(tmp)) return
        tmp.listFiles()?.forEach { f ->
            if (!f.renameTo(File(dir, f.name))) {
                f.copyRecursively(File(dir, f.name), overwrite = true)
            }
        }
        tmp.deleteRecursively()
        File(dir, "__MACOSX").deleteRecursively()
    }

    private fun relPath(dir: File, f: File) = f.relativeTo(dir).path.replace('\\', '/')

    private fun pyFiles(dir: File): List<File> =
        dir.walkTopDown()
            .onEnter { it == dir || it.name !in SKIP_DIRS }
            .filter { it.isFile && it.extension.equals("py", ignoreCase = true) }
            .toList()

    /** Выбирает файл запуска: типовые имена, иначе оценка содержимого (polling, __main__, aiogram...). */
    fun detectEntryFile(dir: File): String {
        for (name in ENTRY_CANDIDATES) if (File(dir, name).isFile) return name
        val files = pyFiles(dir)
        if (files.isEmpty()) return "main.py"
        val best = files.maxByOrNull { f ->
            val depth = relPath(dir, f).count { it == '/' }
            var score = -depth * 3
            if (f.length() < 512 * 1024) {
                val text = runCatching { f.readText() }.getOrDefault("")
                if (text.contains("__main__")) score += 3
                if (Regex("(infinity_polling|run_polling|start_polling|\\.polling\\(|run_forever|asyncio\\.run)").containsMatchIn(text)) score += 4
                if (Regex("(aiogram|telebot|telegram)").containsMatchIn(text)) score += 1
            }
            score
        }
        return best?.let { relPath(dir, it) } ?: "main.py"
    }

    fun listPythonFiles(dir: File): List<String> {
        if (!dir.exists()) return emptyList()
        return pyFiles(dir).map { relPath(dir, it) }.sorted()
    }

    /** Все файлы бота рекурсивно (для веб-панели), без служебных папок. */
    fun listBotFiles(dir: File): List<BotFileEntry> {
        if (!dir.exists()) return emptyList()
        return dir.walkTopDown()
            .onEnter { it == dir || (it.name != "__pycache__" && it.name != ".pylibs") }
            .filter { it != dir }
            .map { file ->
                BotFileEntry(relPath(dir, file), file.isDirectory, if (file.isFile) file.length() else 0L)
            }
            .sortedWith(compareBy<BotFileEntry> { !it.isDirectory }.thenBy { it.relativePath.lowercase() })
            .toList()
    }

    /** Содержимое одной папки (для файлового менеджера на телефоне). */
    fun listDir(botDir: File, relativeDir: String): List<BotFileEntry> {
        val dir = resolveSafeFile(botDir, relativeDir)
        val children = dir.listFiles() ?: return emptyList()
        return children
            .filter { it.name != "__pycache__" && it.name != ".pylibs" }
            .map { BotFileEntry(relPath(botDir, it), it.isDirectory, if (it.isFile) it.length() else 0L) }
            .sortedWith(compareBy<BotFileEntry> { !it.isDirectory }.thenBy { it.relativePath.lowercase() })
    }

    fun resolveSafeFile(botDir: File, relativePath: String): File {
        val target = File(botDir, relativePath)
        val base = botDir.canonicalPath
        val canonical = target.canonicalPath
        if (canonical != base && !canonical.startsWith(base + File.separator)) {
            throw SecurityException("Доступ за пределы папки бота запрещён")
        }
        return target
    }

    fun looksBinary(file: File): Boolean {
        file.inputStream().use { ins ->
            val buf = ByteArray(4096)
            val n = ins.read(buf)
            for (i in 0 until maxOf(n, 0)) if (buf[i] == 0.toByte()) return true
        }
        return false
    }

    /** Архивирует папку бота (без .pylibs/__pycache__ - они восстанавливаются автоматически). */
    fun zipDirectory(dir: File, out: OutputStream) {
        ZipOutputStream(out.buffered()).use { zos ->
            dir.walkTopDown()
                .onEnter { it == dir || (it.name != "__pycache__" && it.name != ".pylibs") }
                .filter { it != dir }
                .forEach { f ->
                    val name = relPath(dir, f) + if (f.isDirectory) "/" else ""
                    zos.putNextEntry(ZipEntry(name))
                    if (f.isFile) f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
        }
    }

    /** Проверка по сигнатуре PK\u0003\u0004. */
    fun looksLikeZip(openStream: () -> InputStream?): Boolean {
        val head = openStream()?.use { s ->
            val b = ByteArray(4)
            if (s.read(b) == 4) b else null
        } ?: return false
        return head[0] == 0x50.toByte() && head[1] == 0x4B.toByte()
    }
}
