package me.rerere.myagent.service

import me.rerere.ai.core.MessageRole
import me.rerere.myagent.data.ai.AssistantResolver
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.data.model.Conversation

/**
 * 同桌/群聊的发言编排（纯函数，便于单测）。
 *
 * 目标很窄：一个会话可以挂多个助手，每轮只让**一位**发言，其余角色由用户或其他轮次发声。
 * 不做「多个模型自主对话」——那会立刻变成无限自问自答，且跑团里最需要的是「我说一句、
 * KP 回一句」的节奏。
 *
 * 发言顺序的三条规则，按优先级：
 * 1. 用户消息以 `@名字` 开头 → 指定那位（发完这一轮就清掉前缀）。
 * 2. 否则自 [Conversation.assistantId] 开始轮转：上一条有作者的 assistant 消息之后的下一位。
 * 3. 没有历史 → 主助手（`assistantId`）。
 *
 * [Conversation.participantIds] 为空时本对象完全退化成「只有主助手」，与加功能前一致。
 */
object GroupChatCoordinator {

    /** 参与者，主助手永远排第一；过滤掉已被删除的 id。 */
    fun participants(conversation: Conversation, assistants: List<Assistant>): List<Assistant> {
        val ids = buildList {
            add(conversation.assistantId)
            addAll(conversation.participantIds)
        }.distinct()
        return ids.mapNotNull { AssistantResolver.byId(assistants, it) }
    }

    /** 本轮发言者；没有任何可解析的助手时返回 null（调用方回落到原来的解析）。 */
    fun speakerFor(
        conversation: Conversation,
        assistants: List<Assistant>,
        prompt: String?,
    ): Assistant? {
        val list = participants(conversation, assistants)
        if (list.isEmpty()) return null
        if (list.size == 1) return list.single()

        prompt?.let { text -> matchMention(text, list) }?.let { return it }

        val lastAuthor = conversation.currentMessages
            .lastOrNull { it.role == MessageRole.ASSISTANT && it.authorAssistantId != null }
            ?.authorAssistantId
        val lastIndex = list.indexOfFirst { it.id == lastAuthor }
        return if (lastIndex >= 0) list[(lastIndex + 1) % list.size] else list.first()
    }

    /**
     * 同桌说明。写进系统提示的易变段：告诉本轮发言者「你是谁、还有谁、不要替他们说话」。
     *
     * 其他人设只带一行摘要（首个非空正文行，截 80 字）：完整人设是对方自己的 prompt，
     * 塞进来既贵又会让模型混淆自己在扮演谁。
     */
    fun addendum(speaker: Assistant, participants: List<Assistant>): String? {
        if (participants.size <= 1) return null
        val others = participants.filter { it.id != speaker.id }
        if (others.isEmpty()) return null
        val speakerName = speaker.name.ifBlank { "主助手" }
        return buildString {
            appendLine("<group_chat>")
            appendLine("同桌模式：本对话有 ${participants.size} 位角色。这一轮你扮演「$speakerName」。")
            appendLine("其他角色（供你理解立场，不要替他们说话、不要代写他们的台词）：")
            others.forEach { other ->
                val name = other.name.ifBlank { "未命名" }
                val hint = other.systemPrompt.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                    ?.take(80)
                if (hint.isNullOrBlank()) appendLine("- $name") else appendLine("- $name：$hint")
            }
            appendLine("你的回复只写「$speakerName」的言行与世界的其余部分；其他角色会各自在后续轮次发言。")
            appendLine("用户消息行首的 `@名字` 是调度指令（决定这一轮谁回答），不是台词内容，不要复述它。")
            append("</group_chat>")
        }
    }

    private val DELIMITERS = charArrayOf('：', ':', '，', ',', '、', '；', ';', '\n', ' ')

    private fun matchMention(prompt: String, list: List<Assistant>): Assistant? {
        val candidates = list.filter { it.name.isNotBlank() }.sortedByDescending { it.name.length }
        for (assistant in candidates) {
            val head = "@${assistant.name}"
            if (!prompt.startsWith(head)) continue
            val rest = prompt.removePrefix(head)
            if (rest.isEmpty()) return assistant
            // 名字后必须跟空白或分隔符：`@凯尔森 我来` 是提及，`@凯尔森森` 不是。
            // 这里不能先 trimStart，否则空格被吃掉、下一个正文汉字会被当成名字的续写。
            val first = rest.first()
            if (first.isWhitespace() || first in DELIMITERS) return assistant
        }
        return null
    }
}
