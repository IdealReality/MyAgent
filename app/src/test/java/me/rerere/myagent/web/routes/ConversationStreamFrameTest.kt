package me.rerere.myagent.web.routes

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

/**
 * The detail SSE used to convert the whole conversation to DTOs on every token and send it,
 * and it could not tell "one node changed" from "structure changed". These tests pin the frame
 * selector that replaced it: only a single-node change may be sent as a node_update, everything
 * else must be a full snapshot so the client never ends up silently stale.
 */
class ConversationStreamFrameTest {

    private val conversationId = Uuid.parse("11111111-1111-1111-1111-111111111111")
    private val assistantId = Uuid.parse("22222222-2222-2222-2222-222222222222")
    private val nodeIdA = Uuid.parse("33333333-3333-3333-3333-333333333333")
    private val nodeIdB = Uuid.parse("44444444-4444-4444-4444-444444444444")
    private val messageIdA = Uuid.parse("55555555-5555-5555-5555-555555555555")
    private val messageIdB = Uuid.parse("66666666-6666-6666-6666-666666666666")

    private fun message(id: Uuid, text: String) = UIMessage(
        id = id,
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
    )

    private fun node(id: Uuid, messageId: Uuid, text: String) = MessageNode(
        id = id,
        messages = listOf(message(messageId, text)),
        selectIndex = 0,
    )

    private fun conversation(
        nodes: List<MessageNode>,
        title: String = "conversation",
        updateAtMillis: Long = 1_000L,
    ) = Conversation(
        id = conversationId,
        assistantId = assistantId,
        title = title,
        messageNodes = nodes,
        createAt = Instant.ofEpochMilli(1L),
        updateAt = Instant.ofEpochMilli(updateAtMillis),
    )

    @Test
    fun `first frame is always a full snapshot`() {
        val current = conversation(listOf(node(nodeIdA, messageIdA, "hello")))

        val frame = conversationStreamFrame(
            previous = null,
            previousIsGenerating = false,
            current = current,
            isGenerating = false,
        )

        assertTrue(frame is ConversationStreamFrame.Snapshot)
        val snapshot = frame as ConversationStreamFrame.Snapshot
        assertEquals(conversationId.toString(), snapshot.conversation.id)
        assertEquals(1, snapshot.conversation.messages.size)
    }

    @Test
    fun `streaming text in one node becomes a single node update`() {
        val previous = conversation(listOf(node(nodeIdA, messageIdA, "hel")))
        val current = conversation(listOf(node(nodeIdA, messageIdA, "hello")), updateAtMillis = 2_000L)

        val frame = conversationStreamFrame(
            previous = previous,
            previousIsGenerating = true,
            current = current,
            isGenerating = true,
        )

        assertTrue(frame is ConversationStreamFrame.NodeUpdate)
        val update = frame as ConversationStreamFrame.NodeUpdate
        assertEquals(0, update.nodeIndex)
        assertEquals(nodeIdA.toString(), update.node.id)
        assertEquals("hello", update.node.messages.single().parts.single().let {
            (it as UIMessagePart.Text).text
        })
        assertEquals(2_000L, update.updateAt)
        assertTrue(update.isGenerating)
    }

    @Test
    fun `appending a node is an append node update`() {
        val previous = conversation(listOf(node(nodeIdA, messageIdA, "hello")))
        val current = conversation(
            listOf(
                node(nodeIdA, messageIdA, "hello"),
                node(nodeIdB, messageIdB, "hi"),
            )
        )

        val frame = conversationStreamFrame(
            previous = previous,
            previousIsGenerating = true,
            current = current,
            isGenerating = true,
        )

        assertTrue(frame is ConversationStreamFrame.NodeUpdate)
        val update = frame as ConversationStreamFrame.NodeUpdate
        assertEquals(1, update.nodeIndex)
        assertEquals(nodeIdB.toString(), update.node.id)
    }

