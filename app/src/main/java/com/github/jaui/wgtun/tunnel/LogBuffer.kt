package com.github.jaui.wgtun.tunnel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bounded ring buffer for wstunnel output.
 *
 * The process reader thread writes here while Compose reads on the main thread, so every
 * mutation is synchronised and published as an immutable snapshot.
 *
 * A singleton on purpose: the service produces lines and the UI consumes them, and neither
 * should have to know about the other to do it.
 */
object LogBuffer {

    private const val CAPACITY = 1_000

    /**
     * Index of the marker character in a stored line, right after the `HH:mm:ss ` prefix.
     *
     * Public because the log view tints internal lines and needs to find the marker without
     * searching the payload for it.
     */
    const val MARKER_COLUMN = 9

    private val lines = ArrayDeque<String>(CAPACITY)
    private val timestamp = SimpleDateFormat("HH:mm:ss", Locale.US)

    /**
     * @param firstNumber counts the lines that are gone, so that each one keeps its number. Once
     *        the buffer is full, that is all that tells new lines from no new lines.
     */
    data class Snapshot(val lines: List<String>, val firstNumber: Long)

    private var dropped = 0L

    private val _snapshot = MutableStateFlow(Snapshot(emptyList(), 0))
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    /** Appends a line of process output, dropping the oldest line once [CAPACITY] is reached. */
    fun append(line: String) = add(line, marker = ' ')

    /** Appends a line produced by the app itself, so it can be told apart from wstunnel output. */
    fun appendInternal(line: String) = add(line, marker = '*')

    private fun add(line: String, marker: Char) {
        synchronized(lines) {
            while (lines.size >= CAPACITY) {
                lines.removeFirst()
                dropped++
            }
            lines.addLast("${timestamp.format(Date())} $marker $line")
            _snapshot.value = Snapshot(lines.toList(), dropped)
        }
    }

    fun clear() {
        synchronized(lines) {
            dropped += lines.size
            lines.clear()
            _snapshot.value = Snapshot(emptyList(), dropped)
        }
    }

    /**
     * The whole buffer as one blob, for the "copy log" action.
     *
     * Lines keep their ANSI escapes in the buffer so the UI can paint them, but this is the text
     * that ends up in a bug report — where the escapes are noise, not colour.
     */
    fun asText(): String = _snapshot.value.lines.joinToString("\n") { AnsiCodes.strip(it) }
}
