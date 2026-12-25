package me.rerere.myagent.data.behavior

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.util.redactSecrets
import me.rerere.myagent.data.datastore.Settings
import me.rerere.myagent.data.memory.AssistantMemoryEngine
import me.rerere.myagent.data.memory.AssistantMemoryStore
import me.rerere.myagent.data.memory.MemLog
import me.rerere.myagent.data.memory.MemoryScopeResolver
import me.rerere.myagent.data.model.Assistant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * 行为记忆 · 记录器（Koin 单例）。
 *
 * 三个来源，统一成一条按时间排序的行为流：
 *  - [recordToolCall]   助手在这一轮里执行过的工具（成功/失败都记）
 *  - [recordSettingsChange] 用户在设置里改了哪些项（只记顶层 key 与旧→新摘要，值会脱敏截断）
 *  - [recordPageVisit]  用户进过哪个页面（写共用 scope，所有助手可见）
 *
 * 纪律：
 *  - **绝不影响主流程**：所有落盘在自己的 IO scope 里 fire-and-forget，异常吞掉只打日志。
 *  - **去重节流**：同一条（来源+类别+动作+摘要）在 [DEDUPE_WINDOW_MS] 内只记一次，
 *    否则只读工具的轮询会把行为流写成同一行的回声。
 *  - **脱敏**：工具参数先过 `redactSecrets`，设置值里 key/token/password 一类整体记 `***`。
 */