    @Test
    fun `title change forces a snapshot`() {
        val previous = conversation(listOf(node(nodeIdA, messageIdA, "hello")), title = "old")
        val current = conversation(listOf(node(nodeIdA, messageIdA, "hello")), title = "new")

        val frame = conversationStreamFrame(
            previous = previous,
            previousIsGenerating = false,
            current = current,
            isGenerating = false,
        )

        assertTrue(frame is ConversationStreamFrame.Snapshot)
        assertEquals("new", (frame as ConversationStreamFrame.Snapshot).conversation.title)
    }

    @Test
    fun `generation state flip forces a snapshot so the composer updates`() {
        val previous = conversation(listOf(node(nodeIdA, messageIdA, "hello")))
        val current = conversation(listOf(node(nodeIdA, messageIdA, "hello")), updateAtMillis = 2_000L)

        val frame = conversationStreamFrame(
            previous = previous,
            previousIsGenerating = false,
            current = current,
            isGenerating = true,
        )

        assertTrue(frame is ConversationStreamFrame.Snapshot)
        assertTrue((frame as ConversationStreamFrame.Snapshot).conversation.isGenerating)
    }

    @Test
    fun `removing a node cannot be expressed as a node update`() {
        val previous = conversation(
            listOf(
                node(nodeIdA, messageIdA, "hello"),
                node(nodeIdB, messageIdB, "hi"),
            )
        )
        val current = conversation(listOf(node(nodeIdA, messageIdA, "hello")))

        val frame = conversationStreamFrame(
            previous = previous,
            previousIsGenerating = false,
            current = current,
            isGenerating = false,
        )

        assertTrue(frame is ConversationStreamFrame.Snapshot)
    }

    @Test
    fun `two changed nodes force a snapshot`() {
        val previous = conversation(
            listOf(
                node(nodeIdA, messageIdA, "a"),
                node(nodeIdB, messageIdB, "b"),
            )
        )
        val current = conversation(
            listOf(
                node(nodeIdA, messageIdA, "a2"),
                node(nodeIdB, messageIdB, "b2"),
            )
        )

        val frame = conversationStreamFrame(
            previous = previous,
            previousIsGenerating = true,
            current = current,
            isGenerating = true,
        )

        assertTrue(frame is ConversationStreamFrame.Snapshot)
    }

    @Test
    fun `identical content produces no frame even when updateAt moves`() {
        val nodes = listOf(node(nodeIdA, messageIdA, "hello"))
        val previous = conversation(nodes, updateAtMillis = 1_000L)
        val current = conversation(nodes, updateAtMillis = 9_000L)

        val frame = conversationStreamFrame(
            previous = previous,
            previousIsGenerating = false,
            current = current,
            isGenerating = false,
        )

        assertEquals(ConversationStreamFrame.Unchanged, frame)
    }

    @Test
    fun `a token burst is folded and keeps the newest value`() = runBlocking {
        val emitted = mutableListOf<Int>()

        flow {
            emit(1)
            emit(2)
            emit(3)
        }.coalescedFrames(intervalMillis = 10).collect { emitted += it }

        assertEquals(3, emitted.last())
        assertTrue("expected coalescing, got $emitted", emitted.size <= 2)
    }

    @Test
    fun `branch selection change is a node update`() {
        val alternate = message(messageIdB, "alternate")
        val previousNode = MessageNode(
            id = nodeIdA,
            messages = listOf(message(messageIdA, "first"), alternate),
            selectIndex = 0,
        )
        val selectedNode = previousNode.copy(selectIndex = 1)
        val previous = conversation(listOf(previousNode))
        val current = conversation(listOf(selectedNode))

        val frame = conversationStreamFrame(
            previous = previous,
            previousIsGenerating = false,
            current = current,
            isGenerating = false,
        )

        assertTrue(frame is ConversationStreamFrame.NodeUpdate)
        val update = frame as ConversationStreamFrame.NodeUpdate
        assertEquals(1, update.node.selectIndex)
    }
}
