package me.rerere.myagent.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Truncation continuation: a reply that ended NORMALLY but hit the provider's output cap must be
 * continued instead of handed back as if it were complete.
 *
 * The decision is deliberately separate from the transport-break continuation
 * ([shouldContinueGenerationStream]) because it has its own budget and no Throwable to classify.
 * These tests pin the provider-spelling coverage and the two guards (no output, budget spent).
 */
class GenerationTruncationContinuationTest {

    @Test
    fun `openai length is a truncation`() {
        assertTrue(isTruncatedFinishReason("length"))
    }

    @Test
    fun `anthropic max_tokens is a truncation`() {
        assertTrue(isTruncatedFinishReason("max_tokens"))
    }

    @Test
    fun `gemini MAX_TOKENS is a truncation despite its case`() {
        assertTrue(isTruncatedFinishReason("MAX_TOKENS"))
    }

    @Test
    fun `gateway incomplete is a truncation`() {
        assertTrue(isTruncatedFinishReason("incomplete"))
    }

    @Test
    fun `a normal stop is not a truncation`() {
        assertFalse(isTruncatedFinishReason("stop"))
    }

    @Test
    fun `a tool-call finish is not a truncation`() {
        assertFalse(isTruncatedFinishReason("tool_calls"))
        assertFalse(isTruncatedFinishReason("function_call"))
    }

    @Test
    fun `a missing finish reason is not a truncation`() {
        // Providers that never emit Finish cannot be judged; leaving it alone is the safe side
        // because a false positive here would re-ask the model for text it already finished.
        assertFalse(isTruncatedFinishReason(null))
    }

    @Test
    fun `truncated reply with output continues`() {
        assertTrue(
            shouldContinueTruncatedReply(
                finishReason = "length",
                receivedMeaningfulOutput = true,
                continuationsUsed = 0,
            )
        )
    }

    @Test
    fun `truncated reply without output is left to the failure paths`() {
        assertFalse(
            shouldContinueTruncatedReply(
                finishReason = "length",
                receivedMeaningfulOutput = false,
                continuationsUsed = 0,
            )
        )
    }

    @Test
    fun `truncation budget is spent after the configured number of continuations`() {
        assertTrue(
            shouldContinueTruncatedReply(
                finishReason = "length",
                receivedMeaningfulOutput = true,
                continuationsUsed = 1,
                maxContinuations = 2,
            )
        )
        assertFalse(
            shouldContinueTruncatedReply(
                finishReason = "length",
                receivedMeaningfulOutput = true,
                continuationsUsed = 2,
                maxContinuations = 2,
            )
        )
    }

    @Test
    fun `a negative budget disables truncation continuation`() {
        assertFalse(
            shouldContinueTruncatedReply(
                finishReason = "length",
                receivedMeaningfulOutput = true,
                continuationsUsed = 0,
                maxContinuations = -1,
            )
        )
    }

    @Test
    fun `a reply holding a completed tool call cannot seed a truncation continuation`() {
        // A truncated turn that ended on a tool call must be left to the tool loop: the call has
        // to be executed, and continuing it as text would strand it with no result.
        val withToolCall = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("partial text"),
                UIMessagePart.Tool(
                    toolCallId = "call_1",
                    toolName = "read_file",
                    input = "{}",
                ),
            ),
        )
        assertFalse(canContinueTruncatedPartial(withToolCall))
        // Sanity: the transport-break check is laxer on purpose (it only rules out a half-streamed
        // ToolCall), which is exactly why truncation needs its own predicate.
        assertTrue(canContinueFromPartial(withToolCall))
    }

    @Test
    fun `a plain-text assistant partial can seed a truncation continuation`() {
        val plain = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("the first half of the answer")),
        )
        assertTrue(canContinueTruncatedPartial(plain))
    }

    @Test
    fun `a plain-text assistant partial can seed a continuation`() {
        val plain = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("the first half of the answer")),
        )
        assertTrue(canContinueFromPartial(plain))
    }

    @Test
    fun `an empty assistant partial cannot seed a continuation`() {
        val empty = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        assertFalse(canContinueFromPartial(empty))
        assertEquals(0, empty.parts.size)
    }
}
