package me.rerere.myagent.ui.pages.chat

import me.rerere.tts.controller.StreamingSpeechSegmenter
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for [StreamingTtsCoordinator]: the decision table that makes auto-play TTS start on
 * the first streamed sentence instead of waiting for the whole reply — and, just as important,
 * keeps it quiet when a conversation is merely opened.
 *
 * These pin the behaviour that is hard to eyeball on a device: one beginStream per pass, sentences
 * appended in order, the trailing partial sentence flushed at the end, a new user turn cutting the
 * previous playback, tool-round pauses not re-reading anything, the code-only fallback firing
 * exactly once, and no playback at all for a reply the user did not watch being generated.
 */
class StreamingTtsCoordinatorTest {

    private class RecordingSink : StreamingTtsCoordinator.TtsSink {
        val events = mutableListOf<String>()

        override fun beginStream() {
            events += "begin"
        }

        override fun appendStream(text: String) {
            events += "append:$text"
        }

        override fun endStream() {
            events += "end"
        }

        override fun stop() {
            events += "stop"
        }

        override fun speakWhole(text: String) {
            events += "whole:$text"
        }
    }

    private fun coordinator(
        sink: RecordingSink,
        readQuotedOnly: Boolean = false,
        skipBrackets: Boolean = false,
        wholeMessageFilter: (String) -> String = { it },
    ) = StreamingTtsCoordinator(
        segmenter = StreamingSpeechSegmenter(
            readQuotedOnly = readQuotedOnly,
            skipBrackets = skipBrackets,
        ),
        sink = sink,
        wholeMessageFilter = wholeMessageFilter,
    )

    private fun tick(
        conversation: String = "c1",
        user: String? = "u1",
        assistant: String? = null,
        text: String = "",
        generating: Boolean = false,
        voice: Boolean = false,
    ) = StreamingTtsTick(
        conversationId = conversation,
        userMessageId = user,
        assistantMessageId = assistant,
        assistantText = text,
        generating = generating,
        voiceSessionActive = voice,
    )

    /** The user is on an empty conversation that already shows [user] as its last message. */
    private fun enter(
        coordinator: StreamingTtsCoordinator,
        conversation: String = "c1",
        user: String? = "u1",
        assistant: String? = null,
        text: String = "",
        generating: Boolean = false,
    ) = coordinator.onTick(
        tick(conversation = conversation, user = user, assistant = assistant, text = text, generating = generating),
    )

