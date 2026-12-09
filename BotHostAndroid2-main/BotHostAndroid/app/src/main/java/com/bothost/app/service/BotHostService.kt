package com.bothost.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.bothost.app.MainActivity
import com.bothost.app.R
import com.bothost.app.runtime.BotManager
import com.bothost.app.util.HostPrefs
import com.bothost.app.util.NetworkUtils
import com.bothost.app.web.WebDashboardServer
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Foreground-сервис «хоста»: держит процесс живым (WakeLock/WifiLock), показывает уведомление
 * со списком работающих ботов и сам завершается, когда делать нечего.
 *
 * Тип сервиса - specialUse: dataSync на Android 15 запрещено стартовать из BOOT_COMPLETED
 * и он ограничен 6 часами в сутки, что несовместимо с круглосуточным хостингом.
 */
class BotHostService : Service() {

    private var webServer: WebDashboardServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var idleJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        BotManager.init(this)
        createChannel()
        scope.launch {
            BotManager.statuses.collect {
                updateNotification()
                evaluateIdle()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // intent == null: систему перезапустила службу (START_STICKY) после убийства процесса.
        val action = intent?.action ?: ACTION_RESTORE
        // Обязательно вызвать startForeground в любом случае, иначе на Android 8+ процесс упадёт.
        if (!enterForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        idleJob?.cancel()
        acquireLocks()
        when (action) {
            ACTION_START_WEB -> startWebServer(intent?.getIntExtra(EXTRA_PORT, 0)?.takeIf { it > 0 } ?: HostPrefs.getWebPort(this))
            ACTION_STOP_WEB -> stopWebServer()
            ACTION_STOP_ALL -> BotManager.stopAll()
            ACTION_AUTO_START_BOOT -> {
                val web = HostPrefs.isAutoStartWeb(this)
                HostPrefs.setWebWanted(this, web)
                if (web) startWebServer(HostPrefs.getWebPort(this))
                BotManager.startAutoStartBots()
            }
            ACTION_RESTORE -> {
                if (HostPrefs.isWebWanted(this)) startWebServer(HostPrefs.getWebPort(this))
                BotManager.restoreWantedBots()
            }
            else -> Unit // ACTION_START_HOST
        }
        updateNotification()
        evaluateIdle()
        return START_STICKY
    }

    /** Если ботов и веб-панели нет - через 8 секунд снимаем блокировки и останавливаем службу. */
    private fun evaluateIdle() {
        idleJob?.cancel()
        if (BotManager.hasRunningBots() || webServer != null) return
        idleJob = scope.launch {
            delay(8_000)
            if (!BotManager.hasRunningBots() && webServer == null) {
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun startWebServer(port: Int) {
        if (webServer != null) return
        try {
            val server = WebDashboardServer(this, port)
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            webServer = server
            _webPort.value = port
            _webError.value = null
        } catch (t: Throwable) {
            _webPort.value = null
            _webError.value = if (t is java.net.BindException) "Порт $port занят - выберите другой" else (t.message ?: "Не удалось запустить сервер")
            HostPrefs.setWebWanted(this, false)
        }
    }

    private fun stopWebServer() {
        webServer?.stop()
        webServer = null
        _webPort.value = null
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BotHost::WakeLock").apply {
                setReferenceCounted(false)
                acquire() // снимается только в releaseLocks(): таймаут отключал бы защиту через сутки
            }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "BotHost::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "BotHost: фоновая работа", NotificationManager.IMPORTANCE_LOW)
            channel.description = "Постоянное уведомление, пока работают боты"
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun enterForeground(): Boolean {
        return try {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, n)
            }
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun updateNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAll = PendingIntent.getService(
            this, 2,
            Intent(this, BotHostService::class.java).apply { action = ACTION_STOP_ALL },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val names = BotManager.runningNames()
        val port = _webPort.value
        val lines = mutableListOf<String>()
        lines += if (names.isEmpty()) "Активных ботов нет" else "Работают: ${names.joinToString(", ")}"
        if (port != null) lines += "Веб-панель: http://${NetworkUtils.getLocalIpAddress()}:$port"
        val title = if (names.isEmpty()) "BotHost" else "BotHost: ботов в работе - ${names.size}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(lines.first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
            .setSmallIcon(R.drawable.ic_stat_bothost)
            .setContentIntent(openIntent)
            .addAction(0, "Остановить всё", stopAll)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        stopWebServer()
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "bothost_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START_WEB = "com.bothost.START_WEB"
        const val ACTION_STOP_WEB = "com.bothost.STOP_WEB"
        const val ACTION_START_HOST = "com.bothost.START_HOST"
        const val ACTION_STOP_ALL = "com.bothost.STOP_ALL"
        const val ACTION_AUTO_START_BOOT = "com.bothost.AUTO_START_BOOT"
        const val ACTION_RESTORE = "com.bothost.RESTORE"
        const val EXTRA_PORT = "port"

        private val _webPort = MutableStateFlow<Int?>(null)
        /** Порт запущенной веб-панели или null. */
        val webPort: StateFlow<Int?> = _webPort.asStateFlow()

        private val _webError = MutableStateFlow<String?>(null)
        val webError: StateFlow<String?> = _webError.asStateFlow()

        fun startHost(context: Context) = dispatch(context, ACTION_START_HOST)

        fun autoStartOnBoot(context: Context) = dispatch(context, ACTION_AUTO_START_BOOT)

        fun restore(context: Context) = dispatch(context, ACTION_RESTORE)

        fun stopAll(context: Context) {
            BotManager.stopAll()
        }

        fun toggleWeb(context: Context, enable: Boolean, port: Int = 8080) {
            HostPrefs.setWebPort(context, port)
            HostPrefs.setWebWanted(context, enable)
            _webError.value = null
            dispatch(context, if (enable) ACTION_START_WEB else ACTION_STOP_WEB, port)
        }

        /** Последняя мера, если бот завис во внешнем вызове: завершаем процесс; сервис поднимется сам и восстановит остальных. */
        fun forceRestartHost() {
            android.os.Process.killProcess(android.os.Process.myPid())
        }

        private fun dispatch(context: Context, action: String, port: Int = 0): Boolean {
            val intent = Intent(context, BotHostService::class.java).apply {
                this.action = action
                if (port > 0) putExtra(EXTRA_PORT, port)
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
                true
            } catch (t: Throwable) {
                false
            }
        }
    }
}
