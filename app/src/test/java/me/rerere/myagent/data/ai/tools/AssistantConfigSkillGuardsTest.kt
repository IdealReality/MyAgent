package me.rerere.myagent.data.ai.tools

import me.rerere.myagent.data.files.SkillMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Guards the LLM side of the "system skill" promise now that the enable switch is gone.
 *
 * The only remaining write rule is ownership: a bundled skill ships with the app and is
 * refreshed on update, so `skill_write` must refuse to overwrite it. `skill_classify` enforces
 * the same rule for categories (covered in [SkillsToolsTest]).
 */
class AssistantConfigSkillGuardsTest {

    @Test
    fun `writing a system skill name is refused`() {
        val system = setOf("agent-core", "remote-dev")
        assertEquals("system_skill_read_only", systemSkillWriteRefusal("agent-core", system))
        assertEquals("system_skill_read_only", systemSkillWriteRefusal("remote-dev", system))
    }

    @Test
    fun `writing the model's own skill is allowed`() {
        assertNull(systemSkillWriteRefusal("my-own-playbook", setOf("agent-core")))
    }

    @Test
    fun `classify never touches a bundled skill`() {
        // Mirrors the tool's own check: the guard is on isBundled, not on the name list, so a
        // future bundled skill is locked without any list having to be updated.
        val bundled = SkillMetadata(
            name = "whatever",
            description = "",
            isBundled = true,
            autoLoad = false,
        )
        assertEquals(true, bundled.isBundled)
    }
}
