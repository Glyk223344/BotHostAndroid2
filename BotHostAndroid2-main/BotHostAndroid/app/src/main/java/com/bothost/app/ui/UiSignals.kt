package com.bothost.app.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Сигнал «приложение вернулось на экран»: по нему обновляем статус батареи, уведомлений и IP-адреса. */
object UiSignals {
    private val _resume = MutableStateFlow(0)
    val resume: StateFlow<Int> = _resume.asStateFlow()
    fun tickResume() = _resume.update { it + 1 }
}
