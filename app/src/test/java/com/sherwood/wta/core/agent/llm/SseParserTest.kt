package com.sherwood.wta.core.agent.llm

import com.google.common.truth.Truth.assertThat
import okio.Buffer
import org.junit.Test

/**
 * The SSE reader every streaming provider parses through.
 *
 * It had no test at all, so the three rules most likely to break silently were unchecked:
 * CRLF framing, multi-line `data:` joining and the final event arriving without a trailing
 * blank line. A provider that leans on any of them would have failed only against a real
 * stream, and then only sometimes.
 *
 * The parser is unchanged by this file: it already handled all three. That is the finding,
 * and these are the checks that hold it in place.
 */
class SseParserTest {

    /** Collects `(event, data)` pairs; returning false from [stopAt] ends the stream early. */
    private fun parse(
        raw: String,
        stopAt: String? = null
    ): List<Pair<String?, String>> {
        val seen = mutableListOf<Pair<String?, String>>()
        SseParser().consume(Buffer().writeUtf8(raw)) { event, data ->
            seen += event to data
            data != stopAt
        }
        return seen
    }

    // --- line endings ---------------------------------------------------------

    @Test
    fun `LF framed events are parsed`() {
        val events = parse("data: {\"a\":1}\n\n")

        assertThat(events).hasSize(1)
        assertThat(events.single().second).isEqualTo("{\"a\":1}")
    }

    @Test
    fun `CRLF framed events are parsed the same way as LF`() {
        // okio's readUtf8Line treats "\r\n" as the line break and excludes both bytes, so
        // the parser never has to strip a carriage return itself.
        val events = parse("data: {\"a\":1}\r\n\r\n")

        assertThat(events).hasSize(1)
        assertThat(events.single().second).isEqualTo("{\"a\":1}")
    }

    @Test
    fun `two CRLF events do not bleed into each other`() {
        val events = parse("data: first\r\n\r\ndata: second\r\n\r\n")

        assertThat(events.map { it.second }).containsExactly("first", "second").inOrder()
    }

    // --- multiple data lines --------------------------------------------------

    @Test
    fun `multi-line data is joined with a newline per the SSE spec`() {
        val events = parse("data: line one\ndata: line two\n\n")

        assertThat(events.single().second).isEqualTo("line one\nline two")
    }

    @Test
    fun `multi-line data joins the same way under CRLF`() {
        val events = parse("data: one\r\ndata: two\r\n\r\n")

        assertThat(events.single().second).isEqualTo("one\ntwo")
    }

    @Test
    fun `three data lines join in order`() {
        val events = parse("data: a\ndata: b\ndata: c\n\n")

        assertThat(events.single().second).isEqualTo("a\nb\nc")
    }

    @Test
    fun `leading spaces after the colon are framing and are stripped`() {
        // The parser calls trimStart, not trim: framing whitespace after "data:" is not
        // part of the payload. Interior spacing inside the payload is a separate concern.
        val events = parse("data:   spaced value\n\n")

        assertThat(events.single().second).isEqualTo("spaced value")
    }

    // --- named events ---------------------------------------------------------

    @Test
    fun `an event name is carried with its data`() {
        val events = parse("event: message_stop\ndata: {}\n\n")

        assertThat(events.single().first).isEqualTo("message_stop")
        assertThat(events.single().second).isEqualTo("{}")
    }

    @Test
    fun `the event name is reset after each event`() {
        val events = parse("event: first\ndata: 1\n\ndata: 2\n\n")

        assertThat(events[0].first).isEqualTo("first")
        assertThat(events[1].first).isNull()
    }

    @Test
    fun `comment lines are ignored`() {
        val events = parse(": keep-alive\ndata: payload\n\n")

        assertThat(events.single().second).isEqualTo("payload")
    }

    // --- EOF handling ---------------------------------------------------------

    @Test
    fun `the final event is flushed at EOF without a trailing blank line`() {
        // The stream ends immediately after the last data line, which is what a provider
        // does when it closes the body without a polite "\n\n".
        val events = parse("data: {\"final\":true}")

        assertThat(events).hasSize(1)
        assertThat(events.single().second).isEqualTo("{\"final\":true}")
    }

    @Test
    fun `an event followed by a blank line and then an unterminated one yields both`() {
        val events = parse("data: first\n\ndata: second")

        assertThat(events.map { it.second }).containsExactly("first", "second").inOrder()
    }

    @Test
    fun `a trailing newline alone does not produce an empty event`() {
        val events = parse("data: only\n\n\n")

        assertThat(events).hasSize(1)
        assertThat(events.single().second).isEqualTo("only")
    }

    // --- empty and incomplete input -------------------------------------------

    @Test
    fun `an empty stream yields nothing`() {
        assertThat(parse("")).isEmpty()
    }

    @Test
    fun `a stream of only blank lines yields nothing`() {
        assertThat(parse("\n\n\n")).isEmpty()
    }

    @Test
    fun `a blank data line is not delivered as an event`() {
        // flush() returns early when the buffer is empty, so "data:" alone is a no-op.
        assertThat(parse("data:\n\n")).isEmpty()
    }

    @Test
    fun `an event name with no data is not delivered`() {
        assertThat(parse("event: lonely\n\n")).isEmpty()
    }

    @Test
    fun `an incomplete final line without data is ignored`() {
        assertThat(parse("data: first\n\nevent: dangling")).hasSize(1)
    }

    // --- handler contract -----------------------------------------------------

    @Test
    fun `returning false stops consumption immediately`() {
        val events = parse("data: one\n\ndata: two\n\ndata: three\n\n", stopAt = "two")

        assertThat(events.map { it.second }).containsExactly("one", "two").inOrder()
    }

    @Test
    fun `a trailing empty data line is trimmed from the joined payload`() {
        // flush() trims '\n' from both ends, so the newline contributed by a trailing
        // empty "data:" line does not survive into the delivered payload.
        val events = parse("data: a\ndata:\n\n")

        assertThat(events.single().second).isEqualTo("a")
    }
}
