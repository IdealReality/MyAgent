package me.rerere.myagent.data.ai.transformers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessage
import java.io.File

/**
 * Injects a compact, read-only snapshot of the tabletop state that the `trpg` plugin keeps
 * in its key/value store (`files/plugins/.kv/trpg.json`).
 *
 * Why this exists at all: the plugin is the only writer of HP/SAN/clue/clock state, but the
 * model can only see that state when it calls `trpg_sheet` / `trpg_scene`. In a long session
 * it forgets to, and then narrates a character at full health who is at 3/12. Putting the
 * numbers in front of it every turn — in the *volatile* prompt section, so the stable prefix
 * still caches — is the difference between "state that exists" and "state that is used".
 *
 * Zero-noise by construction: nothing is injected unless the assistant opted in AND the
 * plugin has actually written state. A session that never started costs nothing.
 *
 * The block is marked clearly as a device-side snapshot and tells the model not to echo it;
 * models otherwise copy structured annotations straight into their prose.
 */
class TrpgStateReminderTransformer(
    private val pluginsDir: File,
    private val maxChars: Int = DEFAULT_MAX_CHARS,
) : InputMessageTransformer {

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (!ctx.assistant.trpgStateInjection) {
            // 关掉跑团模式时工具面里没有 trpg_*，但提示词可能仍在要求调用它们。
            // 这是静默失效：模型只能编点数，而聊天记录看起来完全正常。
            return trpgPromptMismatchReminder(ctx.assistant.systemPrompt)
                ?.let { injectContextReminder(messages, it) }
                ?: messages
        }
        // 每个助手一份跑团状态：KV 键按 assistant:<id> 分区，主助手/其他跑团助手互不可见。
        val namespace = me.rerere.myagent.plugin.PluginKvScope.assistant(ctx.assistant.id)
        val kvFile = File(File(pluginsDir, KV_DIR_NAME), "$DEFAULT_PLUGIN_ID.json")
        // 一次性把升级前的「全局」状态归到这个助手名下（幂等）。放在注入前：本轮的工具调用
        // 会写分区键，晚于这里的迁移就会读不到旧状态。每轮只判断一次，避免重复读文件——
        // 迁移成功后同一进程内不再尝试。
        if (adoptedScopes.add(kvFile.absolutePath + '\u0000' + namespace)) {
            adoptUnscopedTrpgState(kvFile, namespace)
        }
        val block = buildTrpgStateBlock(
            kvFile = kvFile,
            maxChars = maxChars,
            namespace = namespace,
        ) ?: return messages
        return injectContextReminder(messages, block)
    }

    companion object {
        const val DEFAULT_PLUGIN_ID = "trpg"
        const val KV_DIR_NAME = ".kv"
        /** Roughly 300 CJK characters — one screen, and cheap against a cached prefix. */
        const val DEFAULT_MAX_CHARS = 1200
    }
}

private val lenientJson = Json { ignoreUnknownKeys = true }

/**
 * Pure function over the plugin's KV file: returns the reminder block, or null when there is
 * no tabletop state worth injecting. Kept file-based (not store-based) so the transformer
 * needs no dependency on the plugin registry and can run on any dispatcher.
 */
/**
 * 进程内已完成迁移的「文件 + 分区」组合。迁移本身幂等，这一层只是为了每轮不再读一次文件。
 */
private val adoptedScopes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

/**
 * 把升级前那份「全局」跑团状态一次性归到 [namespace] 名下，返回迁移的键数。
 *
 * 规则是「第一个来认领的助手拿走」：旧数据只有一份，复制给每个助手等于保留串台。
 * 幂等——目标分区已有任何键时什么都不做；写盘用临时文件 + rename，避免半写。
 */
