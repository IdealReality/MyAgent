package me.rerere.myagent.data.behavior

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 行为流的**注入**格式（混合模式里的「最近 N 条」部分）。
 *
 * 只放最近 3 条一行式摘要，正文一律留给 `behavior_recall` 工具按需取——
 * 与 L1 的零注入原则一致：常驻上下文里多一行，就少一行的注意力预算。
 */
object BehaviorPrompt {

    const val DEFAULT_RECENT = 3

    private val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US)

    fun build(hits: List<BehaviorHit>, limit: Int = DEFAULT_RECENT): String {
        if (hits.isEmpty()) return ""
        val lines = hits.take(limit).map { hit -> "- ${line(hit.event)}" }
        return buildString {
            appendLine()
            appendLine("## 近期行为（自动记录：你或用户之前做过什么；更多细节用 behavior_recall 查）")
            lines.forEach { appendLine(it) }
        }.trimEnd()
    }

    /** 单条事件的紧凑一行（记忆页与工具输出共用同一格式；中性措辞，不依赖 UI 语言）。 */
    fun line(event: BehaviorEvent): String {
        val whenText = stamp.format(Date(event.ts))
        val who = when (event.source) {
            BehaviorEvent.SOURCE_AGENT -> "agent"
            else -> "user"
        }
        val what = when (event.kind) {
            BehaviorEvent.KIND_TOOL -> "tool ${event.action}"
            BehaviorEvent.KIND_SETTING -> "setting ${event.action}"
            else -> "page ${event.action}"
        }
        val target = event.target.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
        val status = if (event.ok) "" else " (failed)"
        return "$whenText $who $what$target$status"
    }

    /** 记忆页/工具：带 scope 与细节的完整一行。 */
    fun detailLine(hit: BehaviorHit): String {
        val scopeLabel = if (hit.scope == me.rerere.myagent.data.memory.AssistantMemoryStore.GLOBAL_SCOPE_ID) "shared" else "self"
        val event = hit.event
        val detail = event.detail.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        return "[${event.id}] ${line(event)} (scope=$scopeLabel)$detail"
    }
}
