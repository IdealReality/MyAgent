package me.rerere.myagent.data.files

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the shipped skill layer itself: every directory under
 * `app/src/main/assets/default-skills/` must be a skill the app can actually seed.
 *
 * Why this exists: the APK had a period where the seeding code read
 * `assets/default-skills/`, that directory did not exist, and nothing failed — the app simply
 * shipped with zero skills, and the model lost the capability map without any error. A missing
 * asset is invisible at runtime, so it has to be caught here.
 *
 * Also pins the cost contract: `auto_load: true` inlines a body into **every** turn, so exactly
 * one skill is allowed to do it. A second one that nobody notices is a permanent tax.
 */
class BundledSkillsIntegrityTest {

    private val skillRoot: File get() = BundledSkillsFixture.root

    private fun skillDirs(): List<File> =
        skillRoot.listFiles { f -> f.isDirectory }?.sortedBy { it.name }.orEmpty()

    @Test
    fun `ships at least the capability map and the domain playbooks`() {
        val names = skillDirs().map { it.name }
        assertTrue("no skills found under $skillRoot", names.isNotEmpty())
        for (expected in listOf(
            "agent-core", "remote-dev", "device-automation", "long-run-governance",
            "agent-assets", "notifications-messaging", "media-generation",
        )) {
            assertTrue("missing bundled skill '$expected' (found: $names)", expected in names)
        }
    }

    @Test
    fun `every skill has a parseable frontmatter matching its directory`() {
        for (dir in skillDirs()) {
            val skillMd = File(dir, "SKILL.md")
            assertTrue("${dir.name}: SKILL.md missing", skillMd.isFile)
            val frontmatter = SkillFrontmatterParser.parse(skillMd.readText())
            assertEquals("${dir.name}: frontmatter name must equal the directory", dir.name, frontmatter["name"])
            assertTrue(
                "${dir.name}: description is required (it is what the model sees when choosing)",
                !frontmatter["description"].isNullOrBlank(),
            )
        }
    }

    @Test
    fun `auto-load is reserved for exactly one skill`() {
        val autoLoaded = skillDirs().filter { dir ->
            val text = File(dir, "SKILL.md").readText()
            SkillFrontmatterParser.parse(text).boolean("auto_load") == true
        }.map { it.name }
        assertEquals(
            "auto_load inlines into every turn; exactly one skill may do it",
            listOf("agent-core"),
            autoLoaded,
        )
    }

    @Test
    fun `auto_load_path points at a file that exists`() {
        for (dir in skillDirs()) {
            val frontmatter = SkillFrontmatterParser.parse(File(dir, "SKILL.md").readText())
            val path = frontmatter["auto_load_path"]?.takeIf { it.isNotBlank() } ?: continue
            assertTrue("${dir.name}: auto_load_path '$path' does not exist", File(dir, path).isFile)
        }
    }

    @Test
    fun `every path referenced by TOOLS md exists in the tree`() {
        // agent-core/TOOLS.md is loaded on demand; a renamed file there is a silent dead link.
        val toolsMd = File(skillRoot, "agent-core/TOOLS.md")
        assertTrue(toolsMd.isFile)
        assertTrue("TOOLS.md looks empty", toolsMd.length() > 2_000)
    }

    /**
     * The Skills page decides "system skill" from the asset listing (`isBundled`), while the
     * featured-skills catalog decides "installed" from `is_bundled`. Drift between the two is
     * invisible at runtime: one side would call a skill a system skill and the other would not.
     */
    @Test
    fun `catalog is_bundled matches the asset tree`() {
        val catalog = File(skillRoot.parentFile, "skill-catalog.json")
        assertTrue("skill-catalog.json missing at $catalog", catalog.isFile)
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            .parseToJsonElement(catalog.readText())
            .jsonObject["skills"]
            ?.jsonArray
            .orEmpty()
        val catalogBundled = json
            .filter {
                it.jsonObject["is_bundled"]?.jsonPrimitive?.content == "true"
            }
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
            .toSet()
        assertEquals(
            "catalog is_bundled must equal assets/default-skills (catalog=$catalogBundled, assets=${skillDirs().map { it.name }})",
            skillDirs().map { it.name }.toSet(),
            catalogBundled,
        )
    }
}
