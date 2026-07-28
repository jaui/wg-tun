package com.github.jaui.wgtun.tunnel

/** The eight base ANSI colours, in code order (30-37 / 90-97). */
enum class AnsiColor { BLACK, RED, GREEN, YELLOW, BLUE, MAGENTA, CYAN, WHITE }

/**
 * The subset of SGR attributes worth carrying into a log view.
 *
 * Background colours are deliberately absent: wstunnel never sets one, and a tinted background
 * behind a single row of a `LazyColumn` would fight the card it sits in.
 */
data class AnsiStyle(
    val color: AnsiColor? = null,
    val bright: Boolean = false,
    val dim: Boolean = false,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
) {
    companion object {
        val PLAIN = AnsiStyle()
    }
}

/** A run of text that shares one style. */
data class AnsiSegment(val text: String, val style: AnsiStyle)

/**
 * Turns wstunnel's coloured output into something Compose can render.
 *
 * wstunnel logs through `tracing-subscriber`, which keeps ANSI colours on even when stdout is a
 * pipe rather than a terminal — so the escapes arrive here whether we want them or not. Rendering
 * them beats stripping them: the colour is the only thing that makes a WARN stand out in a wall
 * of INFO lines.
 *
 * Deliberately free of Compose imports, so that [LogBuffer] can strip with the very same parser
 * the UI paints with, and so the whole thing is testable as a plain JVM unit test.
 */
object AnsiCodes {

    private val ESC = Char(27)

    /**
     * wstunnel's own RFC3339 timestamp, wrapped in the dim escapes `tracing-subscriber` puts
     * around it.
     *
     * The opening *and* closing escape run have to go together — dropping only the timestamp
     * would leave a stray `ESC[0m` behind, while dropping only the opener would dim the rest of
     * the line.
     */
    private val LEADING_TIMESTAMP = Regex(
        "^(?:$ESC\\[[0-9;]*[A-Za-z])*" +
            "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?Z" +
            // Padding is only eaten as part of a closing escape run; on an uncoloured line it is
            // the level's right-alignment and has to survive.
            "(?: *(?:$ESC\\[[0-9;]*[A-Za-z])+)?" +
            " ?"
    )

    private val COLORS = AnsiColor.entries.toTypedArray()

    /**
     * Splits [line] into styled runs, discarding every escape sequence on the way.
     *
     * Anything unrecognised — a truncated sequence, a lone `ESC`, a non-SGR command, a 256-colour
     * payload — is swallowed rather than emitted, because the one outcome worse than a missing
     * colour is a tofu box in the middle of a log line.
     */
    fun parse(line: String): List<AnsiSegment> {
        if (!line.contains(ESC)) {
            return if (line.isEmpty()) emptyList() else listOf(AnsiSegment(line, AnsiStyle.PLAIN))
        }

        val segments = mutableListOf<AnsiSegment>()
        val pending = StringBuilder()
        var style = AnsiStyle.PLAIN
        var i = 0

        fun flush() {
            if (pending.isEmpty()) return
            val last = segments.lastOrNull()
            if (last != null && last.style == style) {
                segments[segments.lastIndex] = last.copy(text = last.text + pending)
            } else {
                segments += AnsiSegment(pending.toString(), style)
            }
            pending.setLength(0)
        }

        while (i < line.length) {
            if (line[i] != ESC) {
                pending.append(line[i])
                i++
                continue
            }
            if (i + 1 >= line.length || line[i + 1] != '[') {
                i++ // a lone ESC, or an escape we do not speak: drop it, keep the rest as text
                continue
            }
            val csi = csiAt(line, i)
            if (csi == null) {
                // The sequence runs off the end of the line, so its parameters were cut in half
                // and there is nothing left worth showing.
                break
            }
            flush() // the text collected so far still belongs to the outgoing style
            if (csi.final == 'm') style = style.applySgr(csi.params)
            i = csi.end
        }
        flush()
        return segments
    }

    /** [line] with every escape sequence removed — what belongs in a clipboard or a bug report. */
    fun strip(line: String): String = parse(line).joinToString("") { it.text }

    /**
     * Removes wstunnel's leading timestamp, which [LogBuffer] would only duplicate with its own.
     *
     * Lines that do not start with one — panics, or a `RUST_LOG` format without a time — are
     * returned untouched. Guessing at those would cost more than the saved width is worth.
     */
    fun dropLeadingTimestamp(line: String): String = LEADING_TIMESTAMP.replaceFirst(line, "")

    private class Csi(val params: String, val final: Char, val end: Int)

    /**
     * Measures the CSI sequence starting at [start], where the caller has already established
     * that `ESC [` sits there. Null means it ran off the end of the line.
     *
     * Parameter bytes (0x30-0x3F) and intermediate bytes (0x20-0x2F) are skipped per ECMA-48;
     * whatever follows them terminates the sequence. Accepting any terminator rather than only a
     * valid final byte keeps a malformed sequence from swallowing the log message behind it.
     */
    private fun csiAt(line: String, start: Int): Csi? {
        var i = start + 2
        val paramsStart = i
        while (i < line.length && line[i] in '0'..'?') i++
        val params = line.substring(paramsStart, i)
        while (i < line.length && line[i] in ' '..'/') i++
        if (i >= line.length) return null
        return Csi(params, line[i], i + 1)
    }

    private fun AnsiStyle.applySgr(params: String): AnsiStyle {
        // An empty parameter list means SGR 0, and so does an empty sub-parameter.
        val codes = if (params.isEmpty()) listOf(0) else params.split(';').map { it.toIntOrNull() ?: 0 }

        var style = this
        var i = 0
        while (i < codes.size) {
            when (val code = codes[i]) {
                0 -> style = AnsiStyle.PLAIN
                1 -> style = style.copy(bold = true)
                2 -> style = style.copy(dim = true)
                3 -> style = style.copy(italic = true)
                4 -> style = style.copy(underline = true)
                22 -> style = style.copy(bold = false, dim = false)
                23 -> style = style.copy(italic = false)
                24 -> style = style.copy(underline = false)
                39 -> style = style.copy(color = null, bright = false)
                in 30..37 -> style = style.copy(color = COLORS[code - 30], bright = false)
                in 90..97 -> style = style.copy(color = COLORS[code - 90], bright = true)
                // 256-colour and truecolour: skip the payload so it cannot be read as attributes.
                38, 48 -> i += when (codes.getOrNull(i + 1)) {
                    5 -> 2
                    2 -> 4
                    else -> 0
                }
                // Backgrounds, blink, inverse and friends are ignored on purpose.
            }
            i++
        }
        return style
    }
}
