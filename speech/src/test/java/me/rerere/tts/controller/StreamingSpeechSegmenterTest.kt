package me.rerere.tts.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [StreamingSpeechSegmenter]: the piece that lets TTS start on the first
 * sentence of a streaming reply instead of waiting for the whole message.
 *
 * The contract these tests pin down:
 *  - one character is consumed exactly once, no matter how many times [feed] is called;
 *  - nothing is emitted before a natural sentence end (that is what keeps TTS from reading
 *    half a phrase and then a duplicate of it);
 *  - fenced code blocks are never spoken, bracketed text and non-quoted text are dropped only
 *    when the matching setting is on;
 *  - a rewritten buffer (regenerate) resets the cursor instead of re-speaking stale offsets.
 */
class StreamingSpeechSegmenterTest {

    @Test
    fun `emits a sentence as soon as its terminator arrives`() {
        val segmenter = StreamingSpeechSegmenter()
        assertTrue(segmenter.feed("你好").isEmpty())
        assertEquals(listOf("你好。"), segmenter.feed("你好。"))
        // The same text again is already consumed; nothing is re-spoken.
        assertTrue(segmenter.feed("你好。").isEmpty())
    }

    @Test
    fun `accumulates across token updates without duplicating`() {
        val segmenter = StreamingSpeechSegmenter()
        assertTrue(segmenter.feed("第一句").isEmpty())
        assertTrue(segmenter.feed("第一句还没说完").isEmpty())
        // A comma is only a cut point when the buffer grows too long without a real sentence end.
        assertTrue(segmenter.feed("第一句还没说完，").isEmpty())
        assertEquals(listOf("第一句还没说完，第二句。"), segmenter.feed("第一句还没说完，第二句。"))
    }

    @Test
    fun `flush on end of stream returns the trailing partial sentence`() {
        val segmenter = StreamingSpeechSegmenter()
        assertTrue(segmenter.feed("说完的。").isNotEmpty())
        assertEquals(listOf("没说完的尾巴"), segmenter.feed("说完的。没说完的尾巴", endOfStream = true))
        // Flushing twice must not repeat the tail.
        assertTrue(segmenter.feed("说完的。没说完的尾巴", endOfStream = true).isEmpty())
    }

    @Test
    fun `fenced code blocks are never spoken`() {
        val segmenter = StreamingSpeechSegmenter()
        val text = "看这里```kotlin\nval x = 1\n```结束了。"
        assertEquals(listOf("看这里结束了。"), segmenter.feed(text, endOfStream = true))
    }

    @Test
    fun `inline code markers are dropped but their words are kept`() {
        val segmenter = StreamingSpeechSegmenter()
        assertEquals(listOf("调用 run 即可。"), segmenter.feed("调用 `run` 即可。"))
    }

    @Test
    fun `skipBrackets drops bracketed text including nested brackets`() {
        val segmenter = StreamingSpeechSegmenter(skipBrackets = true)
        assertEquals(
            listOf("他没说话。"),
            segmenter.feed("（他笑了笑）（然后又（小声）叹了口气）他没说话。"),
        )
    }

    @Test
    fun `bracketed text is spoken when skipBrackets is off`() {
        val segmenter = StreamingSpeechSegmenter(skipBrackets = false)
        // The bracket glyphs themselves are never spoken; only their content survives.
        assertEquals(listOf("笑你好。"), segmenter.feed("（笑）你好。"))
    }

    @Test
    fun `readQuotedOnly speaks only quoted content across several quote styles`() {
        val segmenter = StreamingSpeechSegmenter(readQuotedOnly = true)
        val text = "她压低声音：「走吧。」然后又说“别回头”。"
        assertEquals(listOf("走吧。", "别回头"), segmenter.feed(text, endOfStream = true))
    }

