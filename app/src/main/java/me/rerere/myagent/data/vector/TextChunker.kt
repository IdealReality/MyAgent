package me.rerere.myagent.data.vector

/**
 * 把一篇文档切成适合放进嵌入模型的块。
 *
 * 为什么按 markdown 结构而不是固定字数：向量是整块的平均语义，一块里混进两个主题，余弦就
 * 落在两者之间，检索时两头都不像。标题行天然是主题边界，用它切块等于让作者已经写好的结构
 * 决定块边界。
 *
 * 重叠（[overlapChars]）只在跨段切分时出现：一段的结尾往往承接下一段的开头（"因此"、代词），
 * 完全切断会让那一句话在两边都检索不到。重叠是字符级的，够用且便宜。
 *
 * 纯 Kotlin，无 Android 依赖，可直接 JVM 单测。
 */
object TextChunker {

    /** 一块的目标上限（字符）。约 500–700 token，落在绝大多数嵌入模型的舒适区内。 */
    const val DEFAULT_MAX_CHARS: Int = 1200

    /** 相邻块的重叠字符数。 */
    const val DEFAULT_OVERLAP_CHARS: Int = 200

    /** 一篇文档最多切多少块：防止一篇巨著在单次工具调用里占满整个索引预算。 */
    const val DEFAULT_MAX_CHUNKS: Int = 400

    data class Chunk(
        val index: Int,
        /** 该块所属的标题链（`H1 > H2`），没有标题时为空串。 */
        val title: String,
        val text: String,
    )

    fun chunk(
        text: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
        overlapChars: Int = DEFAULT_OVERLAP_CHARS,
        maxChunks: Int = DEFAULT_MAX_CHUNKS,
    ): List<Chunk> {
        require(maxChars > 0) { "maxChars must be positive" }
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return emptyList()
        val overlap = overlapChars.coerceIn(0, maxChars / 2)

        val chunks = ArrayList<Chunk>()
        val headings = arrayOfNulls<String>(6)
        val current = StringBuilder()
        var currentTitle = ""

        fun titleChain(): String = headings.filterNotNull().filter { it.isNotBlank() }.joinToString(" > ")

        fun flush() {
            val body = current.toString().trim()
            current.setLength(0)
            if (body.isEmpty()) return
            if (chunks.size >= maxChunks) return
            chunks.add(Chunk(index = chunks.size, title = currentTitle, text = body))
        }

        fun startWithOverlap(previous: String) {
            if (overlap <= 0 || previous.isEmpty()) return
            val tail = previous.takeLast(overlap)
            // 从单词/汉字边界之后的第一个非空白开始，避免把半个词带进下一块。
            val cut = tail.indexOfFirst { it.isWhitespace() }
            val piece = if (cut in 1 until tail.length - 1) tail.substring(cut + 1) else tail
            if (piece.isNotBlank()) current.append(piece.trimStart()).append('\n')
        }

        fun emitLongLine(line: String) {
            var offset = 0
            while (offset < line.length) {
                if (current.isNotEmpty() && current.length + (line.length - offset) > maxChars) {
                    val previous = current.toString()
                    flush()
                    startWithOverlap(previous)
                }
                val room = (maxChars - current.length).coerceAtLeast(1)
                val end = minOf(line.length, offset + room)
                current.append(line, offset, end)
                offset = end
                if (end < line.length) {
                    val previous = current.toString()
                    flush()
                    startWithOverlap(previous)
                }
            }
            current.append('\n')
        }

        for (line in normalized.split('\n')) {
            val headingLevel = headingLevelOf(line)
            if (headingLevel != null) {
                // 标题行本身不进正文：它已经作为块元数据，重复进正文只会让同一标题在每个块里
                // 被算一次权重。
                flush()
                headings[headingLevel - 1] = line.trimStart('#').trim()
                for (i in headingLevel until headings.size) headings[i] = null
                currentTitle = titleChain()
                continue
            }
            if (line.length > maxChars) {
                emitLongLine(line)
                continue
            }
            if (current.length + line.length + 1 > maxChars) {
                val previous = current.toString()
                flush()
                currentTitle = titleChain()
                startWithOverlap(previous)
            }
            if (currentTitle.isEmpty()) currentTitle = titleChain()
            current.append(line).append('\n')
        }
        flush()

        // 只有空白内容的块没有检索价值（空行聚合），统一丢掉后再重排 index。
        return chunks
            .filter { it.text.isNotBlank() }
            .mapIndexed { index, chunk -> chunk.copy(index = index) }
    }

    /** `#`..`######` 开头 → 级别（1-based）；不是标题返回 null。 */
    private fun headingLevelOf(line: String): Int? {
        val trimmed = line.trimStart()
        if (!trimmed.startsWith("#")) return null
        var level = 0
        while (level < trimmed.length && level < 6 && trimmed[level] == '#') level++
        if (level == 0) return null
        // `#abc` 不是标题（CommonMark 要求 # 后跟空格或行尾）。
        if (level < trimmed.length && !trimmed[level].isWhitespace()) return null
        return level
    }
}
