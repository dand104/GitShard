package io.gitshard.gitshard.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

class TemplateExpanderTest {

    @Test
    fun `expands title date time moment patterns and keeps unknown placeholders`() {
        val expander = TemplateExpander(locale = Locale.US)
        val fixedNow = ZonedDateTime.of(2026, 11, 21, 9, 5, 30, 0, ZoneOffset.UTC)

        val template = """
            # {{title}}
            Date: {{date}} / {{date:DD.MM.YYYY [at] HH:mm}}
            Time: {{time}}
            Keep: {{custom_var}}
        """.trimIndent()

        val result = expander.expand(template, title = "Daily Note", now = fixedNow)

        assertEquals(
            """
            # Daily Note
            Date: 2026-11-21 / 21.11.2026 at 09:05
            Time: 09:05
            Keep: {{custom_var}}
            """.trimIndent(),
            result,
        )
    }

    @Test
    fun `trims whitespace around format arguments`() {
        val expander = TemplateExpander(locale = Locale.US)
        val fixedNow = ZonedDateTime.of(2026, 11, 21, 9, 5, 30, 0, ZoneOffset.UTC)

        val template = "A: {{ date: YYYY-MM-DD }} | B: {{date:   }} | C: {{date:YYYY[ ]}}"
        val result = expander.expand(template, title = "Note", now = fixedNow)

        assertEquals("A: 2026-11-21 | B: 2026-11-21 | C: 2026 ", result)
    }

    @Test
    fun `handles adjacent literals apostrophes and rejects unclosed or unmatched brackets`() {
        val expander = TemplateExpander(locale = Locale.US)
        val fixedNow = ZonedDateTime.of(2026, 11, 21, 9, 5, 30, 0, ZoneOffset.UTC)

        assertEquals("2026 it's ok", expander.formatDate(fixedNow, "YYYY [it's][ ok]"))
        assertEquals("2026-week", expander.formatDate(fixedNow, "YYYY-week"))
        assertNull(expander.formatDate(fixedNow, "YYYY-[unclosed"))
        assertNull(expander.formatDate(fixedNow, "YYYY-unmatched]"))
        assertNull(expander.formatDate(fixedNow, "   "))
        assertEquals("{{date:YYYY-[unclosed}}", expander.expand("{{date:YYYY-[unclosed}}", title = "T", now = fixedNow))
    }
}