internal fun adoptUnscopedTrpgState(kvFile: File, namespace: String?): Int {
    if (namespace.isNullOrBlank() || !kvFile.isFile) return 0
    val obj = runCatching { lenientJson.parseToJsonElement(kvFile.readText()).jsonObject }
        .getOrNull() ?: return 0
    val sep = me.rerere.myagent.plugin.PluginKvScope.SEPARATOR
    val legacy = obj.keys.filter { sep !in it }
    if (legacy.isEmpty()) return 0
    val prefix = "$namespace$sep"
    if (obj.keys.any { it.startsWith(prefix) }) return 0

    val out = obj.toMutableMap()
    legacy.forEach { key ->
        out["$prefix$key"] = obj.getValue(key)
        out.remove(key)
    }
    val tmp = File(kvFile.parentFile, "${kvFile.name}.tmp")
    return runCatching {
        tmp.writeText(
            lenientJson.encodeToString(
                kotlinx.serialization.json.JsonObject.serializer(),
                kotlinx.serialization.json.JsonObject(out),
            ),
        )
        // Windows 上 File.renameTo 不能覆盖已存在的目标文件，用 Files.move(REPLACE_EXISTING)。
        java.nio.file.Files.move(
            tmp.toPath(),
            kvFile.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )
        legacy.size
    }.getOrElse {
        tmp.delete()
        0
    }
}

internal fun buildTrpgStateBlock(kvFile: File, maxChars: Int, namespace: String? = null): String? {
    if (!kvFile.isFile) return null
    val kv = runCatching { lenientJson.parseToJsonElement(kvFile.readText()).jsonObject }
        .getOrNull() ?: return null

    // 只认本分区的键：`assistant:<id>\u0001trpg.scene`。没有 fallback 到全局键——
    // fallback 会让两个跑团助手读到同一张角色卡，正是要修的那个 bug。
    fun raw(key: String): String? =
        (kv[me.rerere.myagent.plugin.PluginKvScope.key(namespace, key)] as? JsonPrimitive)
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }

    val scene = raw("trpg.scene")?.let { runCatching { lenientJson.parseToJsonElement(it).jsonObject }.getOrNull() }
    val sheets = raw("trpg.sheets")?.let { runCatching { lenientJson.parseToJsonElement(it).jsonObject }.getOrNull() }
    val rolls = raw("trpg.rolls")?.let { runCatching { lenientJson.parseToJsonElement(it).jsonArray }.getOrNull() }

    // Priority order, most-important-first, because the budget may cut the tail: the numbers
    // that prevent contradictions (bars, clocks, where we are) go in before the long-form
    // prose (clues, facts), which the model can always re-read with trpg_scene status.
    val lines = buildList {
        scene?.let(::renderSceneHeader)?.let(::add)
        scene?.let(::renderClockLine)?.let(::add)
        sheets?.forEach { (name, value) ->
            (value as? JsonObject)?.let { add(renderSheetLine(name, it)) }
        }
        scene?.let(::renderSceneDetail)?.let(::add)
        rolls?.lastOrNull()?.let { renderRollLine(it as? JsonObject) }?.let(::add)
    }

    if (lines.isEmpty()) return null

    val header = "<trpg_state>\n"
    val footer = "</trpg_state>\n" + SNAPSHOT_FOOTER
    val body = StringBuilder()
    var truncated = false
    for (line in lines) {
        val candidate = body.length + line.length + 2
        if (header.length + candidate + footer.length > maxChars && body.isNotEmpty()) {
            truncated = true
            break
        }
        body.append(line).append('\n')
    }
    if (truncated) {
        body.append("…（状态过长已截断，完整内容用 trpg_scene status 查看）\n")
    }
    return header + body + footer
}

private const val SNAPSHOT_FOOTER =
    "以上是设备侧的只读状态快照，用于保持前后一致：叙述与它冲突时以它为准。" +
        "需要改变 HP/SAN/线索/钟时调用 trpg_sheet / trpg_scene 落地；不要在回复里复述本块。"

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.num(key: String): Double? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

