package me.rerere.myagent.data.behavior

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BehaviorPromptTest {

    private fun hit(
        ts: Long,
        action: String,
        scope: String = "a-1",
        source: String = BehaviorEvent.SOURCE_AGENT,
        kind: String = BehaviorEvent.KIND_TOOL,
        ok: Boolean = true,
    ) = BehaviorHit(
        scope = scope,
        event = BehaviorEvent(
            id = "b-$ts",
            ts = ts,
            source = source,
            kind = kind,
            action = action,
            ok = ok,
        ),
    )

    @Test
    fun `line carries actor tool name and failure marker`() {
        val line = BehaviorPrompt.line(
            BehaviorEvent("b-1", 0L, BehaviorEvent.SOURCE_AGENT, BehaviorEvent.KIND_TOOL, "workspace_shell", ok = false)
        )
        assertTrue(line.contains("agent"))
        assertTrue(line.contains("tool workspace_shell"))
        assertTrue(line.contains("(failed)"))

        val userLine = BehaviorPrompt.line(
            BehaviorEvent("b-2", 0L, BehaviorEvent.SOURCE_UI, BehaviorEvent.KIND_SETTING, "enableSuggestion")
        )
        assertTrue(userLine.contains("user"))
        assertTrue(userLine.contains("setting enableSuggestion"))
    }

    @Test
    fun `build injects at most the requested number of lines`() {
        // 调用方保证 newest-first（BehaviorStore.read 已按时间倒序）。
        val hits = (10 downTo 1).map { hit(1_000L + it, "action-$it") }

        val block = BehaviorPrompt.build(hits, limit = 3)
        assertTrue(block.contains("## 近期行为"))
        assertEquals(3, block.lines().count { it.startsWith("- ") })
        assertTrue(block.contains("action-10"))
        assertFalse(block.contains("action-1 "))
    }

    @Test
    fun `empty pool injects nothing`() {
        assertEquals("", BehaviorPrompt.build(emptyList()))
    }

    @Test
    fun `detail line tags shared scope`() {
        val line = BehaviorPrompt.detailLine(hit(1_000, "ThemePage", scope = "__global__"))
        assertTrue(line.contains("scope=shared"))
        assertTrue(line.contains("[b-1000]"))
    }
}
