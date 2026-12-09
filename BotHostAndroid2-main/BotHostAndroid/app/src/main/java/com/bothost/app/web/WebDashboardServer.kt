package com.bothost.app.web

import android.content.Context
import com.bothost.app.model.BotStatus
import com.bothost.app.runtime.BotManager
import com.bothost.app.runtime.LogStore
import com.bothost.app.service.BotHostService
import com.bothost.app.util.HostPrefs
import com.bothost.app.util.NetworkUtils
import com.bothost.app.util.ZipManager
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Веб-панель для ПК. Безопасность:
 *  - вход по PIN (6 цифр, показывается в приложении), сессия в HttpOnly+SameSite=Strict cookie;
 *  - блокировка на 5 минут после 5 неверных попыток с одного IP;
 *  - все изменяющие запросы требуют заголовок X-BotHost (кросс-сайтовый запрос его не поставит);
 *  - пути к файлам проверяются на выход за пределы папки бота.
 * Канал - обычный HTTP по локальной сети: PIN передаётся открытым текстом, используйте только в доверенной Wi-Fi.
 */
class WebDashboardServer(
    private val context: Context,
    port: Int = 8080
) : NanoHTTPD(port) {

    private class SessionInfo(val expiresAt: Long, val pinVersion: Int)
    private class Fail(var count: Int, var lockedUntil: Long)

    private val sessions = ConcurrentHashMap<String, SessionInfo>()
    private val fails = ConcurrentHashMap<String, Fail>()
    private val random = SecureRandom()

    private fun status(code: Int, text: String): Response.IStatus = object : Response.IStatus {
        override fun getDescription() = "$code $text"
        override fun getRequestStatus() = code
    }

    private val tooMany = status(429, "Too Many Requests")
    private val tooLarge = status(413, "Payload Too Large")
    private val unsupported = status(415, "Unsupported Media Type")

    override fun serve(session: IHTTPSession): Response {
        val response = try {
            route(session)
        } catch (e: SecurityException) {
            json(Response.Status.FORBIDDEN, JSONObject().put("error", e.message ?: "Forbidden"))
        } catch (e: JSONException) {
            json(Response.Status.BAD_REQUEST, JSONObject().put("error", "Некорректный JSON"))
        } catch (e: Exception) {
            json(Response.Status.INTERNAL_ERROR, JSONObject().put("error", e.message ?: "Server error"))
        }
        response.addHeader("X-Content-Type-Options", "nosniff")
        response.addHeader("X-Frame-Options", "DENY")
        response.addHeader("Referrer-Policy", "no-referrer")
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    private fun route(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method

        if (uri == "/" || uri == "/index.html") {
            val html = context.assets.open("web/index.html").bufferedReader().use { it.readText() }
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).also {
                it.addHeader("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; connect-src 'self'; img-src 'self' data:")
            }
        }
        if (!uri.startsWith("/api/")) return json(Response.Status.NOT_FOUND, JSONObject().put("error", "Not Found"))

        if (method != Method.GET && session.headers["x-bothost"] != "1") {
            throw SecurityException("Отсутствует заголовок X-BotHost")
        }
        if (uri == "/api/auth" && method == Method.GET) {
            return json(Response.Status.OK, JSONObject()
                .put("authRequired", authRequired())
                .put("authenticated", isAuthorized(session)))
        }
        if (uri == "/api/login" && method == Method.POST) return handleLogin(session)
        if (!isAuthorized(session)) return json(Response.Status.UNAUTHORIZED, JSONObject().put("error", "unauthorized"))

        return when {
            uri == "/api/logout" && method == Method.POST -> handleLogout(session)
            uri == "/api/info" && method == Method.GET -> handleInfo()
            uri == "/api/status" && method == Method.GET -> handleStatus()
            uri == "/api/logs" && method == Method.GET -> handleLogs(session)
            uri == "/api/logs/clear" && method == Method.POST -> {
                BotManager.clearLogs(requireBotId(readBodyJson(session)))
                ok()
            }
            uri == "/api/bot/start" && method == Method.POST -> handleBotAction(session, "start")
            uri == "/api/bot/stop" && method == Method.POST -> handleBotAction(session, "stop")
            uri == "/api/bot/restart" && method == Method.POST -> handleBotAction(session, "restart")
            uri == "/api/bot/settings" && method == Method.POST -> handleSettings(session)
            uri == "/api/files" && method == Method.GET -> handleListFiles(session)
            uri == "/api/file" && method == Method.GET -> handleReadFile(session)
            uri == "/api/file" && method == Method.POST -> handleWriteFile(session)
            uri == "/api/file/delete" && method == Method.POST -> handleDelete(session)
            uri == "/api/file/mkdir" && method == Method.POST -> handleMkdir(session)
            uri == "/api/file/rename" && method == Method.POST -> handleRename(session)
            uri == "/api/terminal" && method == Method.POST -> handleTerminal(session)
            uri == "/api/upload" && method == Method.POST -> handleUpload(session)
            uri == "/api/export" && method == Method.GET -> handleExport(session)
            else -> json(Response.Status.NOT_FOUND, JSONObject().put("error", "Not Found"))
        }
    }

    // ------------------------------------------------------------------ auth
    private fun authRequired() = HostPrefs.isWebAuthEnabled(context)

    private fun sessionToken(session: IHTTPSession): String? {
        val cookie = session.headers["cookie"] ?: return null
        return cookie.split(";").map { it.trim() }
            .firstOrNull { it.startsWith("bh_session=") }?.substringAfter("=")?.takeIf { it.isNotEmpty() }
    }

    private fun isAuthorized(session: IHTTPSession): Boolean {
        if (!authRequired()) return true
        val token = sessionToken(session) ?: return false
        val info = sessions[token] ?: return false
        val now = System.currentTimeMillis()
        if (now > info.expiresAt || info.pinVersion != HostPrefs.getPinVersion(context)) {
            sessions.remove(token)
            return false
        }
        sessions[token] = SessionInfo(now + SESSION_MS, info.pinVersion)
        return true
    }

    private fun handleLogin(session: IHTTPSession): Response {
        val ip = session.remoteIpAddress ?: "?"
        val fail = fails.getOrPut(ip) { Fail(0, 0L) }
        val now = System.currentTimeMillis()
        if (now < fail.lockedUntil) {
            val left = (fail.lockedUntil - now) / 1000
            return json(tooMany, JSONObject().put("error", "Слишком много попыток. Повторите через $left с"))
        }
        val pin = readBodyJson(session).optString("pin")
        val real = HostPrefs.getWebPin(context)
        if (!MessageDigest.isEqual(pin.toByteArray(), real.toByteArray())) {
            fail.count++
            if (fail.count >= MAX_FAILS) {
                fail.count = 0
                fail.lockedUntil = now + LOCK_MS
            }
            return json(Response.Status.UNAUTHORIZED, JSONObject().put("error", "Неверный PIN"))
        }
        fail.count = 0
        sessions.entries.removeIf { it.value.expiresAt < now }
        val bytes = ByteArray(24).also { random.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        sessions[token] = SessionInfo(now + SESSION_MS, HostPrefs.getPinVersion(context))
        return json(Response.Status.OK, JSONObject().put("ok", true)).also {
            it.addHeader("Set-Cookie", "bh_session=$token; Path=/; HttpOnly; SameSite=Strict; Max-Age=${SESSION_MS / 1000}")
        }
    }

    private fun handleLogout(session: IHTTPSession): Response {
        sessionToken(session)?.let { sessions.remove(it) }
        return json(Response.Status.OK, JSONObject().put("ok", true)).also {
            it.addHeader("Set-Cookie", "bh_session=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0")
        }
    }

    // ------------------------------------------------------------------ info / status / logs
    private fun handleInfo(): Response {
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "?"
        val ips = JSONArray(NetworkUtils.getLocalAddresses().map { it.ip })
        return json(Response.Status.OK, JSONObject()
            .put("version", version)
            .put("pythonReady", BotManager.pythonReady.value)
            .put("authEnabled", authRequired())
            .put("addresses", ips)
            .put("running", BotManager.runningCount())
            .put("bots", BotManager.bots.value.size))
    }

    private fun handleStatus(): Response {
        val arr = JSONArray()
        val statuses = BotManager.statuses.value
        val runtime = BotManager.runtime.value
        BotManager.bots.value.forEach { bot ->
            val rt = runtime[bot.id]
            arr.put(JSONObject().apply {
                put("id", bot.id)
                put("name", bot.name)
                put("entryFile", bot.entryFile)
                put("status", (statuses[bot.id] ?: BotStatus.STOPPED).name)
                put("autoStart", bot.autoStartOnBoot)
                put("autoRestart", bot.autoRestartOnCrash)
                put("autoDeps", bot.autoInstallDeps)
                put("startedAt", rt?.startedAt ?: 0L)
                put("restarts", rt?.restarts ?: 0)
                put("lastExit", rt?.lastExit ?: "")
            })
        }
        return json(Response.Status.OK, JSONObject().put("bots", arr).put("now", System.currentTimeMillis()))
    }

    private fun handleLogs(session: IHTTPSession): Response {
        val botId = session.parms["botId"] ?: return badRequest("Missing botId")
        val tail = session.parms["tail"]?.toIntOrNull()?.coerceIn(1, 1000) ?: 500
        val lines = LogStore.lines(botId).takeLast(tail)
        return json(Response.Status.OK, JSONObject().put("logs", JSONArray(lines)))
    }

    // ------------------------------------------------------------------ bots
    private fun requireBotId(body: JSONObject): String {
        val id = body.optString("botId")
        if (id.isBlank() || BotManager.findBot(id) == null) throw IllegalArgumentException("Бот не найден")
        return id
    }

    private fun botDir(botId: String): File =
        File(BotManager.findBot(botId)?.directoryPath ?: throw IllegalArgumentException("Бот не найден"))

    private fun handleBotAction(session: IHTTPSession, action: String): Response {
        val id = requireBotId(readBodyJson(session))
        when (action) {
            "start" -> {
                BotHostService.startHost(context)
                BotManager.startBot(id)
            }
            "stop" -> BotManager.stopBot(id)
            "restart" -> {
                BotHostService.startHost(context)
                BotManager.restartBot(id)
            }
        }
        return ok()
    }

    private fun handleSettings(session: IHTTPSession): Response {
        val body = readBodyJson(session)
        val id = requireBotId(body)
        if (body.has("autoStart")) BotManager.setAutoStartOnBoot(id, body.getBoolean("autoStart"))
        if (body.has("autoRestart")) BotManager.setAutoRestartOnCrash(id, body.getBoolean("autoRestart"))
        if (body.has("autoDeps")) BotManager.setAutoInstallDeps(id, body.getBoolean("autoDeps"))
        if (body.has("entryFile")) {
            val entry = body.getString("entryFile")
            ZipManager.resolveSafeFile(botDir(id), entry)
            BotManager.updateEntryFile(id, entry)
        }
        if (body.has("name")) BotManager.renameBot(id, body.getString("name"))
        return ok()
    }

    // ------------------------------------------------------------------ files
    private fun handleListFiles(session: IHTTPSession): Response {
        val id = session.parms["botId"]?.takeIf { BotManager.findBot(it) != null } ?: return badRequest("Бот не найден")
        val arr = JSONArray()
        ZipManager.listBotFiles(botDir(id)).forEach { f ->
            arr.put(JSONObject().put("path", f.relativePath).put("isDirectory", f.isDirectory).put("size", f.sizeBytes))
        }
        return json(Response.Status.OK, JSONObject().put("files", arr))
    }

    private fun handleReadFile(session: IHTTPSession): Response {
        val id = session.parms["botId"]?.takeIf { BotManager.findBot(it) != null } ?: return badRequest("Бот не найден")
        val file = ZipManager.resolveSafeFile(botDir(id), session.parms["path"] ?: "")
        if (!file.isFile) return json(Response.Status.NOT_FOUND, JSONObject().put("error", "Файл не найден"))
        if (file.length() > MAX_TEXT_BYTES) return json(tooLarge, JSONObject().put("error", "Файл больше 2 МБ"))
        if (ZipManager.looksBinary(file)) return json(unsupported, JSONObject().put("error", "Бинарный файл нельзя редактировать"))
        return json(Response.Status.OK, JSONObject().put("content", file.readText()))
    }

    private fun handleWriteFile(session: IHTTPSession): Response {
        val body = readBodyJson(session)
        val id = requireBotId(body)
        val path = body.optString("path")
        if (path.isBlank()) return badRequest("Не указан путь")
        val content = body.optString("content", "")
        if (content.length > MAX_WRITE_CHARS) return json(tooLarge, JSONObject().put("error", "Слишком большой файл"))
        val file = ZipManager.resolveSafeFile(botDir(id), path)
        if (file.isDirectory) return badRequest("Это папка")
        file.parentFile?.mkdirs()
        file.writeText(content)
        BotManager.appendLog(id, "Файл $path сохранён через веб-панель")
        return ok()
    }

    private fun handleDelete(session: IHTTPSession): Response {
        val body = readBodyJson(session)
        val id = requireBotId(body)
        val path = body.optString("path")
        val dir = botDir(id)
        val file = ZipManager.resolveSafeFile(dir, path)
        if (path.isBlank() || file.canonicalPath == dir.canonicalPath) return badRequest("Нельзя удалить корень")
        if (!file.exists()) return json(Response.Status.NOT_FOUND, JSONObject().put("error", "Не найдено"))
        file.deleteRecursively()
        BotManager.appendLog(id, "Удалено через веб-панель: $path")
        return ok()
    }

    private fun handleMkdir(session: IHTTPSession): Response {
        val body = readBodyJson(session)
        val id = requireBotId(body)
        ZipManager.resolveSafeFile(botDir(id), body.optString("path").ifBlank { return badRequest("Не указан путь") }).mkdirs()
        return ok()
    }

    private fun handleRename(session: IHTTPSession): Response {
        val body = readBodyJson(session)
        val id = requireBotId(body)
        val dir = botDir(id)
        val from = ZipManager.resolveSafeFile(dir, body.optString("from"))
        val to = ZipManager.resolveSafeFile(dir, body.optString("to").ifBlank { return badRequest("Не указано новое имя") })
        if (!from.exists()) return json(Response.Status.NOT_FOUND, JSONObject().put("error", "Не найдено"))
        if (to.exists()) return badRequest("Такой файл уже есть")
        to.parentFile?.mkdirs()
        if (!from.renameTo(to)) return badRequest("Не удалось переименовать")
        return ok()
    }

    // ------------------------------------------------------------------ terminal
    private fun handleTerminal(session: IHTTPSession): Response {
        val body = readBodyJson(session)
        val botId = body.optString("botId").ifBlank { null }?.takeIf { BotManager.findBot(it) != null }
        val output = BotManager.runTerminalCommand(botId, body.optString("command"))
        val cwd = BotManager.terminalCwdFor(botId)
        val name = botId?.let { BotManager.findBot(it)?.name }
        return json(Response.Status.OK, JSONObject()
            .put("output", output)
            .put("cwd", cwd)
            .put("prompt", BotManager.promptFor(name, cwd)))
    }

    // ------------------------------------------------------------------ upload / export
    private fun handleUpload(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val tmpPath = files["file"] ?: return badRequest("Файл не получен (поле file)")
        val name = session.parms["file"] ?: "bot.zip"
        val botId = session.parms["botId"]?.takeIf { it.isNotBlank() }
        val tmp = File(tmpPath)
        return try {
            if (botId != null) {
                BotManager.updateFromZip(botId) { FileInputStream(tmp) }.fold(
                    onSuccess = { json(Response.Status.OK, JSONObject().put("ok", true).put("entry", it)) },
                    onFailure = { badRequest(it.message ?: "Ошибка обновления") }
                )
            } else {
                BotManager.importAuto({ FileInputStream(tmp) }, name).fold(
                    onSuccess = { json(Response.Status.OK, JSONObject().put("ok", true).put("id", it.id).put("name", it.name)) },
                    onFailure = { badRequest(it.message ?: "Ошибка импорта") }
                )
            }
        } finally {
            tmp.delete()
        }
    }

    private fun handleExport(session: IHTTPSession): Response {
        val id = session.parms["botId"]?.takeIf { BotManager.findBot(it) != null } ?: return badRequest("Бот не найден")
        val bot = BotManager.findBot(id)!!
        val tmp = File.createTempFile("export_", ".zip", context.cacheDir)
        tmp.outputStream().use { out -> BotManager.exportZip(id, out).getOrThrow() }
        val stream = object : FileInputStream(tmp) {
            override fun close() {
                super.close()
                tmp.delete()
            }
        }
        val safe = bot.name.replace(Regex("[^\\w.-]+"), "_").ifBlank { "bot" }
        return newFixedLengthResponse(Response.Status.OK, "application/zip", stream, tmp.length()).also {
            it.addHeader("Content-Disposition", "attachment; filename=\"$safe.zip\"")
        }
    }

    // ------------------------------------------------------------------ helpers
    private fun readBodyJson(session: IHTTPSession): JSONObject {
        val files = HashMap<String, String>()
        session.parseBody(files)
        return JSONObject(files["postData"] ?: "{}")
    }

    private fun ok() = json(Response.Status.OK, JSONObject().put("ok", true))

    private fun badRequest(message: String) = json(Response.Status.BAD_REQUEST, JSONObject().put("error", message))

    private fun json(status: Response.IStatus, json: JSONObject): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", json.toString())

    companion object {
        private const val SESSION_MS = 12L * 60 * 60 * 1000
        private const val MAX_FAILS = 5
        private const val LOCK_MS = 5L * 60 * 1000
        private const val MAX_TEXT_BYTES = 2L * 1024 * 1024
        private const val MAX_WRITE_CHARS = 5 * 1024 * 1024
    }
}