/** "场景: … | 在场: …" — short, high-value; never cut by the budget if anything survives. */
private fun renderSceneHeader(scene: JsonObject): String? {
    val parts = mutableListOf<String>()
    scene.str("campaign")?.let { parts += it }
    scene.num("act")?.takeIf { it > 0 }?.let { parts += "第${it.toInt()}幕" }
    scene.str("location")?.let { parts += "@$it" }
    scene.str("time")?.let { parts += "🕒 $it" }
    val npcs = (scene["npcs"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    if (parts.isEmpty() && npcs.isEmpty()) return null
    val line = StringBuilder()
    if (parts.isNotEmpty()) line.append("场景: ").append(parts.joinToString(" · "))
    if (npcs.isNotEmpty()) {
        if (line.isNotEmpty()) line.append(" | ")
        line.append("在场: ").append(npcs.take(6).joinToString("、"))
    }
    return line.toString()
}

/** Also short: a full clock is the one thing the model must not overlook. */
private fun renderClockLine(scene: JsonObject): String? {
    val clocks = scene["clocks"] as? JsonObject ?: return null
    if (clocks.isEmpty()) return null
    val rendered = clocks.mapNotNull { (name, value) ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val current = obj.num("value")?.toInt() ?: 0
        val max = obj.num("max")?.toInt() ?: 6
        "$name $current/$max" + if (current >= max) "（已满）" else ""
    }
    if (rendered.isEmpty()) return null
    return "钟: " + rendered.joinToString("  ")
}

/** The long-form tail: clues and facts, the first thing to be dropped when over budget. */
private fun renderSceneDetail(scene: JsonObject): String? {
    val clues = (scene["clues"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    val facts = (scene["facts"] as? JsonArray)?.mapNotNull { entry ->
        when (entry) {
            is JsonObject -> entry.str("text")
            is JsonPrimitive -> entry.contentOrNull
            else -> null
        }
    }.orEmpty()
    val chunks = mutableListOf<String>()
    if (clues.isNotEmpty()) chunks += "线索: " + clues.takeLast(5).joinToString("；")
    if (facts.isNotEmpty()) chunks += "最近事实: " + facts.takeLast(5).joinToString("；")
    return chunks.takeIf { it.isNotEmpty() }?.joinToString(" | ")
}

private fun renderSheetLine(name: String, sheet: JsonObject): String {
    val stats = mutableListOf<String>()
    listOf("hp", "mp", "san").forEach { key ->
        val bar = sheet[key] as? JsonObject ?: return@forEach
        val cur = bar.num("cur")?.toInt() ?: return@forEach
        val max = bar.num("max")?.toInt() ?: return@forEach
        stats += "${key.uppercase()} $cur/$max"
    }
    sheet.num("luck")?.let { stats += "LUCK ${it.toInt()}" }
    val status = (sheet["status"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    val items = (sheet["items"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

    val line = StringBuilder(name)
    if (stats.isNotEmpty()) line.append(": ").append(stats.joinToString(" "))
    if (status.isNotEmpty()) line.append(" | 状态: ").append(status.joinToString("、"))
    if (items.isNotEmpty()) {
        line.append(" | 物品: ").append(
            items.take(6).joinToString("、") + if (items.size > 6) " 等${items.size}件" else ""
        )
    }
    return line.toString()
}

private val TRPG_TOOL_NAME_RE = Regex("""\btrpg_(dice|sheet|scene|save)\b""")

/**
 * 提示词与开关不一致时的兜底提醒（纯函数，便于单测）。
 *
 * [me.rerere.myagent.data.model.Assistant.trpgStateInjection] 同时决定状态快照注入**和**
 * `trpg_*` 工具面（见 `PluginToolVisibility`），所以「提示词要求调用 trpg_dice、开关却关着」
 * 是一种静默失效：工具不在请求里，模型只能编点数，而聊天记录看起来完全正常。
 * 每轮多花一行 token，把这件事明确说出来，比让玩家事后发现点数对不上便宜得多。
 *
 * 只认四个精确工具名，不认 `trpg_` 前缀——用户可能在正文里写 `trpg_notes` 之类。
 */
internal fun trpgPromptMismatchReminder(systemPrompt: String): String? {
    if (systemPrompt.isBlank()) return null
    if (!TRPG_TOOL_NAME_RE.containsMatchIn(systemPrompt)) return null
    return "<trpg_setup>\n" +
        "本助手的提示词要求使用 trpg_dice / trpg_sheet / trpg_scene / trpg_save，" +
        "但「跑团状态快照」开关没开，这四个工具本轮不在工具列表里。" +
        "需要掷骰或改状态时不要编造点数：告诉玩家到「助手设置 → 高级/实验」打开「跑团状态快照」，" +
        "等他确认后再继续。\n" +
        "</trpg_setup>"
}

private fun renderRollLine(roll: JsonObject?): String? {
    if (roll == null) return null
    val label = roll.str("label") ?: "掷骰"
    val target = roll.num("target")?.toInt()
    val value = roll.num("roll")?.toInt() ?: roll.num("total")?.toInt() ?: return null
    val level = roll.str("level") ?: roll.str("verdict")
    val tail = buildString {
        if (target != null) append("目标 $target → ")
        append(value)
        if (level != null) append(" $level")
    }
    return "最近掷骰: $label $tail"
}
