package me.rerere.myagent.data.trpg

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

/**
 * 跑团状态的结构化读取器：面板要画血条/钟/线索，不能复用 transformer 那套「渲染成一屏文本」
 * 的逻辑。
 *
 * 数据源只有一个：`files/plugins/.kv/trpg.json`，由 `trpg` 插件以 storage 权限写入。每个键的
 * 值都是**字符串化的 JSON**（插件对 KV 做 `JSON.stringify`），所以这里要二次解析。
 *
 * 读取失败一律返回 null / 空列表，从不抛：面板是只读旁路，插件没写状态时它就该安静地空着，
 * 而不是让整个聊天页崩掉。
 */
data class TrpgBar(val cur: Int, val max: Int) {
    val ratio: Float get() = if (max <= 0) 0f else (cur.toFloat() / max).coerceIn(0f, 1f)
}

data class TrpgSheet(
    val name: String,
    val system: String?,
    val hp: TrpgBar?,
    val mp: TrpgBar?,
    val san: TrpgBar?,
    val luck: Int?,
    val status: List<String>,
    val items: List<String>,
    val notes: String?,
    val attrs: List<Pair<String, Int>>,
    val skills: List<Pair<String, Int>>,
)

data class TrpgClock(val name: String, val value: Int, val max: Int) {
    val isFull: Boolean get() = max > 0 && value >= max
    val ratio: Float get() = if (max <= 0) 0f else (value.toFloat() / max).coerceIn(0f, 1f)
}

data class TrpgScene(
    val campaign: String?,
    val act: Int?,
    val location: String?,
    val time: String?,
    val npcs: List<String>,
    val clues: List<String>,
    val facts: List<String>,
)

/** 掷骰日志的一行，字段名跟着插件走（CoC 有 level，DnD 有 verdict）。 */
data class TrpgRollEntry(
    val system: String?,
    val label: String?,
    val roll: Int?,
    val total: Int?,
    val target: Int?,
    val dc: Int?,
    val level: String?,
    val at: Long?,
)

data class TrpgSnapshot(
    val scene: TrpgScene?,
    val sheets: List<TrpgSheet>,
    val clocks: List<TrpgClock>,
    val rolls: List<TrpgRollEntry>,
) {
    val isEmpty: Boolean
        get() = scene == null && sheets.isEmpty() && clocks.isEmpty() && rolls.isEmpty()
}

object TrpgStateReader {
    const val PLUGIN_ID = "trpg"
    const val KV_DIR = ".kv"

    private val lenientJson = Json { ignoreUnknownKeys = true }

    fun kvFile(filesDir: File): File =
        File(File(File(filesDir, "plugins"), KV_DIR), "$PLUGIN_ID.json")

    /** 读设备上的状态；文件不存在或损坏都返回 null（面板据此显示空态）。 */
    fun read(filesDir: File, namespace: String? = null): TrpgSnapshot? =
        kvFile(filesDir).takeIf { it.isFile }?.let { file ->
            runCatching { parse(file.readText(), namespace) }.getOrNull()
        }

    /** 纯函数：KV 文件全文 → 快照。便于单测，不碰文件系统。 */
    internal fun parse(kvText: String, namespace: String? = null): TrpgSnapshot? {
        val kv = runCatching { lenientJson.parseToJsonElement(kvText).jsonObjectOrNull }.getOrNull()
            ?: return null

        fun raw(key: String): String? =
            (kv[me.rerere.myagent.plugin.PluginKvScope.key(namespace, key)] as? JsonPrimitive)
                ?.contentOrNull
                ?.takeIf { it.isNotBlank() }

        val sceneObj = raw("trpg.scene")?.let { decodeObject(it) }
        val scene = sceneObj?.let(::toScene)
        val clocks = sceneObj?.get("clocks")?.let(::toClocks).orEmpty()
        val sheets = raw("trpg.sheets")?.let { decodeObject(it) }
            ?.map { (name, value) -> (value as? JsonObject)?.let { toSheet(name, it) } }
            ?.filterNotNull()
            ?.sortedBy { it.name }
            .orEmpty()
        val rolls = raw("trpg.rolls")?.let { text ->
            runCatching { lenientJson.parseToJsonElement(text).jsonArrayOrNull }.getOrNull()
        }?.mapNotNull { (it as? JsonObject)?.let(::toRoll) }.orEmpty()

        return TrpgSnapshot(scene = scene, sheets = sheets, clocks = clocks, rolls = rolls)
    }

    private fun decodeObject(text: String): JsonObject? =
        runCatching { lenientJson.parseToJsonElement(text).jsonObjectOrNull }.getOrNull()

    private fun toScene(obj: JsonObject): TrpgScene = TrpgScene(
        campaign = obj.str("campaign"),
        act = obj.num("act")?.takeIf { it > 0 }?.toInt(),
        location = obj.str("location"),
        time = obj.str("time"),
        npcs = obj.strings("npcs"),
        clues = obj.strings("clues"),
        facts = obj.factsCompat(),
    )

    private fun toClocks(value: JsonElement): List<TrpgClock> {
        val obj = value as? JsonObject ?: return emptyList()
        return obj.mapNotNull { (name, entry) ->
            val o = entry as? JsonObject ?: return@mapNotNull null
            TrpgClock(
                name = name,
                value = o.num("value")?.toInt() ?: 0,
                max = o.num("max")?.toInt() ?: 6,
            )
        }
    }

    private fun toSheet(name: String, obj: JsonObject): TrpgSheet = TrpgSheet(
        name = name,
        system = obj.str("system"),
        hp = obj.bar("hp"),
        mp = obj.bar("mp"),
        san = obj.bar("san"),
        luck = obj.num("luck")?.toInt(),
        status = obj.strings("status"),
        items = obj.strings("items"),
        notes = obj.str("notes"),
        attrs = obj.numberMap("attrs"),
        skills = obj.numberMap("skills"),
    )

    private fun toRoll(obj: JsonObject): TrpgRollEntry = TrpgRollEntry(
        system = obj.str("system"),
        label = obj.str("label"),
        roll = obj.num("roll")?.toInt(),
        total = obj.num("total")?.toInt(),
        target = obj.num("target")?.toInt(),
        dc = obj.num("dc")?.toInt(),
        level = obj.str("level") ?: obj.str("verdict"),
        at = obj.num("at")?.toLong(),
    )
}

private val JsonElement.jsonObjectOrNull: JsonObject?
    get() = this as? JsonObject

private val JsonElement.jsonArrayOrNull: JsonArray?
    get() = this as? JsonArray

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.num(key: String): Double? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

private fun JsonObject.bar(key: String): TrpgBar? {
    val o = this[key] as? JsonObject ?: return null
    val cur = o.num("cur")?.toInt() ?: return null
    val max = o.num("max")?.toInt() ?: return null
    return TrpgBar(cur = cur, max = max)
}

private fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

private fun JsonObject.numberMap(key: String): List<Pair<String, Int>> =
    (this[key] as? JsonObject)?.mapNotNull { (name, value) ->
        (value as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toInt()?.let { name to it }
    }.orEmpty()

/** facts 既可能是 `[{text:…}]`，也可能是纯字符串数组（老状态）。 */
private fun JsonObject.factsCompat(): List<String> = strings("facts").ifEmpty {
    (this["facts"] as? JsonArray)?.mapNotNull { entry ->
        when (entry) {
            is JsonObject -> (entry["text"] as? JsonPrimitive)?.contentOrNull
            is JsonPrimitive -> entry.contentOrNull
            else -> null
        }
    }.orEmpty()
}
