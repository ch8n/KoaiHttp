package io.koaihttp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class SseLineParserTest {

    @Test
    fun `ignores keep-alive comments`() {
        val parser = SseLineParser()
        assertNull(parser.feedLine(": openrouter keep-alive"))
        assertNull(parser.feedLine(""))
    }

    @Test
    fun `emits single data frame on blank line`() {
        val parser = SseLineParser()
        assertNull(parser.feedLine("""data: {"ok":true}"""))
        val frame = parser.feedLine("")
        assertIs<SseLineParser.SseFrame.Data>(frame)
        assertEquals("""{"ok":true}""", frame.payload)
    }

    @Test
    fun `joins multi-line data events with newline`() {
        val parser = SseLineParser()
        assertNull(parser.feedLine("data: line1"))
        assertNull(parser.feedLine("data: line2"))
        val frame = parser.feedLine("")
        assertIs<SseLineParser.SseFrame.Data>(frame)
        assertEquals("line1\nline2", frame.payload)
    }

    @Test
    fun `recognizes DONE sentinel`() {
        val parser = SseLineParser()
        assertNull(parser.feedLine("data: [DONE]"))
        assertIs<SseLineParser.SseFrame.Done>(parser.feedLine(""))
    }

    @Test
    fun `flush emits trailing frame without final blank line`() {
        val parser = SseLineParser()
        assertNull(parser.feedLine("data: [DONE]"))
        assertIs<SseLineParser.SseFrame.Done>(parser.flush())
    }
}