    @Test
    fun `speaks the first finished sentence while the reply is still streaming`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "你好", generating = true))
        assertEquals(emptyList<String>(), sink.events)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "你好。世界", generating = true))
        assertEquals(listOf("begin", "append:你好。"), sink.events)
    }

    @Test
    fun `appends following sentences in order without restarting the session`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "第一句。", generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "第一句。第二句。", generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "第一句。第二句。第三句", generating = true))

        assertEquals(
            listOf("begin", "append:第一句。", "append:第二句。"),
            sink.events,
        )
    }

    @Test
    fun `flushes the trailing partial sentence and ends the session when generation finishes`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "说完了。没说完", generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "说完了。没说完", generating = false))

        assertEquals(
            listOf("begin", "append:说完了。", "append:没说完", "end"),
            sink.events,
        )
    }

    @Test
    fun `a new user message cuts the previous playback instead of queueing behind it`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "上一轮。", generating = true))
        coordinator.onTick(tick(user = "u2", assistant = "a1", text = "上一轮。", generating = true))
        coordinator.onTick(tick(user = "u2", assistant = "a2", text = "新一轮。", generating = true))

        assertEquals(
            listOf(
                "begin", "append:上一轮。",
                "stop",
                "begin", "append:新一轮。",
            ),
            sink.events,
        )
    }

    @Test
    fun `a new user message stops the previous audio even after its stream already ended`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        // The first reply finished generating, so its streaming session is closed…
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "上一轮。", generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "上一轮。", generating = false))
        // …while its queued sentences are still playing when the next turn starts.
        coordinator.onTick(tick(user = "u2", assistant = "a1", text = "上一轮。", generating = false))

        assertEquals(listOf("begin", "append:上一轮。", "end", "stop"), sink.events)
    }

    @Test
    fun `an active voice session silences auto-play and does not backfill later`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "说一句。", generating = true, voice = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "说一句。", generating = false, voice = true))
        // Leaving the voice screen must not start reading the reply that was deliberately skipped.
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "说一句。", generating = false))

        assertEquals(emptyList<String>(), sink.events)
    }

    @Test
    fun `opening the voice screen stops an ongoing read`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "说一句。", generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "说一句。", generating = true, voice = true))

        assertEquals(listOf("begin", "append:说一句。", "stop"), sink.events)
    }

    @Test
    fun `a tool round pause ends the session and resumes with the next assistant message`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "我查一下。", generating = true))
        // Waiting for tool approval: the job is idle but the turn is not over.
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "我查一下。", generating = false))
        coordinator.onTick(tick(user = "u1", assistant = "a2", text = "查到了。", generating = true))

        assertEquals(
            listOf(
                "begin", "append:我查一下。",
                "end",
                "begin", "append:查到了。",
            ),
            sink.events,
        )
    }

    @Test
    fun `a code-only reply falls back to the whole-message pass exactly once`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        val text = "```kotlin\nval x = 1\n```"
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = text, generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = text, generating = false))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "$text\n", generating = false))

        assertEquals(listOf("whole:$text"), sink.events)
    }

    @Test
    fun `the fallback honours the quoted-only filter`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink, wholeMessageFilter = { "被过滤后的文本" })
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "```\ncode\n```", generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "```\ncode\n```", generating = false))

        assertEquals(listOf("whole:被过滤后的文本"), sink.events)
    }

    @Test
    fun `quoted-only streaming speaks only the quoted lines`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink, readQuotedOnly = true)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "她笑了。「走吧。」", generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "她笑了。「走吧。」", generating = false))

        assertEquals(listOf("begin", "append:走吧。", "end"), sink.events)
    }

    @Test
    fun `close ends an open session so the worker can stop`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "说一句。", generating = true))
        coordinator.close()
        coordinator.close()

        assertEquals(listOf("begin", "append:说一句。", "end"), sink.events)
    }

    @Test
    fun `nothing is spoken for a blank assistant message`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "", generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "", generating = false))

        assertEquals(emptyList<String>(), sink.events)
    }

    @Test
    fun `opening a conversation with a finished reply stays silent`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)

        // Entry: the last reply is already on screen and generation is over.
        enter(
            coordinator,
            user = "u1",
            assistant = "a1",
            text = "这句话早就说完了。",
            generating = false,
        )
        // Any further tick of the same, untouched message must stay quiet too.
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "这句话早就说完了。", generating = false))

        assertEquals(emptyList<String>(), sink.events)
    }

    @Test
    fun `opening a conversation with a code-only reply does not trigger the fallback`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)

        coordinator.onTick(
            tick(user = "u1", assistant = "a1", text = "```kotlin\nval x = 1\n```", generating = false),
        )

        assertEquals(emptyList<String>(), sink.events)
    }

    @Test
    fun `switching conversations cuts audio that outlived its stream`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "旧会话说完了。", generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "旧会话说完了。", generating = false))
        // The stream is closed at this point while the audio queue is still playing, so a switch
        // that only looks at sessionOpen would leave the old reply talking in the new conversation.
        coordinator.onTick(
            tick(conversation = "c2", user = "u9", assistant = "a9", text = "另一个会话。", generating = false),
        )

        assertEquals(
            listOf("begin", "append:旧会话说完了。", "end", "stop"),
            sink.events,
        )
    }

    @Test
    fun `switching conversations stays silent for the conversation that gets opened`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator, conversation = "c1", user = "u1", assistant = "a1", text = "第一个会话的话。")

        coordinator.onTick(
            tick(
                conversation = "c2",
                user = "u9",
                assistant = "a9",
                text = "另一个会话说完的话。",
                generating = false,
            ),
        )

        assertEquals(emptyList<String>(), sink.events)
    }

    @Test
    fun `a reply adopted mid-stream is not replayed but the next turn is`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)

        enter(coordinator, user = "u1", assistant = "a1", text = "生成了一半", generating = true)
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "生成了一半，还得继续。", generating = true))
        assertEquals(emptyList<String>(), sink.events)

        coordinator.onTick(tick(user = "u2", assistant = "a1", text = "生成了一半，还得继续。", generating = true))
        coordinator.onTick(tick(user = "u2", assistant = "a2", text = "新一轮的话。", generating = true))

        assertEquals(listOf("stop", "begin", "append:新一轮的话。"), sink.events)
    }

    @Test
    fun `a retry of a message already on screen reads only the new text`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator, user = "u1", assistant = "a1", text = "旧内容。")
        assertEquals(emptyList<String>(), sink.events)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "旧内容。", generating = true))
        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "旧内容。新内容。", generating = true))

        assertEquals(listOf("begin", "append:新内容。"), sink.events)
    }

    @Test
    fun `an adopted empty reply that starts streaming is read`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        // Entry, generation already running but the first token has not landed yet.
        enter(coordinator, user = "u1", assistant = "a1", text = "", generating = true)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "开始了。", generating = true))

        assertEquals(listOf("begin", "append:开始了。"), sink.events)
    }

    @Test
    fun `replaying the same tick does not queue the sentence twice`() {
        val sink = RecordingSink()
        val coordinator = coordinator(sink)
        enter(coordinator)

        coordinator.onTick(tick(user = "u1", assistant = "a1", text = "一句话", generating = true))
        // The caller dedupes with distinctUntilChanged, but the coordinator must stay idempotent on
        // its own: a repeated end-of-turn tick must not append the sentence or fire the fallback
        // twice (that used to read the whole reply a second time).
        val done = tick(user = "u1", assistant = "a1", text = "一句话。", generating = false)
        coordinator.onTick(done)
        coordinator.onTick(done)
        coordinator.onTick(done)

        assertEquals(listOf("begin", "append:一句话。", "end"), sink.events)
    }
}
