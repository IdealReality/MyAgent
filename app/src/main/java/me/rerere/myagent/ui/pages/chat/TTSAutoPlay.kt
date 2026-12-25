package me.rerere.myagent.ui.pages.chat

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onEach
import me.rerere.ai.core.MessageRole
import me.rerere.myagent.data.datastore.Settings
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.ui.context.LocalTTSState
import me.rerere.myagent.utils.extractQuotedContentAsText
import me.rerere.myagent.utils.removeBracketedContent
import me.rerere.tts.controller.StreamingSpeechSegmenter

/**
 * Auto-play TTS for the active conversation.
 *
 * Two modes, chosen by `displaySetting.ttsStreamWhileGenerating`:
 *  - streaming: the assistant text is segmented as it arrives and every finished sentence is
 *    queued immediately, so speech starts on the first sentence instead of after the reply
 *    completes. The trailing partial sentence is flushed when generation ends.
 *  - whole-message (legacy): nothing is spoken until the generation finishes.
 *
 * Both modes keep honouring the "read quoted content only" / "skip bracketed content" settings;
 * this file only wires the conversation to [StreamingTtsCoordinator], which owns the decisions.
 */
private const val TAG = "TTSAutoPlay"

@Composable
fun TTSAutoPlay(vm: ChatVM, setting: Settings, conversation: Conversation) {
    val tts = LocalTTSState.current
    val currentConversation by rememberUpdatedState(conversation)
    val conversationJob by vm.conversationJob.collectAsStateWithLifecycle()

    val display = setting.displaySetting
    val autoPlay = display.autoPlayTTSAfterGeneration
    val streamingEnabled = autoPlay && display.ttsStreamWhileGenerating
    val readQuotedOnly = display.ttsOnlyReadQuoted
    val skipBrackets = display.ttsOnlyReadOutsideBrackets
    val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()

    LaunchedEffect(autoPlay, streamingEnabled, readQuotedOnly, skipBrackets) {
        Log.d(
            TAG,
            "effect start: autoPlay=$autoPlay streaming=$streamingEnabled " +
                "quotedOnly=$readQuotedOnly skipBrackets=$skipBrackets",
        )
        // Master switch, for both modes. The streaming path used to be the only one gated on it,
        // so turning auto-play off still left the whole-message pass reading replies aloud.
        if (!autoPlay) return@LaunchedEffect
        var lastLoggedKey: String? = null
        val wholeMessage: (String) -> String = { text -> applyTtsFilters(text, readQuotedOnly, skipBrackets) }

        if (!streamingEnabled) {
            // Legacy: speak the finished message as one go.
            vm.generationDoneFlow.collect { conversationId ->
                if (conversationId != currentConversation.id) return@collect
                // The voice screen owns the speaker; the streaming path already defers to it, and
                // the whole-message path used to talk straight over an active voice session.
                if (vm.voiceSession.state.value.isActive) return@collect
                val lastMessage = currentConversation.currentMessages.lastOrNull() ?: return@collect
                if (lastMessage.role != MessageRole.ASSISTANT) return@collect
                val text = wholeMessage(lastMessage.toText())
                if (text.isNotBlank()) {
                    Log.d(TAG, "whole-message speak: ${text.length} chars")
                    tts.speak(text)
                }
            }
            return@LaunchedEffect
        }

        val coordinator = StreamingTtsCoordinator(
            segmenter = StreamingSpeechSegmenter(
                readQuotedOnly = readQuotedOnly,
                skipBrackets = skipBrackets,
            ),
            sink = object : StreamingTtsCoordinator.TtsSink {
                override fun beginStream() {
                    Log.d(TAG, "beginStream")
                    tts.beginStream()
                }

                override fun appendStream(text: String) {
                    Log.d(TAG, "append:${text.take(24)}")
                    tts.appendStream(text)
                }

                override fun endStream() {
                    Log.d(TAG, "endStream")
                    tts.endStream()
                }

                override fun stop() {
                    Log.d(TAG, "stop")
                    tts.stop()
                }

                override fun speakWhole(text: String) {
                    Log.d(TAG, "whole:${text.length} chars")
                    tts.speak(text)
                }
            },
            wholeMessageFilter = wholeMessage,
        )

        try {
            snapshotFlow {
                val nodes = currentConversation.messageNodes
                val lastMessage = runCatching { nodes.lastOrNull()?.currentMessage }.getOrNull()
                val lastUser = nodes.asReversed().firstNotNullOfOrNull { node ->
                    runCatching { node.currentMessage }.getOrNull()
                        ?.takeIf { it.role == MessageRole.USER }
                }
                StreamingTtsTick(
                    // Auto-play follows the generation in front of the user, not the conversation
                    // becoming visible: opening a chat with an old reply must stay silent.
                    conversationId = currentConversation.id.toString(),
                    userMessageId = lastUser?.id?.toString(),
                    assistantMessageId = lastMessage
                        ?.takeIf { it.role == MessageRole.ASSISTANT }
                        ?.id?.toString(),
                    assistantText = lastMessage
                        ?.takeIf { it.role == MessageRole.ASSISTANT }
                        ?.toText()
                        .orEmpty(),
                    generating = conversationJob?.isActive == true,
                    voiceSessionActive = voiceState.isActive,
                )
            }.distinctUntilChanged()
                .onEach { tick ->
                    // Only the fields the coordinator keys on: this stays a handful of lines per
                    // turn instead of one per token.
                    val key = "${tick.userMessageId}|${tick.assistantMessageId}|${tick.generating}"
                    if (key != lastLoggedKey) {
                        lastLoggedKey = key
                        Log.d(
                            TAG,
                            "tick u=${tick.userMessageId} a=${tick.assistantMessageId} " +
                                "len=${tick.assistantText.length} gen=${tick.generating}",
                        )
                    }
                }
                .collect(coordinator::onTick)
        } finally {
            coordinator.close()
        }
    }
}

/** Applies the "read quoted content only" / "skip bracketed content" settings to a whole message. */
private fun applyTtsFilters(
    text: String,
    readQuotedOnly: Boolean,
    skipBrackets: Boolean,
): String {
    var result = text
    if (readQuotedOnly) {
        result = result.extractQuotedContentAsText() ?: result
    }
    if (skipBrackets) {
        result = result.removeBracketedContent() ?: result
    }
    return result
}
