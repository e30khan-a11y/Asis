package com.voiceagent.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AgentLogStore {
    private const val MAX_LINES = 60
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _lastStatus = MutableStateFlow("Ready")
    val lastStatus: StateFlow<String> = _lastStatus.asStateFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun add(message: String) {
        val stamp = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "[$stamp] $message"
        _lastStatus.value = message
        val updated = (_logs.value + line).takeLast(MAX_LINES)
        _logs.value = updated
    }

    fun clear() {
        _logs.value = emptyList()
        _lastStatus.value = "Ready"
    }
}
