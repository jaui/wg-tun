package com.github.jaui.wgtun.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnsiCodesTest {

    private companion object {
        val ESC = Char(27)

        /**
         * A real line off the device, byte for byte: dim timestamp, yellow level, dim target.
         *
         * This is what `tracing-subscriber` emits with colours on, which is the default even when
         * stdout is a pipe -- the whole reason the parser exists.
         */
        val WARN_LINE =
            "$ESC[2m2026-07-28T16:23:20.679780Z$ESC[0m " +
                "$ESC[33m WARN$ESC[0m " +
                "$ESC[2mwstunnel::protocols::dns::resolver$ESC[0m$ESC[2m:$ESC[0m " +
                "Fall-backing to system dns resolver."
    }

    @Test
    fun `strip removes every escape sequence`() {
        assertEquals(
            "2026-07-28T16:23:20.679780Z  WARN wstunnel::protocols::dns::resolver:" +
                " Fall-backing to system dns resolver.",
            AnsiCodes.strip(WARN_LINE),
        )
    }

    @Test
    fun `the level keeps its colour and the target stays dim`() {
        val segments = AnsiCodes.parse(WARN_LINE)

        val level = segments.single { it.text.contains("WARN") }
        assertEquals(AnsiColor.YELLOW, level.style.color)
        assertFalse(level.style.dim)

        val target = segments.single { it.text.contains("resolver") && !it.text.contains("Fall") }
        assertTrue(target.style.dim)
        assertNull(target.style.color)
    }

    @Test
    fun `the message itself is left unstyled`() {
        val message = AnsiCodes.parse(WARN_LINE).last()
        assertEquals(" Fall-backing to system dns resolver.", message.text)
        assertEquals(AnsiStyle.PLAIN, message.style)
    }

    @Test
    fun `dropping the timestamp takes both surrounding escapes with it`() {
        val trimmed = AnsiCodes.dropLeadingTimestamp(WARN_LINE)

        // A leftover reset would un-dim nothing; a leftover opener would dim the whole line.
        assertTrue(trimmed.startsWith("$ESC[33m WARN"))
        assertEquals(" WARN wstunnel::protocols::dns::resolver: Fall-backing to system dns resolver.", AnsiCodes.strip(trimmed))
    }

    @Test
    fun `an uncoloured timestamp is dropped without eating the level padding`() {
        val plain = "2026-07-28T16:23:20.679780Z  WARN wstunnel: something"
        assertEquals(" WARN wstunnel: something", AnsiCodes.dropLeadingTimestamp(plain))
    }

    @Test
    fun `a line without a timestamp is returned untouched`() {
        val panic = "thread 'main' panicked at src/main.rs:42:"
        assertEquals(panic, AnsiCodes.dropLeadingTimestamp(panic))
    }

    @Test
    fun `a line without escapes parses to one plain segment`() {
        val segments = AnsiCodes.parse("local UDP listener is up")
        assertEquals(listOf(AnsiSegment("local UDP listener is up", AnsiStyle.PLAIN)), segments)
    }

    @Test
    fun `an empty line parses to nothing`() {
        assertEquals(emptyList<AnsiSegment>(), AnsiCodes.parse(""))
    }

    @Test
    fun `a truncated sequence is swallowed rather than rendered`() {
        // Half a sequence at the end of a line is what a torn read looks like; the one thing that
        // must not happen is an ESC reaching Compose, where it draws as a tofu box.
        assertEquals("foo", AnsiCodes.strip("foo$ESC[3"))
        assertEquals("foo", AnsiCodes.strip("foo$ESC"))
        assertEquals("foobar", AnsiCodes.strip("foo${ESC}bar"))
    }

    @Test
    fun `non-SGR commands are dropped without touching the style`() {
        val segments = AnsiCodes.parse("$ESC[31mred$ESC[Kstill red")
        assertEquals(listOf(AnsiSegment("redstill red", AnsiStyle(color = AnsiColor.RED))), segments)
    }

    @Test
    fun `a truecolour payload is skipped instead of being read as attributes`() {
        // Without skipping the 2;12;34;56 payload, the 1 would be mistaken for bold.
        val segments = AnsiCodes.parse("$ESC[38;2;12;34;56;1mx")
        assertEquals(AnsiStyle(bold = true), segments.single().style)
    }

    @Test
    fun `reset clears every attribute`() {
        val segments = AnsiCodes.parse("$ESC[1;4;33mloud$ESC[0mquiet")
        assertEquals(AnsiStyle(color = AnsiColor.YELLOW, bold = true, underline = true), segments[0].style)
        assertEquals(AnsiStyle.PLAIN, segments[1].style)
    }

    @Test
    fun `runs sharing a style are merged`() {
        val segments = AnsiCodes.parse("$ESC[2ma$ESC[2mb")
        assertEquals(listOf(AnsiSegment("ab", AnsiStyle(dim = true))), segments)
    }

    @Test
    fun `the copied log carries no escapes`() {
        LogBuffer.clear()
        LogBuffer.append(WARN_LINE)
        try {
            assertFalse(LogBuffer.asText().contains(ESC))
            assertTrue(LogBuffer.asText().endsWith("Fall-backing to system dns resolver."))
        } finally {
            LogBuffer.clear()
        }
    }
}
