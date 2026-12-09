package com.bothost.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.bothost.app.runtime.BotManager
import com.bothost.app.util.HostPrefs

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            BotManager.init(context)
            when (intent.action) {
                Intent.ACTION_BOOT_COMPLETED,
                "android.intent.action.QUICKBOOT_POWERON",
                "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                    // Службу поднимаем, только если есть что запускать - иначе лишнее уведомление при каждой загрузке.
                    val hasAuto = BotManager.bots.value.any { it.autoStartOnBoot }
                    if (hasAuto || HostPrefs.isAutoStartWeb(context)) BotHostService.autoStartOnBoot(context)
                }
                Intent.ACTION_MY_PACKAGE_REPLACED -> {
                    if (BotManager.hasWantedBots() || HostPrefs.isWebWanted(context)) BotHostService.restore(context)
                }
            }
        } catch (t: Throwable) {
            // Нельзя ронять приёмник широковещательных сообщений: на новых Android старт службы может быть запрещён.
        }
    }
}
