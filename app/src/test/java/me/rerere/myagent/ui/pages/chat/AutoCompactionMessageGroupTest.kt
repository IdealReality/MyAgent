package me.rerere.myagent.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AutoCompactionMessageGroupTest {

    /**
     * The streaming hot path replaces `Conversation` once per token. A single-node group is the
     * common case and must hand the node's own message to the renderer unchanged: a `copy()`
     * here gave every visible card a new identity on every token, so LazyColumn could not skip
     * any of them and markdown/table work re-ran for the whole visible history.
     */
    @Test
    fun `single node group reuses the node message instance`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("hello")),
        )
        val groups = listOf(MessageNode.of(message)).groupAutomaticCompactionMessages()

        assertEquals(1, groups.size)
        assertSame(message, groups.single().displayMessage)
    }
}