    @Test
    fun `readQuotedOnly drops everything outside quotes but keeps the quote that is still open`() {
        val segmenter = StreamingSpeechSegmenter(readQuotedOnly = true)
        assertTrue(segmenter.feed("他说：「还没说完").isEmpty())
        assertEquals(listOf("还没说完"), segmenter.feed("他说：「还没说完", endOfStream = true))
    }

    @Test
    fun `long run without punctuation is cut at the soft boundary`() {
        val segmenter = StreamingSpeechSegmenter(maxSegmentLength = 20)
        val text = "这是一个很长的句子，" + "后面还有一长串没有任何标点的文字"
        val first = segmenter.feed(text)
        assertEquals(listOf("这是一个很长的句子，"), first)
        // The rest keeps accumulating and is flushed at the end.
        val rest = segmenter.feed(text, endOfStream = true)
        assertEquals(1, rest.size)
        assertTrue(rest.single().endsWith("文字"))
    }

    @Test
    fun `punctuation-only fragments are not emitted`() {
        val segmenter = StreamingSpeechSegmenter()
        assertTrue(segmenter.feed("。！？……").isEmpty())
        assertEquals(listOf("真的？"), segmenter.feed("。！？……真的？"))
    }

    @Test
    fun `ascii period ends a sentence only before whitespace`() {
        val segmenter = StreamingSpeechSegmenter()
        assertEquals(listOf("It costs 3.14 dollars."), segmenter.feed("It costs 3.14 dollars. Next"))
    }

    @Test
    fun `a trailing ascii period is held back until the next token decides`() {
        val segmenter = StreamingSpeechSegmenter()
        // "3." could still become "3.14": speaking it now would cut the number in half.
        assertTrue(segmenter.feed("It costs 3.").isEmpty())
        assertEquals(listOf("It costs 3.14 dollars."), segmenter.feed("It costs 3.14 dollars. Next"))
    }

    @Test
    fun `a message ending with an ascii period is flushed whole`() {
        val segmenter = StreamingSpeechSegmenter()
        assertEquals(listOf("Done."), segmenter.feed("Done.", endOfStream = true))
    }

    @Test
    fun `rewritten text resets the cursor instead of speaking from a stale offset`() {
        val segmenter = StreamingSpeechSegmenter()
        assertEquals(listOf("原来的回答。"), segmenter.feed("原来的回答。"))
        assertEquals(listOf("全新的回答。"), segmenter.feed("全新的回答。", endOfStream = true))
    }

    @Test
    fun `shrinking text resets the cursor`() {
        val segmenter = StreamingSpeechSegmenter()
        assertEquals(listOf("第一段内容很长。"), segmenter.feed("第一段内容很长。"))
        assertEquals(listOf("短。"), segmenter.feed("短。", endOfStream = true))
    }

    @Test
    fun `reset allows the next message to start from scratch`() {
        val segmenter = StreamingSpeechSegmenter()
        segmenter.feed("上一轮已经读完。")
        segmenter.reset()
        assertEquals(listOf("下一轮。"), segmenter.feed("下一轮。"))
    }

    @Test
    fun `CRLF line endings neither swallow text nor emit empty segments`() {
        // Models stream Windows line breaks often enough; the '\r' must not leak into the audio
        // text and the blank line between paragraphs must not become a segment of its own.
        val segmenter = StreamingSpeechSegmenter()
        val out = ArrayList<String>()
        out += segmenter.feed("第一行。\r\n\r\n第二行。")
        out += segmenter.feed("第一行。\r\n\r\n第二行。\r\n", endOfStream = true)
        assertEquals(listOf("第一行。", "第二行。"), out)
    }

    @Test
    fun `quoted-only and skip-brackets compose`() {
        val segmenter = StreamingSpeechSegmenter(readQuotedOnly = true, skipBrackets = true)
        assertEquals(
            listOf("你好世界"),
            segmenter.feed("他说“你好（注释）世界”，然后停了。", endOfStream = true),
        )
    }
}
