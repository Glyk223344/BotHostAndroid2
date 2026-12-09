package com.bothost.app.util

import android.content.Context
import java.security.SecureRandom

object HostPrefs {
    private const val PREF_NAME = "bothost_prefs"
    private const val KEY_AUTO_WEB = "auto_start_web"
    private const val KEY_WEB_PORT = "web_port"
    private const val KEY_WEB_WANTED = "web_wanted"
    private const val KEY_WEB_AUTH = "web_auth"
    private const val KEY_WEB_PIN = "web_pin"
    private const val KEY_PIN_VERSION = "web_pin_version"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /** По умолчанию выключено: веб-панель даёт доступ к файлам и терминалу, включать её нужно осознанно. */
    fun isAutoStartWeb(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_WEB, false)

    fun setAutoStartWeb(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_WEB, enabled).apply()
    }

    fun getWebPort(context: Context): Int = prefs(context).getInt(KEY_WEB_PORT, 8080)

    fun setWebPort(context: Context, port: Int) {
        prefs(context).edit().putInt(KEY_WEB_PORT, port).apply()
    }

    /** Веб-панель была включена пользователем (восстанавливаем после перезапуска процесса). */
    fun isWebWanted(context: Context): Boolean = prefs(context).getBoolean(KEY_WEB_WANTED, false)

    fun setWebWanted(context: Context, wanted: Boolean) {
        prefs(context).edit().putBoolean(KEY_WEB_WANTED, wanted).apply()
    }

    fun isWebAuthEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_WEB_AUTH, true)

    fun setWebAuthEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WEB_AUTH, enabled).apply()
    }

    @Synchronized
    fun getWebPin(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_WEB_PIN, null)
        if (existing != null && existing.length == 6) return existing
        return generatePin(context)
    }

    @Synchronized
    fun regenerateWebPin(context: Context): String {
        val pin = generatePin(context)
        val p = prefs(context)
        p.edit().putInt(KEY_PIN_VERSION, p.getInt(KEY_PIN_VERSION, 0) + 1).apply()
        return pin
    }

    /** Меняется при смене PIN: старые веб-сессии становятся недействительными. */
    fun getPinVersion(context: Context): Int = prefs(context).getInt(KEY_PIN_VERSION, 0)

    private fun generatePin(context: Context): String {
        val pin = (SecureRandom().nextInt(900_000) + 100_000).toString()
        prefs(context).edit().putString(KEY_WEB_PIN, pin).apply()
        return pin
    }
}
