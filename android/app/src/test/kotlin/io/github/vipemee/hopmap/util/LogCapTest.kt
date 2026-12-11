package io.github.vipemee.hopmap.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F1-1 / F1-2: line cap and line-based export tail. */
class LogCapTest {

    @Test
    fun `short lines are untouched`() {
        assertEquals("cycle OK", LogFile.capLine("cycle OK", 400))
    }

    @Test
    fun `a 199 KB line is cut with a marker`() {
        val huge = "A".repeat(199_000)
        val out = LogFile.capLine(huge, 400)
        assertEquals(400 + "[+198600 chars]".length, out.length)
        assertTrue(out.endsWith("[+198600 chars]"))
    }

    @Test
    fun `a line of exactly the cap is untouched`() {
        val s = "x".repeat(400)
        assertEquals(s, LogFile.capLine(s, 400))
    }

    @Test
    fun `newlines are flattened so one call stays one line`() {
        assertFalse(LogFile.capLine("a\nb\r\nc", 400).contains('\n'))
    }

    @Test
    fun `brief keeps the class and a short message only`() {
        val e = org.json.JSONException("Value " + "Q".repeat(50_000) + " of type java.lang.String cannot be converted")
        val b = LogFile.brief(e)
        assertTrue(b.length < 200)
        assertTrue(b.startsWith("JSONException: Value "))
    }

    @Test
    fun `lastLines returns the last N lines`() {
        val text = (1..10).joinToString("\n") { "line$it" } + "\n"
        assertEquals("line8\nline9\nline10", LogFile.lastLines(text, 3))
        assertEquals(10, LogFile.lastLines(text, 3000).lines().size)
        assertEquals("", LogFile.lastLines("", 5))
        assertEquals("", LogFile.lastLines(text, 0))
    }

    @Test
    fun `lastLines caps a huge old line instead of returning it whole`() {
        val text = "ok1\n" + "B".repeat(199_000) + "\nok2\n"
        val out = LogFile.lastLines(text, 3000, 400)
        assertTrue(out.length < 1000)
        assertTrue(out.contains("[+198600 chars]"))
        assertTrue(out.startsWith("ok1\n"))
        assertTrue(out.endsWith("\nok2"))
    }
}
