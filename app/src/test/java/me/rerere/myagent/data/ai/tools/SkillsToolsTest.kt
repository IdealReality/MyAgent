package me.rerere.myagent.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.files.BundledSkillsFixture
import me.rerere.myagent.data.files.SkillMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The progressive skill surface: no enable set, system skills pinned into the per-turn index,
 * everything else one `skill_search` away, and `use_skill` callable for any installed name.
 */
class SkillsToolsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `use_skill reads the skill directory without any enable step`() = runBlocking {
        val skillDir = tempFolder.newFolder("custom-skill")
        skillDir.resolve("SKILL.md").writeText(
            """
                ---
                name: custom-skill
                category: general
                description: Test skill
                ---
                Skill instructions
            """.trimIndent()
        )
        val tools = createSkillTools(
            allSkills = listOf(
                SkillMetadata(name = "custom-skill", description = "Test skill", skillDir = skillDir)
            ),
        )
        val result = tools.first { it.name == "use_skill" }.execute(
            buildJsonObject { put("name", "custom-skill") }
        )
        assertEquals("Skill instructions", (result.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `agent-core body is inlined and not re-advertised`() {
        val prompt = promptFor(BundledSkillsFixture.metadata("agent-core"))
        assertTrue("capability map body not inlined", prompt.contains("You are not a chat window"))
        assertTrue("TOOLS.md pointer missing", prompt.contains("TOOLS.md"))
        assertFalse("auto-loaded skill leaked into the index", prompt.contains("<available_skills>"))
    }

    @Test
    fun `system skills are pinned and their bodies stay out of the index`() {
        val prompt = promptFor(BundledSkillsFixture.metadata("autonomous-agent"))
        assertTrue("system skill not pinned", prompt.contains("<available_skills>"))
        assertTrue("pinned skill name missing", prompt.contains("autonomous-agent"))
        assertTrue("category missing from the index entry", prompt.contains("category=\"ops\""))
        assertFalse("lazy body was inlined", prompt.contains("Write-ahead, not remember-later"))
    }

    @Test
    fun `user skills are counted by category, not listed`() {
        val skillDir = tempFolder.newFolder("user-skill")
        val prompt = promptFor(
            SkillMetadata(
                name = "zz-user-skill",
                description = "user-installed",
                category = "misc",
                skillDir = skillDir,
            )
        )
        assertFalse("user skill leaked into the index", prompt.contains("zz-user-skill"))
        assertTrue("category census missing", prompt.contains("misc (1)"))
    }

    @Test
    fun `skill_search ranks by task words and returns the category`() = runBlocking {
        val ssh = SkillMetadata(
            name = "remote-dev",
            description = "Work on a real machine over SSH: exec, SFTP, remote LSP and DAP.",
            category = "dev",
        )
        val media = SkillMetadata(
            name = "media-generation",
            description = "Image and video generation, TTS and transcription.",
            category = "media",
        )
        val tools = createSkillTools(allSkills = listOf(ssh, media))
        val result = tools.first { it.name == "skill_search" }.execute(
            buildJsonObject { put("query", "ssh remote lsp") }
        )
        val payload = (result.first() as UIMessagePart.Text).text
        assertTrue("expected the ssh skill in the results", payload.contains("remote-dev"))
        assertTrue("category missing from result", payload.contains("\"category\":\"dev\""))
        assertFalse("unrelated skill should not match", payload.contains("media-generation"))
    }

    @Test
    fun `skill_search with no arguments reports the category census`() = runBlocking {
        val tools = createSkillTools(
            allSkills = listOf(
                SkillMetadata(name = "a", description = "", category = "dev"),
                SkillMetadata(name = "b", description = "", category = "dev"),
                SkillMetadata(name = "c", description = "", category = "media"),
            )
        )
        val payload = (tools.first { it.name == "skill_search" }.execute(buildJsonObject { }).first() as UIMessagePart.Text).text
        assertTrue(payload.contains("\"dev\":2"))
        assertTrue(payload.contains("\"media\":1"))
    }

    @Test
    fun `classify refuses system skills but accepts user skills`() = runBlocking {
        val calls = mutableListOf<Pair<String, String>>()
        val tools = createSkillTools(
            allSkills = listOf(
                BundledSkillsFixture.metadata("agent-core"),
                SkillMetadata(name = "mine", description = "", category = "general"),
            ),
            categoryWriter = { name, category ->
                calls += name to category
                Result.success(category)
            },
        )
        val classify = tools.first { it.name == "skill_classify" }

        val locked = (classify.execute(buildJsonObject {
            put("name", "agent-core")
            put("category", "ops")
        }).first() as UIMessagePart.Text).text
        assertTrue(locked.contains("skill_locked"))
        assertTrue("writer must not be called for a system skill", calls.isEmpty())

        classify.execute(buildJsonObject {
            put("name", "mine")
            put("category", "Dev Tools")
        })
        assertEquals(listOf("mine" to "Dev Tools"), calls)
    }

    private fun promptFor(metadata: SkillMetadata): String =
        createSkillTools(allSkills = listOf(metadata), skillManager = null)
            .first { it.name == "use_skill" }
            .systemPrompt(Model(), emptyList())
}
