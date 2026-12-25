package me.rerere.myagent.ui.pages.chat

import me.rerere.tts.controller.StreamingSpeechSegmenter

/**
 * Everything the streaming reader reacts to. Explicit (instead of reading the conversation inside
 * the collector) so the caller can drop recompositions that do not change a character of the reply.
 */
data class StreamingTtsTick(
    /**
     * Conversation the tick belongs to. A change means the screen was pointed at another
     * conversation; whatever is already on screen there was not generated in front of the user and
     * must stay silent.
     */
    val conversationId: String,
    val userMessageId: String?,
    val assistantMessageId: String?,
    val assistantText: String,
    val generating: Boolean,
    /** The voice-conversation screen owns the speaker; auto-play must stay silent. */
    val voiceSessionActive: Boolean = false,
)

/**
 * Decides *when* speech starts while an assistant message is still streaming; the caller wires the
 * decisions to a TTS controller.
 *
 * Only text this screen watched being generated is spoken. Opening a conversation that already has
 * a finished (or in-flight) reply adopts it as the baseline and stays quiet — auto-play is tied to
 * generation, not to the conversation becoming visible. The same gate covers the whole-message
 * fallback, which used to read the last reply aloud on entry.
 *
 * Kept free of Compose and Android so the whole decision table (first sentence arrives, tool round
 * pauses the job, the user sends another message, the reply turns out to be code only, an old
 * conversation is opened) is unit testable. [TTSAutoPlay] only feeds it ticks and forwards the
 * [TtsSink] calls.
 */
