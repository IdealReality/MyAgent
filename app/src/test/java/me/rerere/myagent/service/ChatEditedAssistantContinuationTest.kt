package me.rerere.myagent.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.ai.AssistantContinuation
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * After the user hand-edits an assistant reply and asks to redo what follows, the generation is a
 * *continuation* of that finished reply, not a fresh turn: the model must be told to keep going,
 * and its output must be a NEW assistant message (a new node), never an append to the text the
 * user just wrote.
 *
 * The mode decision is pure and lives at the ChatService boundary; the merge behaviour it selects
 * lives in GenerationLoop ([AssistantContinuation.ContinueEditedAssistant] seeds a fresh assistant
 * message so StreamChunkHandler cannot merge the reply into the edited one).
 */
class ChatEditedAssistantContinuationTest {

    private fun message(role: MessageRole) = UIMessage(
        role = role,
        parts = listOf(UIMessagePart.Text("text")),
    )

    @Test
    fun `an edited assistant tail continues the assistant turn`() {
        assertEquals(
            AssistantContinuation.ContinueEditedAssistant,
            continuationAfterEditedMessage(message(MessageRole.ASSISTANT)),
        )
    }

    @Test
    fun `an edited user tail is an ordinary new turn`() {
        assertEquals(
            AssistantContinuation.None,
            continuationAfterEditedMessage(message(MessageRole.USER)),
        )
    }

    @Test
    fun `a missing tail falls back to a new turn instead of a continuation`() {
        assertEquals(AssistantContinuation.None, continuationAfterEditedMessage(null))
    }
}
