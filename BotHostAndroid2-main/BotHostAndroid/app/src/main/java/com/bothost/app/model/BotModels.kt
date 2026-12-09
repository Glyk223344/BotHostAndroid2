package com.bothost.app.model

enum class BotStatus {
    STOPPED,
    INSTALLING,
    RUNNING,
    RESTARTING,
    STOPPING,
    ERROR;

    /** Есть живой поток-супервизор: бот работает, ставит зависимости, ждёт рестарта или останавливается. */
    val isAlive: Boolean
        get() = this == INSTALLING || this == RUNNING || this == RESTARTING || this == STOPPING
}

data class BotProject(
    val id: String,
    val name: String,
    val directoryPath: String,
    val entryFile: String,
    val autoStartOnBoot: Boolean = false,
    val autoRestartOnCrash: Boolean = true,
    val autoInstallDeps: Boolean = true,
    /** Пользователь хочет, чтобы бот работал: нужно для восстановления после убийства процесса системой. */
    val wantRunning: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)

/** Данные текущей сессии работы бота (не сохраняются на диск). */
data class BotRuntimeInfo(
    val startedAt: Long = 0L,
    val restarts: Int = 0,
    val lastExit: String = "",
    val lastExitAt: Long = 0L
)

data class BotFileEntry(
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long
)
