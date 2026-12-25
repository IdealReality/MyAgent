package me.rerere.myagent.data.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 融合是 `memory_recall` 的行为边界：用户能感知到的只有「换了说法还能不能召回」和
 * 「明明命中两路的那条有没有排第一」。这两个性质用 RRF 名次投票表达，所以测试锁的是
 * 名次语义，而不是某个具体分值。
 */
class MemoryFusionTest {

    private fun hit(docId: String, line: Int = 1, text: String = "t") = MemoryHit(
        docId = docId,
        layer = "L3",
        title = docId,
        path = "docs/$docId.md",
        startLine = line,
        snippet = text,
        score = 0.0,
        text = text,
        scope = "self",
    )

    @Test
    fun `a document hit by both sides outranks one hit by a single side`() {
        // lexical 第一名是 A；vector 第一名是 B，A 在 vector 里也排第二。
        // 两票的 A 必须压过单票的 B——这正是「关键词命中 + 语义命中」的文档该有的位置。
        val lexical = listOf(hit("A"), hit("C"), hit("B"))
        val vector = listOf(hit("B"), hit("A"))

        val fused = MemoryFusion.fuse(lexical, vector, limit = 3)

        assertEquals("A", fused.first().docId)
        assertTrue(fused.map { it.docId }.containsAll(listOf("A", "B", "C")))
    }

    @Test
    fun `a vector-only hit survives even when BM25 never saw it`() {
        // 用户抱怨的原场景：换一种说法，字面一个词都不重合。向量侧的名次必须能把它带进来。
        val lexical = listOf(hit("keyword-only"))
        val vector = listOf(hit("semantic-only"), hit("keyword-only"))

        val fused = MemoryFusion.fuse(lexical, vector, limit = 2)

        assertTrue(fused.map { it.docId }.contains("semantic-only"))
    }

    @Test
    fun `the same block from both sides is returned once at the chunk's real start line`() {
        // 两侧的块同源（同一个 MemoryChunker），所以 (docId, startLine) 就是块的身份。
        // 向量侧的标题里带着真实行号，这里按同一行号合并，保留 BM25 那份（有 snippet）。
        val lexical = listOf(hit("A", line = 12), hit("B", line = 4))
        val vector = listOf(hit("A", line = 12))

        val fused = MemoryFusion.fuse(lexical, vector, limit = 5)

        assertEquals(2, fused.size)
        assertEquals(12, fused.first { it.docId == "A" }.startLine)
    }

    @Test
    fun `two chunks of one document stay two separate hits`() {
        val lexical = listOf(hit("A", line = 1))
        val vector = listOf(hit("A", line = 40))

        val fused = MemoryFusion.fuse(lexical, vector, limit = 5)

        assertEquals(2, fused.size)
    }

    @Test
    fun `an empty vector side leaves the lexical order untouched`() {
        val lexical = listOf(hit("A"), hit("B"), hit("C"))

        val fused = MemoryFusion.fuse(lexical, emptyList(), limit = 2)

        assertEquals(listOf("A", "B"), fused.map { it.docId })
    }

    @Test
    fun `limit zero returns nothing`() {
        assertTrue(MemoryFusion.fuse(listOf(hit("A")), listOf(hit("A")), limit = 0).isEmpty())
    }
}
