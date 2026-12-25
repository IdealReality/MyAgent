package me.rerere.myagent.data.ai.tools

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.files.SkillMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `skill_write` 的参数面与结果面。
 *
 * 写入本身（落盘 + `.user-modified`）在 [me.rerere.myagent.data.files.SkillManager] 里，
 * 需要 Android 的 filesDir，跑不了 JVM 单测；这里钉住的是工具的契约：给什么参数、怎么识别
 * 未知技能、writer 报错怎么回传。
 */
class SkillWriteToolTest {

    private val skills = listOf(
        SkillMetadata(name = "paotuan-core", description = "跑团核心", skillDir = File("/skills/paotuan-core")),
        SkillMetadata(name = "agent-core", description = "人格内核", skillDir = File("/skills/agent-core")),
    )

    private fun tool(
        calls: MutableList<Triple<String, String, String>> = mutableListOf(),
        fail: Boolean = false,
    ) = skillWriteTool(skills) { name, path, content ->
        calls += Triple(name, path, content)
        if (fail) Result.failure(IllegalStateException("disk full"))
        else Result.success(File("/tmp/$name/$path"))
    }

    private fun text(parts: List<UIMessagePart>): String =
        parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    @Test
    fun `writes SKILL md by default`() = runBlocking {
        val calls = mutableListOf<Triple<String, String, String>>()
        val out = text(
            tool(calls).execute(buildJsonObject {
                put("skill", "paotuan-core")
                put("content", "# 新正文\n")
            }),
        )

        assertEquals(1, calls.size)
        assertEquals("paotuan-core", calls[0].first)
        assertEquals("SKILL.md", calls[0].second)
        assertEquals("# 新正文\n", calls[0].third)
        assertTrue(out.contains("\"ok\":true"))
    }

    @Test
    fun `passes an explicit path through`() = runBlocking {
        val calls = mutableListOf<Triple<String, String, String>>()
        tool(calls).execute(buildJsonObject {
            put("skill", "agent-core")
            put("path", "notes/rule.md")
            put("content", "x")
        })

        assertEquals("notes/rule.md", calls[0].second)
    }

    @Test
    fun `rejects an unknown skill and lists what exists`() = runBlocking {
        val calls = mutableListOf<Triple<String, String, String>>()
        val out = text(
            tool(calls).execute(buildJsonObject {
                put("skill", "nope")
                put("content", "x")
            }),
        )

        assertTrue(calls.isEmpty())
        assertTrue(out.contains("\"error\":\"skill_not_found\""))
        assertTrue(out.contains("paotuan-core"))
    }

    @Test
    fun `rejects a missing content argument`() = runBlocking {
        val calls = mutableListOf<Triple<String, String, String>>()
        val out = text(
            tool(calls).execute(buildJsonObject { put("skill", "agent-core") }),
        )

        assertTrue(calls.isEmpty())
        assertTrue(out.contains("\"error\":\"missing_required_arg\""))
    }

    @Test
    fun `surfaces the writer failure instead of throwing`() = runBlocking {
        val out = text(
            tool(fail = true).execute(buildJsonObject {
                put("skill", "agent-core")
                put("content", "x")
            }),
        )

        assertTrue(out.contains("\"error\":\"write_failed\""))
        assertTrue(out.contains("disk full"))
    }

    @Test
    fun `the tool only exists when the host passes a writer`() {
        val without = createSkillTools(
            allSkills = skills,
            skillManager = null,
        )
        val with = createSkillTools(
            allSkills = skills,
            skillManager = null,
            skillWriter = { _, _, _ -> Result.success(File("/tmp/x")) },
        )

        assertTrue(
            "writer 缺席时不该出现 skill_write（实际 ${without.map { it.name }}）",
            without.none { it.name == "skill_write" },
        )
        assertTrue(
            "给了 writer 就必须挂上 skill_write（实际 ${with.map { it.name }}）",
            with.any { it.name == "skill_write" },
        )
    }
}