class StreamingTtsCoordinator(
    private val segmenter: StreamingSpeechSegmenter,
    private val sink: TtsSink,
    /** Whole-message text after the "quoted only" / "skip brackets" filters. */
    private val wholeMessageFilter: (String) -> String,
) {
    interface TtsSink {
        /** Start a streaming session; further [appendStream] calls queue up behind each other. */
        fun beginStream()

        /** Queue one finished sentence without cutting the sentence currently playing. */
        fun appendStream(text: String)

        /** No more sentences from this pass; the queue drains and playback ends. */
        fun endStream()

        /** Discard what is queued/playing (a new user turn started). */
        fun stop()

        /** Legacy single-shot playback of the finished message. */
        fun speakWhole(text: String)
    }

    private var lastConversationId: String? = null
    private var sessionOpen = false
    private var spokeAnything = false
    private var lastUserMessageId: String? = null
    private var lastAssistantMessageId: String? = null
    private var fallbackDoneForMessageId: String? = null
    private var lastGenerating = false

    /**
     * The assistant message that was on screen when a new user turn arrived. Its text was already
     * read (or deliberately cut); it must not be re-spoken just because the tick still points at it
     * until the first token of the new reply replaces it.
     */
    private var staleAssistantId: String? = null

    /**
     * Auto-play armed for the current turn. Set when the user sends something or when a reply
     * starts generating in front of the user; never set by merely opening a conversation, which is
     * what stops the old reply from being read out on entry.
     */
    private var armed = false

    /**
     * Offset inside the current assistant message where speaking starts. Non-zero only when a
     * message that was already on screen starts generating again (retry / continue): the text that
     * was there before is not read a second time.
     */
    private var speakFrom = 0

    /** Text length of the current assistant message when it was adopted as "already on screen". */
    private var adoptedLength = 0

    /**
     * This coordinator has started audio at least once. Needed when leaving a conversation: the
     * audio queue outlives its text by minutes, so `sessionOpen` is false by the time the user
     * switches away — only this flag still knows there is something to cut. It also keeps a switch
     * in a conversation this coordinator never touched from firing a pointless stop().
     */
    private var sinkStarted = false

    fun onTick(tick: StreamingTtsTick) {
        if (tick.voiceSessionActive) {
            // The voice screen owns the microphone *and* the speaker: do not talk over it, and do
            // not queue a backlog that starts blurting out the moment the user leaves the screen.
            // Disarming means this reply is not re-read later either.
            if (sessionOpen || sinkStarted) {
                sink.stop()
                sessionOpen = false
                sinkStarted = false
            }
            segmenter.reset()
            lastConversationId = tick.conversationId
            lastUserMessageId = tick.userMessageId
            lastAssistantMessageId = tick.assistantMessageId
            staleAssistantId = null
            fallbackDoneForMessageId = tick.assistantMessageId
            lastGenerating = tick.generating
            armed = false
            speakFrom = 0
            adoptedLength = tick.assistantText.length
            return
        }

        if (tick.conversationId != lastConversationId) {
            // Opening or switching a conversation: adopt what is already on screen and stay quiet.
            // Nothing here was generated in front of the user, so nothing may be spoken.
            //
            // The previous reply's audio queue keeps playing for minutes after its text stopped
            // generating, at which point sessionOpen is already false — so this stop() must not be
            // gated on it, or the old conversation keeps talking inside the new one.
            if (lastConversationId != null && sinkStarted) {
                // On the very first tick there is nothing this coordinator started; leaving it
                // alone keeps an effect restart (a settings change) from cutting the current read.
                sink.stop()
            }
            sinkStarted = false
            sessionOpen = false
            segmenter.reset()
            spokeAnything = false
            lastConversationId = tick.conversationId
            lastUserMessageId = tick.userMessageId
            lastAssistantMessageId = tick.assistantMessageId
            staleAssistantId = null
            fallbackDoneForMessageId = null
            lastGenerating = tick.generating
            armed = false
            speakFrom = 0
            adoptedLength = tick.assistantText.length
            return
        }

        val previousGenerating = lastGenerating
        lastGenerating = tick.generating

        // A new user message is a new turn (or an interjection): drop whatever is still being read
        // from the previous turn instead of queueing the new reply behind it.
        val previousUserMessageId = lastUserMessageId
        lastUserMessageId = tick.userMessageId
        if (previousUserMessageId != null && tick.userMessageId != previousUserMessageId) {
            // A new turn must cut whatever is still speaking. This is deliberately unconditional:
            // a previous streaming session is already closed the moment its text finished
            // generating, while its audio queue keeps playing for minutes. Gating on sessionOpen
            // here left the old reply talking over the new one.
            sink.stop()
            sessionOpen = false
            sinkStarted = false
            segmenter.reset()
            spokeAnything = false
            armed = true
            speakFrom = 0
            staleAssistantId = lastAssistantMessageId ?: staleAssistantId
            lastAssistantMessageId = null
            fallbackDoneForMessageId = null
        } else if (tick.generating && !previousGenerating) {
            // A generation (re)started. Retrying or continuing a message that is already on screen
            // must not read its old text again.
            armed = true
            speakFrom =
                if (tick.assistantMessageId != null && tick.assistantMessageId == lastAssistantMessageId &&
                    adoptedLength > 0
                ) {
                    tick.assistantText.length
                } else {
                    0
                }
        }

        val assistantId = tick.assistantMessageId
        val text = tick.assistantText

        if (assistantId != null && text.length < speakFrom) {
            // The message was rewritten (regenerate, edit): speak it from the top again.
            speakFrom = 0
            segmenter.reset()
        }

        if (assistantId != null && assistantId != staleAssistantId) {
            if (assistantId != lastAssistantMessageId) {
                // A message that was not on screen when we adopted the conversation: brand new
                // generation (or a tool round's next message), speak all of it.
                lastAssistantMessageId = assistantId
                segmenter.reset()
                spokeAnything = false
                speakFrom = 0
                adoptedLength = 0
                if (tick.generating) armed = true
            } else if (!armed && tick.generating && adoptedLength == 0 && text.isNotEmpty()) {
                // Adopted while still empty, now streaming: this reply is being generated here.
                armed = true
            }

            if (armed && text.isNotEmpty()) {
                val speakable = if (speakFrom == 0) text else text.substring(speakFrom)
                val segments = segmenter.feed(speakable, endOfStream = !tick.generating)
                if (segments.isNotEmpty()) {
                    if (!sessionOpen) {
                        sink.beginStream()
                        sessionOpen = true
                    }
                    sinkStarted = true
                    segments.forEach(sink::appendStream)
                    spokeAnything = true
                }
            }
        }

        if (!tick.generating) {
            if (sessionOpen) {
                sink.endStream()
                sessionOpen = false
            }
            // Nothing was speakable while streaming (reply is code-only, or "read quoted only"
            // matched nothing): fall back to the whole-message pass once per message so an enabled
            // auto-play keeps the old behaviour instead of going silent. Gated on [armed] so an
            // opened conversation does not read its last reply out loud.
            if (armed && !spokeAnything && assistantId != null &&
                assistantId != staleAssistantId &&
                assistantId != fallbackDoneForMessageId
            ) {
                fallbackDoneForMessageId = assistantId
                val whole = wholeMessageFilter(text)
                if (whole.isNotBlank()) {
                    sinkStarted = true
                    sink.speakWhole(whole)
                }
            }
        }
    }

    /** Detach (composable left): close the streaming session so the worker can finish. */
    fun close() {
        if (sessionOpen) {
            sink.endStream()
            sessionOpen = false
        }
    }
}
