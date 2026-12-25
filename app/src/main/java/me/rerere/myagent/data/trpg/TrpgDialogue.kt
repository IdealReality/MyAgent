package me.rerere.myagent.data.trpg

/**
 * 把跑团助手的正文按 `**名字**：台词` 约定拆成「旁白段 / 台词段」。
 *
 * 为什么在渲染层做而不是给消息加作者字段：跑团的“多角色”绝大多数是**同一条 assistant 消息里
 * 的多个 NPC**，不是多个模型发言。给 `UIMessage` 加 speaker 字段要先改序列化与所有 provider
 * 的转换层，代价远大于收益；而这里的约定本来就是 KP 提示词强制要求的格式。
 *
 * 只在助手打开了 `trpgStateInjection` 时启用（调用方判断），所以日常对话里普通的
 * `**粗体**：说明` 不会被误认成台词。返回 null 表示「没有台词，按普通 Markdown 渲染」。
 */
sealed interface TrpgDialogueBlock {
    data class Narration(val text: String) : TrpgDialogueBlock
    data class Line(val speaker: String, val text: String) : TrpgDialogueBlock
}

/** 名字最多 16 字、不含斜体/冒号，足以覆盖「管家莫里斯」「地下室的声音」这类。 */
private val SPEAKER_LINE = Regex("""^\*\*([^*：:\n]{1,16})\*\*\s*[：:]\s*(.*)$""")

fun splitTrpgDialogue(text: String): List<TrpgDialogueBlock>? {
    if (text.isBlank()) return null
    val lines = text.lines()
    val blocks = mutableListOf<TrpgDialogueBlock>()
    val narration = StringBuilder()
    var speaker: String? = null
    val speech = StringBuilder()

    fun flushNarration() {
        val t = narration.toString().trimEnd()
        if (t.isNotBlank()) blocks += TrpgDialogueBlock.Narration(t)
        narration.setLength(0)
    }

    fun flushSpeech() {
        val name = speaker
        val t = speech.toString().trimEnd()
        if (name != null && t.isNotBlank()) blocks += TrpgDialogueBlock.Line(name, t)
        speaker = null
        speech.setLength(0)
    }

    for (line in lines) {
        val match = SPEAKER_LINE.matchEntire(line.trim())
        if (match != null) {
            flushNarration()
            flushSpeech()
            speaker = match.groupValues[1].trim()
            speech.append(match.groupValues[2])
        } else if (speaker != null) {
            // 空行收掉这段台词；非空行视为台词的续行（多行台词）。
            if (line.isBlank()) {
                flushSpeech()
            } else {
                if (speech.isNotEmpty()) speech.append('\n')
                speech.append(line)
            }
        } else {
            narration.append(line).append('\n')
        }
    }
    flushNarration()
    flushSpeech()

    return blocks.takeIf { list -> list.any { it is TrpgDialogueBlock.Line } }
}
