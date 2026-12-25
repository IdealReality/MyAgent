package me.rerere.myagent.data.behavior

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 行为记忆 · 数据模型。
 *
 * 与对话记忆（L1-L4，记「说了什么」）互补：这里记「做了什么」——
 *  - AGENT：本轮里模型调用了哪个工具、参数摘要、成功与否
 *  - UI：用户在 App 里改了哪个设置项（旧值→新值）、进过哪个页面
 *
 * 一条事件一行 JSONL，落在所属 scope 的 `behaviors/YYYY-MM.jsonl`；
 * 读取时把多个 scope（私有 + 共用）按时间合并成一条流（见 [BehaviorStore.read]）。
 */
@Serializable
data class BehaviorEvent(
    /** `b-<epochMs>-<短随机>` */
    val id: String,
    val ts: Long,
    /** [SOURCE_AGENT] 或 [SOURCE_UI] */
    val source: String,
    /** [KIND_TOOL] / [KIND_SETTING] / [KIND_PAGE] */
    val kind: String,
    /** 工具名 / 设置项 key / 页面名 */
    val action: String,
    /** 涉及的对象：文件路径、URL、助手名、设置的旧→新摘要 */
    val target: String = "",
    /** 参数摘要或失败原因（已脱敏、已截断） */
    val detail: String = "",
    val ok: Boolean = true,
    val conversationId: String = "",
) {
    companion object {
        const val SOURCE_AGENT = "agent"
        const val SOURCE_UI = "ui"

        const val KIND_TOOL = "tool"
        const val KIND_SETTING = "setting"
        const val KIND_PAGE = "page"
    }
}

/** 一条事件 + 它所在的 scope（私有 `a-…` / 共用 `__global__`）。 */
data class BehaviorHit(
    val scope: String,
    val event: BehaviorEvent,
)

/** JSONL 编解码（解析失败一律当脏行丢弃，不抛错）。 */
object BehaviorCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun encode(event: BehaviorEvent): String =
        json.encodeToString(BehaviorEvent.serializer(), event)

    fun parse(line: String): BehaviorEvent? =
        runCatching { json.decodeFromString(BehaviorEvent.serializer(), line) }.getOrNull()
}
