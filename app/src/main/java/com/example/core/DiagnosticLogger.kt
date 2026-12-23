package com.example.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class LogLevel(val badge: String) {
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERR"),
    OUTPUT("OUT")
}

data class LogEntry(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val tag: String,
    val message: String
) {
    fun formatLine(): String = "[$timestamp] [${level.badge}] [$tag] $message"
}

/**
 * Thread-safe in-memory ring buffer capturing real engine initialization,
 * yt-dlp/FFmpeg stdout/stderr, export events, and exceptions for the visible
 * Step 1 Error Log panel and one-tap clipboard copy.
 */
object DiagnosticLogger {
    private const val MAX_ENTRIES = 300
    private val lock = Any()
    private var nextId = 1L
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    fun info(tag: String, message: String) = append(LogLevel.INFO, tag, message)

    fun warn(tag: String, message: String) = append(LogLevel.WARN, tag, message)

    fun error(tag: String, message: String, throwable: Throwable? = null) {
        val fullMessage = buildString {
            append(message)
            if (throwable != null) {
                append("\n")
                append(throwable::class.java.simpleName)
                throwable.message?.takeIf { it.isNotBlank() }?.let {
                    append(": ")
                    append(it)
                }
                val cause = throwable.cause
                if (cause != null && cause != throwable) {
                    append("\nCause: ")
                    append(cause::class.java.simpleName)
                    cause.message?.takeIf { it.isNotBlank() }?.let {
                        append(": ")
                        append(it)
                    }
                }
            }
        }
        append(LogLevel.ERROR, tag, fullMessage)
    }

    fun output(tag: String, line: String) {
        val trimmed = line.trim()
        if (trimmed.isNotEmpty()) {
            append(LogLevel.OUTPUT, tag, trimmed)
        }
    }

    fun clear() {
        synchronized(lock) {
            _entries.value = emptyList()
        }
    }

    fun formatForClipboard(): String {
        val snapshot = _entries.value
        if (snapshot.isEmpty()) return ""
        return snapshot.joinToString(separator = "\n") { it.formatLine() }
    }

    private fun append(level: LogLevel, tag: String, message: String) {
        synchronized(lock) {
            val entry = LogEntry(
                id = nextId++,
                timestamp = timeFormat.format(Date()),
                level = level,
                tag = tag,
                message = message
            )
            val current = _entries.value
            val updated = if (current.size >= MAX_ENTRIES) {
                current.drop(current.size - MAX_ENTRIES + 1) + entry
            } else {
                current + entry
            }
            _entries.value = updated
        }
    }
}
