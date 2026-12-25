package me.rerere.myagent.data.trpg

/**
 * 骰值防伪：找出「叙述里出现了点数，但本轮没有任何 `trpg_dice` 工具结果」的消息。
 *
 * 这里刻意**不**改写模型输出、也不重跑生成：
 * - 重写一次的成本是一次完整请求，跑团每轮都会触发，实际用不起；
 * - 直接改数字等于替玩家作弊，且模型可能是回述上一轮（那是合法引用）。
 *
 * 所以只做「可见性」：命中就在消息底部挂一条小字说明，让玩家自己判断这个数字有没有来源。
 * 宁可漏报也不误伤——只认三种明确的掷骰句式，且必须紧邻成功等级词或 `→` 箭头。
 */
private val CLAIM_PATTERNS = listOf(
    // `d100=63` / `d100 = 63` —— 最明确的形式
    Regex("""\bd(?:100|20|10|12|8|6|4)\s*[=＝]\s*\d{1,3}""", RegexOption.IGNORE_CASE),
    // `掷出 63，失败` / `掷出 63：困难成功`（箭头形式 `→ 53` 见下）
    Regex("""掷出\s*\d{1,3}\s*[，,：:、]?\s*(?:大成功|极难成功|困难成功|成功|失败|大失败)"""),
    // `侦查 55 → 63 · 失败`（KP 提示词规定的引用行格式）
    Regex("""\d{1,3}\s*→\s*\d{1,3}\s*[·・]\s*(?:大成功|极难成功|困难成功|成功|失败|大失败)"""),
)

/**
 * @param text assistant 本轮正文
 * @param hasDiceToolResult 本轮消息里是否已有执行过的 `trpg_dice` 工具结果
 * @return 命中时返回一句给玩家看的说明；否则 null
 */
fun auditTrpgRollClaim(text: String, hasDiceToolResult: Boolean): String? {
    if (hasDiceToolResult) return null
    if (text.isBlank()) return null
    val hit = CLAIM_PATTERNS.any { it.containsMatchIn(text) }
    if (!hit) return null
    return "本轮没有 trpg_dice 记录，这里的骰值不是工具掷出的"
}
