package com.camhub.app.debug

import com.camhub.app.platform.currentTimeMillis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class LogDirection { OUT, IN, INFO, ERROR }

enum class LogChannel { HTTP, SYSTEM }

data class DebugLogEntry(
    val id: Long,
    val timestampMillis: Long,
    val channel: LogChannel,
    val direction: LogDirection,
    val summary: String,
    val payload: String? = null,
    val latencyMs: Long? = null,
) {
    val time: String get() {
        val dayMs = timestampMillis % 86_400_000L
        val h = dayMs / 3_600_000; val m = (dayMs / 60_000) % 60
        val s = (dayMs / 1000) % 60; val ms = dayMs % 1000
        return "${h.pad(2)}:${m.pad(2)}:${s.pad(2)}.${ms.pad(3)}"
    }
}

private fun Long.pad(n: Int) = toString().padStart(n, '0')

/** In-memory ring buffer backing the Developer Mode traffic console (UTC timestamps). */
class DebugLogger(private val capacity: Int = 400) {
    private val _entries = MutableStateFlow<List<DebugLogEntry>>(emptyList())
    val entries: StateFlow<List<DebugLogEntry>> = _entries.asStateFlow()
    private var nextId = 0L

    fun log(
        channel: LogChannel,
        direction: LogDirection,
        summary: String,
        payload: String? = null,
        latencyMs: Long? = null,
    ) {
        _entries.update { current ->
            val entry = DebugLogEntry(nextId++, currentTimeMillis(), channel, direction, summary, payload, latencyMs)
            (current + entry).takeLast(capacity)
        }
    }

    fun clear() { _entries.value = emptyList() }
}