class BehaviorRecorder(
    private val engine: AssistantMemoryEngine,
) {
    companion object {
        private const val TAG = "BehaviorRecorder"
        const val DEDUPE_WINDOW_MS = 30_000L
        const val PAGE_DEDUPE_WINDOW_MS = 10 * 60_000L
        private const val MAX_TARGET_CHARS = 80
        private const val MAX_DETAIL_CHARS = 160
        /** 一次 settings 更新最多记几条，避免「恢复全部设置」这类操作刷出几百行。 */
        private const val MAX_SETTING_EVENTS_PER_UPDATE = 5

        // encodeDefaults=true：diff 必须看到「两侧都有这个 key」，
        // 否则默认值一侧会被省略、被误判成 null（显示成 ∅）。
        private val diffJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** 一条设置变更：顶层 key + 可读摘要（对象会下钻一层列出真正变了的子字段）。 */
        data class SettingChange(val key: String, val summary: String)

        /** 顶层 key 的旧→新摘要；纯函数，可单测。 */
        fun diffSettings(before: Settings, after: Settings): List<SettingChange> {
            val a = diffJson.encodeToJsonElement(Settings.serializer(), before).jsonObject
            val b = diffJson.encodeToJsonElement(Settings.serializer(), after).jsonObject
            val out = mutableListOf<SettingChange>()
            val keys = a.keys + b.keys
            for (key in keys.sorted()) {
                val left = a[key]
                val right = b[key]
                if (left == right) continue
                out += SettingChange(key, describeChange(left, right))
            }
            return out
        }

        /**
         * 对象值下钻一层：`displaySetting` 变更记成「liquidGlass true → false」，
         * 否则行为流里只剩「object(58) → object(58)」，等于没记。子字段超过 3 个就退回形状摘要。
         */
        private fun describeChange(left: JsonElement?, right: JsonElement?): String {
            if (left is JsonObject && right is JsonObject) {
                val changed = (left.keys + right.keys)
                    .filter { left[it] != right[it] }
                    .sorted()
                if (changed.isNotEmpty() && changed.size <= 3) {
                    return changed.joinToString("; ") { child ->
                        "$child ${summarize(left[child])} → ${summarize(right[child])}"
                    }
                }
            }
            return "${summarize(left)} → ${summarize(right)}"
        }

        private fun summarize(value: JsonElement?): String {
            if (value == null) return "∅"
            val masked = runCatching { redactSecrets(value) }.getOrDefault(value)
            if (masked is JsonPrimitive) return compactStatic(masked.content, 40)
            // 对象/数组：只描述形状，避免把整块设置抄进行为流
            return when (masked) {
                is JsonObject -> "object(${masked.size})"
                is kotlinx.serialization.json.JsonArray -> "array(${masked.size})"
                else -> "?"
            }
        }

        private fun compactStatic(text: String, max: Int): String {
            val single = text.replace(Regex("\\s+"), " ").trim()
            return if (single.length <= max) single else single.take(max - 1) + "…"
        }
    }

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastSeen = ConcurrentHashMap<String, Long>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    // ---------- 助手行为 ----------

    fun recordToolCall(
        assistant: Assistant,
        toolName: String,
        argsJson: String?,
        resultText: String?,
        ok: Boolean,
        conversationId: String,
    ) {
        if (!assistant.enableMemory) return
        val scopeId = runCatching { MemoryScopeResolver.scopesOf(assistant).write }
            .getOrDefault(AssistantMemoryStore.GLOBAL_SCOPE_ID)
        val args = runCatching {
            argsJson?.takeIf { it.isNotBlank() }?.let { json.parseToJsonElement(it) }
        }.getOrNull()
        val safeArgs = args?.let { runCatching { redactSecrets(it) }.getOrDefault(it) }
        val target = targetFromArgs(safeArgs)
        val detail = if (ok) {
            flattened(compact(safeArgs?.toString().orEmpty(), 120))
        } else {
            flattened(compact(resultText.orEmpty(), MAX_DETAIL_CHARS))
        }
        val event = BehaviorEvent(
            id = nextId(),
            ts = System.currentTimeMillis(),
            source = BehaviorEvent.SOURCE_AGENT,
            kind = BehaviorEvent.KIND_TOOL,
            action = toolName,
            target = target,
            detail = detail,
            ok = ok,
            conversationId = conversationId,
        )
        if (shouldEmit(scopeId, event, DEDUPE_WINDOW_MS)) {
            io.launch { runCatching { engine.behaviorStore.append(scopeId, event) } }
        }
    }

    // ---------- 设置变更 ----------

    /**
     * 设置写入的单一钩子（[SettingsStore.updateInternal] 调用）。
     * 只做顶层字段 diff：Settings 的每个顶层 key 通常是「一块设置」，逐字段展开既慢又吵。
     */
    fun recordSettingsChange(before: Settings, after: Settings) {
        if (before.init || after.init) return
        io.launch {
            runCatching {
                val changes = diffSettings(before, after)
                if (changes.isEmpty()) return@runCatching
                val scopeId = AssistantMemoryStore.GLOBAL_SCOPE_ID
                changes.take(MAX_SETTING_EVENTS_PER_UPDATE).forEach { change ->
                    val event = BehaviorEvent(
                        id = nextId(),
                        ts = System.currentTimeMillis(),
                        source = BehaviorEvent.SOURCE_UI,
                        kind = BehaviorEvent.KIND_SETTING,
                        action = change.key,
                        target = change.summary,
                    )
                    if (shouldEmit(scopeId, event, 0L)) {
                        engine.behaviorStore.append(scopeId, event)
                    }
                }
            }.onFailure { MemLog.w(TAG, "recordSettingsChange failed: ${it.message}") }
        }
    }

    /** 顶层 key 的旧→新摘要；纯函数实现在 [diffSettings]（companion）。 */


    // ---------- 页面访问 ----------

    fun recordPageVisit(screenName: String) {
        if (screenName.isBlank()) return
        val scopeId = AssistantMemoryStore.GLOBAL_SCOPE_ID
        val event = BehaviorEvent(
            id = nextId(),
            ts = System.currentTimeMillis(),
            source = BehaviorEvent.SOURCE_UI,
            kind = BehaviorEvent.KIND_PAGE,
            action = screenName,
        )
        if (shouldEmit(scopeId, event, PAGE_DEDUPE_WINDOW_MS)) {
            io.launch { runCatching { engine.behaviorStore.append(scopeId, event) } }
        }
    }

    // ---------- helpers ----------

    private fun shouldEmit(scopeId: String, event: BehaviorEvent, windowMs: Long): Boolean {
        val key = listOf(scopeId, event.source, event.kind, event.action, event.detail).joinToString("|")
        val now = System.currentTimeMillis()
        val previous = lastSeen[key]
        if (previous != null && now - previous < windowMs) return false
        lastSeen[key] = now
        if (lastSeen.size > 512) {
            lastSeen.entries.removeIf { now - it.value > 60 * 60_000L }
        }
        return true
    }

    private fun nextId(): String {
        val suffix = Random.nextInt(0x1000, 0xFFFF).toString(16)
        return "b-${System.currentTimeMillis()}-$suffix"
    }

    /** 工具参数里的「关键对象」：优先取路径/URL/查询词一类字段。 */
    private fun targetFromArgs(args: JsonElement?): String {
        val obj = args as? JsonObject ?: return ""
        val preferred = listOf(
            "path", "file", "file_path", "filename", "dir", "cwd",
            "url", "query", "q", "name", "id", "key", "command", "cmd", "screen",
        )
        for (key in preferred) {
            val value = obj[key]?.jsonPrimitive?.contentOrNull ?: continue
            if (value.isNotBlank()) return compact(value, MAX_TARGET_CHARS)
        }
        return ""
    }

    private fun compact(text: String, max: Int): String {
        val single = text.replace(Regex("\\s+"), " ").trim()
        return if (single.length <= max) single else single.take(max - 1) + "…"
    }

    private fun flattened(text: String): String = compact(text, MAX_DETAIL_CHARS)
}
