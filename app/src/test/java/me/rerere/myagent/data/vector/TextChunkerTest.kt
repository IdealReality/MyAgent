package me.rerere.myagent.data.vector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 切块的判定表。
 *
 * 这里钉的是「检索能不能找到」的三个前提：标题不重复进正文、块不超过上限、相邻块有重叠。
 * 三者任一坏了都不会报错——只会让某段内容检索不到，或者一块里混两个主题。
 */
class TextChunkerTest {

    @Test
    fun `headings become chunk boundaries and never enter the body`() {
        val text = """
            # 目录
            简介段落。

            ## 腕环
            她手腕上的腕环被划掉了一个名字。

            ## 冷敷
            伤口用冷敷敷了一遍。
        """.trimIndent()

        val chunks = TextChunker.chunk(text)

        assertTrue(chunks.size >= 2)
        assertTrue(chunks.none { it.text.trimStart().startsWith("#") })
        val bracelet = chunks.first { it.text.contains("腕环") }
        assertEquals("目录 > 腕环", bracelet.title)
    }

    @Test
    fun `long paragraphs are split under the limit and keep an overlap`() {
        val sentence = "这是一句用来测试切块长度的句子。"
        val text = (1..300).joinToString("") { sentence }

        val chunks = TextChunker.chunk(text, maxChars = 200, overlapChars = 40)

        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.text.length <= 200 })
        // 相邻块共享至少一部分原文：完全切断时尾部那句在两边都检索不到。
        val first = chunks[0].text
        val second = chunks[1].text
        assertTrue(second.any { it in first.takeLast(40) })
    }

    @Test
    fun `a single over-long line is hard-split`() {
        val text = "x".repeat(5000)

        val chunks = TextChunker.chunk(text, maxChars = 500, overlapChars = 0)

        assertTrue(chunks.size >= 10)
        assertTrue(chunks.all { it.text.length <= 500 })
    }

    @Test
    fun `chunk count is capped`() {
        val text = (1..50).joinToString("\n\n") { "第 $it 段。" + "内容".repeat(200) }

        val chunks = TextChunker.chunk(text, maxChars = 300, overlapChars = 0, maxChunks = 5)

        assertEquals(5, chunks.size)
        assertEquals(listOf(0, 1, 2, 3, 4), chunks.map { it.index })
    }

    @Test
    fun `blank input yields no chunks`() {
        assertEquals(emptyList<TextChunker.Chunk>(), TextChunker.chunk("   \n\n  "))
    }

    @Test
    fun `hashtags without a space are not headings`() {
        val chunks = TextChunker.chunk("#不是标题\n正文内容")

        assertEquals(1, chunks.size)
        assertTrue(chunks[0].title.isEmpty())
    }
}
