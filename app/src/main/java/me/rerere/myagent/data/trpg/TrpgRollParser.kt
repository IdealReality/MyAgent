package me.rerere.myagent.data.trpg

/**
 * 解析 `trpg_dice` 工具结果里的 `[RNG:trpg_dice]` 文本，供聊天页把它渲染成一张骰子卡片。
 *
 * 为什么要解析文本而不是让插件返回 JSON：插件工具的 output 是给模型读的**文本**（数字必须与
 * 叙述逐字一致），改成结构化会同时破坏模型可读性和 40 条掷骰日志的兼容性。这里只在 UI 侧
 * 读同一段文本，解析失败就返回 null —— 聊天页于是退回原来的折叠工具卡，绝不吞掉内容。
 *
 * 输出格式的唯一来源是 `app/src/main/assets/plugins/trpg/main.js`：
 *
 * ```
 * [RNG:trpg_dice] CoC 7e 检定 · 侦查 · 目标 55
 * 十位 [5] 个位 [3] → 53
 * 结果：困难成功（极难≤11 困难≤27 普通≤55 大失败=100）
 * 来源：trpg_dice（点数已确定，叙事必须与之一致，禁止改写）
 * ```
 *
 * 因此这里的正则全部对**行**匹配，不假设字段顺序，也不依赖 `来源：` 那行。
 */
enum class TrpgSystem { COC7E, DND5E, GENERIC }

enum class TrpgOutcome {
    CRITICAL_SUCCESS,
    EXTREME_SUCCESS,
    HARD_SUCCESS,
    SUCCESS,
    FAILURE,
    FUMBLE,
    UNKNOWN,
}

data class TrpgRoll(
    val system: TrpgSystem,
    /** 检定名，如「侦查」「凯尔的攻击」；插件没给就为 null。 */
    val label: String?,
    /** CoC 的目标值。 */
    val target: Int?,
    /** DnD 的 DC。 */
    val dc: Int?,
    /** 主骰值：CoC 取到的 d100、DnD 的 d20、generic 的合计。 */
    val roll: Int?,
    /** DnD / generic 的总计（含修正或求和）。 */
    val total: Int?,
    val outcome: TrpgOutcome,
    /** 成功等级原文，如「困难成功」「暴击成功（自然 20）」「失败」。 */
    val outcomeText: String?,
    /** 骰面细节行，原样保留（奖励骰候选、骰面列表等）。 */
    val detail: String?,
    /** 工具本身报错（例如非法表达式）时，卡片仍可显示一条错误。 */
    val error: Boolean = false,
)

private val HEADER = "[RNG:trpg_dice]"
private val TARGET_RE = Regex("""目标\s*(\d+)""")
private val DC_RE = Regex("""DC\s*(\d+)""")
private val ARROW_NUM_RE = Regex("""→\s*(\d+)\s*$""")
private val COC_LEVEL_RE = Regex("""^结果：(.+?)（""")
private val REPEAT_TOTAL_RE = Regex("""合计\s*(-?\d+)""")
private val GENERIC_TOTAL_RE = Regex("""=\s*(-?\d+)\s*$""")
private val HEADER_STRUCTURAL = Regex("""^(目标|DC|修正|优势|劣势|×\d+).*""")

