package me.rerere.myagent.data.memory

/**
 * 凭证形状拦截：记忆与技能笔记都会在后续轮次被注入回模型，密钥一旦写进去就会反复
 * 回放给 provider 与日志。这一层是写入前唯一的可靠拦截点（落盘之前、模型看到之前）。
 *
 * 从 `MemoryToolsV1` 抽出，供 memory_write 与 skill_note 共用同一套形状。
 */
object SecretShapes {

    private val SHAPES: List<Pair<String, Regex>> = listOf(
        "private_key_block" to Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        "aws_access_key" to Regex("\\bAKIA[0-9A-Z]{16}\\b"),
        "github_token" to Regex("\\bgh[pousr]_[A-Za-z0-9]{30,}\\b"),
        "openai_style_key" to Regex("\\bsk-[A-Za-z0-9_\\-]{24,}\\b"),
        "slack_token" to Regex("\\bxox[baprs]-[A-Za-z0-9\\-]{10,}\\b"),
        "credential_assignment" to Regex(
            "(?i)\\b(password|passwd|passphrase|api[_\\-]?key|secret|access[_\\-]?token)\\s*[:=]\\s*\\S{8,}"
        ),
    )

    /** 命中返回形状名，未命中返回 null。 */
    fun detect(text: String): String? = SHAPES.firstOrNull { (_, regex) -> regex.containsMatchIn(text) }?.first
}
