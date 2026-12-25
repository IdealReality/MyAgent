package me.rerere.myagent.utils

// Compiled once. These used to be built inside the function, and the TTS path calls
// stripMarkdown() on every spoken sentence — on the main thread.
private val MD_CODE = Regex("```[\\s\\S]*?```|`[^`]*?`")
private val MD_LINK = Regex("!?\\[([^\\]]+)\\]\\([^\\)]*\\)")
private val MD_BOLD = Regex("\\*\\*([^*]+?)\\*\\*")
private val MD_ITALIC = Regex("\\*([^*]+?)\\*")
private val MD_BOLD_UNDERSCORE = Regex("__([^_]+?)__")
private val MD_ITALIC_UNDERSCORE = Regex("_([^_]+?)_")
private val MD_STRIKE = Regex("~~([^~]+?)~~")
private val MD_HEADING = Regex("(?m)^#+\\s*")
private val MD_BULLET = Regex("(?m)^\\s*[-*+]\\s+")
private val MD_NUMBERED = Regex("(?m)^\\s*\\d+\\.\\s+")
private val MD_QUOTE = Regex("(?m)^>\\s*")
private val MD_RULE = Regex("(?m)^(\\s*[-*_]){3,}\\s*$")
private val MD_BLANK_LINES = Regex("\n{3,}")
private val MD_BOLD_LINE = Regex("^\\*\\*(.+?)\\*\\*$")

/**
 * 移除字符串中的Markdown格式
 * @return 移除Markdown格式后的纯文本
 */
fun String.stripMarkdown(): String {
    return this
        // 移除代码块 (```...``` 和 `...`)
        .replace(MD_CODE, "")
        // 移除图片和链接，但保留其文本内容
        .replace(MD_LINK, "$1")
        // 移除加粗和斜体 (先处理两个星号的)
        .replace(MD_BOLD, "$1")
        .replace(MD_ITALIC, "$1")
        // 移除下划线
        .replace(MD_BOLD_UNDERSCORE, "$1")
        .replace(MD_ITALIC_UNDERSCORE, "$1")
        // 移除删除线
        .replace(MD_STRIKE, "$1")
        // 移除标题标记 (多行模式)
        .replace(MD_HEADING, "")
        // 移除列表标记 (多行模式)
        .replace(MD_BULLET, "")
        .replace(MD_NUMBERED, "")
        // 移除引用标记 (多行模式)
        .replace(MD_QUOTE, "")
        // 移除水平分割线
        .replace(MD_RULE, "")
        // 将多个换行符压缩，以保留段落
        .replace(MD_BLANK_LINES, "\n\n")
        .trim()
}

fun String.extractThinkingTitle(): String? {
    // 按行分割文本
    val lines = this.lines()

    // 从后往前查找最后一个符合条件的加粗文本行
    for (i in lines.indices.reversed()) {
        val line = lines[i].trim()

        // 检查是否为加粗格式且独占一整行
        val match = MD_BOLD_LINE.find(line)

        if (match != null) {
            // 返回加粗标记内的文本内容
            return match.groupValues[1].trim().takeUnless { it.isBlank() }
        }
    }

    return null
}