fun parseTrpgRoll(text: String): TrpgRoll? {
    if (!text.contains(HEADER)) return null
    val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val headerIndex = lines.indexOfFirst { it.startsWith(HEADER) }
    if (headerIndex < 0) return null
    val header = lines[headerIndex]
    val body = lines.drop(headerIndex + 1).filterNot { it.startsWith("来源：") }

    val system = when {
        header.contains("CoC 7e") -> TrpgSystem.COC7E
        header.contains("DnD 5e") -> TrpgSystem.DND5E
        else -> TrpgSystem.GENERIC
    }
    val segments = header.removePrefix(HEADER).split(" · ").map { it.trim() }.filter { it.isNotEmpty() }
    val label = segments.drop(1).firstOrNull { !HEADER_STRUCTURAL.matches(it) }

    val target = TARGET_RE.find(header)?.groupValues?.get(1)?.toIntOrNull()
    val dc = DC_RE.find(header)?.groupValues?.get(1)?.toIntOrNull()

    // 奖励/惩罚骰会多出一行「取值 53（取最有利）」，那一行的数字才是结果；
    // 无奖励时结果行是「十位 [5] 个位 [3] → 53」。两种都认。
    val pickRe = Regex("""取值\s*(\d+)""")
    val cocRoll = if (system == TrpgSystem.COC7E) {
        body.firstOrNull { it.startsWith("取值 ") }
            ?.let { pickRe.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: body.filter { it.contains("十位") }.lastOrNull()
                ?.let { ARROW_NUM_RE.find(it)?.groupValues?.get(1)?.toIntOrNull() }
    } else null
    val cocLevelLine = body.firstOrNull { it.startsWith("结果：") }
    val cocOutcomeText = cocLevelLine?.let {
        COC_LEVEL_RE.find(it)?.groupValues?.get(1)?.trim() ?: it.removePrefix("结果：").substringBefore("（").trim()
    }

    // DnD：`d20 [12] 取 12 → 16 → 成功`
    val dndLine = if (system == TrpgSystem.DND5E) body.firstOrNull { it.startsWith("d20") } else null
    val dndParts = dndLine?.split("→")?.map { it.trim() }.orEmpty()
    val dndTotal = dndParts.getOrNull(dndParts.size - 2)?.toIntOrNull()
    val dndVerdict = dndParts.lastOrNull()?.takeIf { it.isNotEmpty() }

    val repeatTotal = if (system == TrpgSystem.GENERIC) {
        body.firstOrNull { it.startsWith("结果 [") }?.let { REPEAT_TOTAL_RE.find(it)?.groupValues?.get(1)?.toIntOrNull() }
    } else null
    val genericLine = if (system == TrpgSystem.GENERIC) body.firstOrNull { it.startsWith("骰 [") } else null
    val genericTotal = genericLine?.let { line ->
        // `骰 [2, 3] = 5 + 2 = 7`：最后一个 = 后面才是总数。
        line.split("=").lastOrNull()?.trim()?.toIntOrNull()
            ?: GENERIC_TOTAL_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()
    }

    val outcomeText = when (system) {
        TrpgSystem.COC7E -> cocOutcomeText
        TrpgSystem.DND5E -> dndVerdict
        TrpgSystem.GENERIC -> null
    }
    val outcome = classify(outcomeText)

    val detail = body.firstOrNull { it.isNotEmpty() }

    return TrpgRoll(
        system = system,
        label = label,
        target = target,
        dc = dc,
        roll = when (system) {
            TrpgSystem.COC7E -> cocRoll
            TrpgSystem.DND5E -> dndParts.firstOrNull()?.substringAfter("取 ")?.substringBefore(" ")?.toIntOrNull()
            TrpgSystem.GENERIC -> genericTotal ?: repeatTotal
        },
        total = when (system) {
            TrpgSystem.COC7E -> cocRoll
            TrpgSystem.DND5E -> dndTotal ?: dndParts.lastOrNull { it.toIntOrNull() != null }?.toIntOrNull()
            TrpgSystem.GENERIC -> repeatTotal ?: genericTotal
        },
        outcome = outcome,
        outcomeText = outcomeText,
        detail = detail,
        error = false,
    )
}

/**
 * 文本 → 成功等级。顺序有意义：「大失败」里也含「失败」，「极难成功」里也含「成功」，
 * 所以从最具体判到最宽泛。
 */
internal fun classify(outcomeText: String?): TrpgOutcome {
    val t = outcomeText ?: return TrpgOutcome.UNKNOWN
    return when {
        t.contains("大失败") || t.contains("暴击失败") -> TrpgOutcome.FUMBLE
        t.contains("大成功") || t.contains("暴击成功") -> TrpgOutcome.CRITICAL_SUCCESS
        t.contains("极难") -> TrpgOutcome.EXTREME_SUCCESS
        t.contains("困难") -> TrpgOutcome.HARD_SUCCESS
        t.contains("失败") -> TrpgOutcome.FAILURE
        t.contains("成功") -> TrpgOutcome.SUCCESS
        else -> TrpgOutcome.UNKNOWN
    }
}
