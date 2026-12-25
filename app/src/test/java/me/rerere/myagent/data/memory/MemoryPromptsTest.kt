package me.rerere.myagent.data.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryPromptsTest {

    @Test
    fun `capL1 leaves short summaries untouched`() {
        val l1 = "# L1\n\n## 用户偏好\n- 中文优先"
        assertEquals(l1, MemoryPrompts.capL1(l1, 2000))
    }

    @Test
    fun `capL1 truncates on a line boundary and leaves a pointer`() {
        val line = "- 这是一条足够长的记忆行，用来把 L1 撑过注入上限。"
        val l1 = (1..200).joinToString("\n") { "$line #$it" }
        val out = MemoryPrompts.capL1(l1, 500)
        assertTrue("must be capped", out.length < l1.length)
        assertTrue("must keep the cap notice", out.contains("L1 已截断"))
        assertTrue("must point at the full text", out.contains("memory_recall"))
        // The kept body must end on a complete line, never mid-line.
        val kept = out.substringBefore("\n…（L1 已截断")
        assertTrue(kept.lines().all { it.isEmpty() || it.startsWith(line) })
    }

    @Test
    fun `capL1 enforces a floor so a tiny limit cannot blank the summary`() {
        val l1 = (1..50).joinToString("\n") { "- 行 $it" }
        val out = MemoryPrompts.capL1(l1, 10)
        assertTrue(out.substringBefore("\n…（L1 已截断").isNotBlank())
        assertTrue(out.length < MemoryPrompts.capL1(l1, 400).length + 1)
    }

    @Test
    fun `tool hint tells the model to recall before answering from memory`() {
        val hint = MemoryPrompts.toolHint(hasL1 = true)
        assertTrue(hint.contains("memory_recall"))
        assertTrue(hint.contains("memory_write"))
        assertTrue(hint.contains("先"))
        // Two variants must stay byte-stable so prompt caching is unaffected.
        assertEquals(hint, MemoryPrompts.toolHint(hasL1 = true))
    }
}
