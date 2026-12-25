package me.rerere.myagent.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Coverage for [GroupChatCoordinator]: turn order, @-mentions and the addendum.
 *
 * The regression this guards against is the one that would silently break every existing chat
 * (a conversation with `participantIds = []` must behave exactly like the single-assistant
 * app), plus the two mis-routing bugs that are easy to miss: a name prefix swallowing a longer
 * name, and rotation looping back to the same speaker twice in a row.
 */
class GroupChatCoordinatorTest {

    private fun assistant(name: String, prompt: String = "") = Assistant(name = name, systemPrompt = prompt)

    private fun conversation(
        primary: Uuid,
        participants: List<Uuid>,
        messages: List<UIMessage> = emptyList(),
    ) = Conversation(
        assistantId = primary,
        messageNodes = messages.map { MessageNode(messages = listOf(it)) },
        participantIds = participants,
    )

    private fun userMessage(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    private fun assistantMessage(text: String, author: Uuid?) =
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), authorAssistantId = author)

    @Test
    fun `single assistant conversation is unchanged`() {
        val a = assistant("主")
        val conv = conversation(a.id, emptyList())
        val participants = GroupChatCoordinator.participants(conv, listOf(a))
        assertEquals(listOf(a), participants)
        assertEquals(a, GroupChatCoordinator.speakerFor(conv, listOf(a), null))
        assertNull(GroupChatCoordinator.addendum(a, participants))
    }

    @Test
    fun `primary comes first then declared participants`() {
        val a = assistant("A")
        val b = assistant("B")
        val c = assistant("C")
        val conv = conversation(a.id, listOf(c.id, b.id))
        assertEquals(listOf(a, c, b), GroupChatCoordinator.participants(conv, listOf(a, b, c)))
    }

    @Test
    fun `rotation continues after the last author and wraps`() {
        val a = assistant("A")
        val b = assistant("B")
        val conv = conversation(a.id, listOf(b.id), listOf(userMessage("hi"), assistantMessage("...", a.id)))
        // 上一位是 A → 下一位 B
        assertEquals(b, GroupChatCoordinator.speakerFor(conv, listOf(a, b), null))

        val wrapped = conversation(
            a.id,
            listOf(b.id),
            listOf(assistantMessage("...", b.id)),
        )
        // 上一位是 B（列表末位）→ 回到 A
        assertEquals(a, GroupChatCoordinator.speakerFor(wrapped, listOf(a, b), null))
    }

    @Test
    fun `first turn goes to the primary`() {
        val a = assistant("A")
        val b = assistant("B")
        val conv = conversation(a.id, listOf(b.id))
        assertEquals(a, GroupChatCoordinator.speakerFor(conv, listOf(a, b), "随便说点什么"))
    }

    @Test
    fun `mention wins over rotation and longer names match first`() {
        val a = assistant("A")
        val kai = assistant("凯尔")
        val kaiSen = assistant("凯尔森")
        val conv = conversation(a.id, listOf(kai.id, kaiSen.id))
        val all = listOf(a, kai, kaiSen)

        assertEquals(kaiSen, GroupChatCoordinator.speakerFor(conv, all, "@凯尔森 我来"))
        assertEquals(kai, GroupChatCoordinator.speakerFor(conv, all, "@凯尔：我来"))
        // 无分隔符的 `@凯尔森` 不能被当成 `@凯尔`
        assertEquals(kaiSen, GroupChatCoordinator.speakerFor(conv, all, "@凯尔森，我来"))
    }

    @Test
    fun `addendum names the speaker and summarizes others`() {
        val a = assistant("KP", "你是这场团的主持人。\n第二行")
        val b = assistant("凯尔", "你是调查员。")
        val text = GroupChatCoordinator.addendum(a, listOf(a, b))!!
        assertTrue(text.contains("这一轮你扮演「KP」"))
        assertTrue(text.contains("- 凯尔：你是调查员。"))
        assertTrue(text.contains("不要替他们说话"))
    }

    @Test
    fun `deleted participants are filtered and single survivor speaks`() {
        val a = assistant("A")
        val b = assistant("B")
        val ghostId = Uuid.random()
        // 主助手已被删，只剩 B 在助理库里：不能崩，不能返回 null。
        val conv = conversation(ghostId, listOf(b.id))
        assertEquals(listOf(b), GroupChatCoordinator.participants(conv, listOf(a, b)))
        assertEquals(b, GroupChatCoordinator.speakerFor(conv, listOf(a, b), null))
        assertNull(GroupChatCoordinator.addendum(b, listOf(b)))
    }

    @Test
    fun `nameless assistants never match a mention`() {
        val a = assistant("A")
        val unnamed = assistant("")
        val conv = conversation(a.id, listOf(unnamed.id))
        val all = listOf(a, unnamed)
        // `@ 随便` 不该被匿名助手吞掉，回到主助手。
        assertEquals(a, GroupChatCoordinator.speakerFor(conv, all, "@ 随便"))
    }

    @Test
    fun `turn author stamps only the messages this turn produced`() {
        val a = assistant("A")
        val b = assistant("B")
        val older = assistantMessage("one", author = null)
        val produced = assistantMessage("two", author = null)
        val conv = Conversation(
            assistantId = a.id,
            messageNodes = listOf(
                MessageNode(messages = listOf(userMessage("hi"))),
                MessageNode(messages = listOf(older)),
                MessageNode(messages = listOf(produced)),
            ),
        )
        // Snapshot taken before the turn: `produced` did not exist yet.
        val before = conv.messageIdsSnapshot() - produced.id

        val stamped = conv.markTurnAuthor(b.id, before)

        assertNull(stamped.messageNodes[1].messages[0].authorAssistantId)
        assertEquals(b.id, stamped.messageNodes[2].messages[0].authorAssistantId)
        // 已经是该作者：引用不变，避免流式结束后多余的会话写盘。
        assertSame(stamped, stamped.markTurnAuthor(b.id, before))
    }

    @Test
    fun `a turn that produced nothing never relabels the previous speaker`() {
        val a = assistant("A")
        val b = assistant("B")
        val previousReply = assistantMessage("last word from A", a.id)
        val conv = Conversation(
            assistantId = a.id,
            messageNodes = listOf(MessageNode(messages = listOf(userMessage("hi")))) +
                MessageNode(messages = listOf(previousReply)),
        )

        // Failed/cancelled turn: no message id outside the snapshot exists.
        val unchanged = conv.markTurnAuthor(b.id, conv.messageIdsSnapshot())

        assertSame(unchanged, conv)
        assertEquals(
            "the failed speaker must not steal the previous reply",
            a.id,
            conv.messageNodes[1].messages[0].authorAssistantId,
        )
    }

    @Test
    fun `a new assistant version inside an existing node is stamped without changing the older version`() {
        val a = assistant("A")
        val b = assistant("B")
        val original = assistantMessage("before generation", author = null)
        val generated = assistantMessage("new generated version", author = null)
        val conv = Conversation(
            assistantId = a.id,
            messageNodes = listOf(
                MessageNode(messages = listOf(original, generated), selectIndex = 1),
            ),
        )
        val before = setOf(original.id)

        val stamped = conv.markTurnAuthor(b.id, before)

        assertEquals(b.id, stamped.messageNodes[0].messages[1].authorAssistantId)
        assertNull(
            "the older version must keep its (absent) author",
            stamped.messageNodes[0].messages[0].authorAssistantId,
        )
    }
}
