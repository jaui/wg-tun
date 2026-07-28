package com.github.jaui.wgtun.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import com.github.jaui.wgtun.tunnel.AnsiCodes
import com.github.jaui.wgtun.tunnel.AnsiColor

/** How faint a `dim` run ends up — enough to recede, not so much that it stops being readable. */
private const val DIM_ALPHA = 0.6f

/**
 * ANSI palette for a dark surface, borrowed from GitHub's Primer.
 *
 * Black is not black: a terminal's "black" is a background colour, and painting it as one on a
 * dark card would make the run invisible.
 */
private val DarkAnsi = listOf(
    Color(0xFF8B949E), // BLACK
    Color(0xFFFF7B72), // RED
    Color(0xFF7EE787), // GREEN
    Color(0xFFE3B341), // YELLOW
    Color(0xFF79C0FF), // BLUE
    Color(0xFFD2A8FF), // MAGENTA
    Color(0xFF56D4DD), // CYAN
    Color(0xFFE6EDF3), // WHITE
)

/**
 * The same palette darkened for a light surface.
 *
 * Yellow is the one that matters: a terminal's bright yellow on white is effectively unreadable,
 * and yellow is exactly what wstunnel paints its WARN lines with.
 */
private val LightAnsi = listOf(
    Color(0xFF57606A), // BLACK
    Color(0xFFCF222E), // RED
    Color(0xFF1A7F37), // GREEN
    Color(0xFF9A6700), // YELLOW
    Color(0xFF0969DA), // BLUE
    Color(0xFF8250DF), // MAGENTA
    Color(0xFF1B7C83), // CYAN
    Color(0xFF6E7781), // WHITE
)

/**
 * Renders one log line's escape sequences as real styling, falling back to [base] wherever the
 * line does not ask for a colour of its own.
 *
 * Light and dark are told apart by the luminance of the surface rather than by
 * [androidx.compose.foundation.isSystemInDarkTheme], because [WgTunTheme] takes `darkTheme` as a
 * parameter and uses dynamic colours from API 31 on — the system setting and what is actually on
 * screen are not required to agree.
 */
@Composable
internal fun ansiAnnotated(line: String, base: Color): AnnotatedString {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return remember(line, base, dark) {
        buildAnnotatedString {
            for (segment in AnsiCodes.parse(line)) {
                val style = segment.style
                val foreground = style.color?.let { ansiColor(it, style.bright, dark) } ?: base
                withStyle(
                    SpanStyle(
                        color = if (style.dim) foreground.copy(alpha = DIM_ALPHA) else foreground,
                        fontWeight = if (style.bold) FontWeight.Bold else null,
                        fontStyle = if (style.italic) FontStyle.Italic else null,
                        textDecoration = if (style.underline) TextDecoration.Underline else null,
                    )
                ) {
                    append(segment.text)
                }
            }
        }
    }
}

private fun ansiColor(color: AnsiColor, bright: Boolean, dark: Boolean): Color {
    val base = (if (dark) DarkAnsi else LightAnsi)[color.ordinal]
    // The light palette is already pushed towards the dark end; lightening it there would undo
    // the contrast it was chosen for.
    return if (bright && dark) lerp(base, Color.White, 0.25f) else base
}
