package me.rerere.myagent.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `upsertField` is the write half of `skill_classify`: whatever the model or the UI puts in
 * `category`, the file it rewrites must parse back to the same value — otherwise the skill is
 * silently filed somewhere else (or the whole frontmatter stops parsing).
 */
class SkillFrontmatterUpsertTest {

    private val base = """
        ---
        name: some-skill
        description: "a skill"
        ---

        Body line.
    """.trimIndent()

    private fun categoryAfterWrite(value: String): String? {
        val rewritten = SkillFrontmatterParser.upsertField(base, "category", value)
        assertNotNull("no frontmatter block was recognised", rewritten)
        return SkillFrontmatterParser.parse(rewritten!!)["category"]
    }

    @Test
    fun `plain categories are written bare and round-trip`() {
        assertEquals("dev-tools", categoryAfterWrite("dev-tools"))
        assertEquals("设备", categoryAfterWrite("设备"))
        assertEquals("a.b_c", categoryAfterWrite("a.b_c"))
    }

    @Test
    fun `awkward categories are quoted and still round-trip`() {
        listOf(
            "foo: bar",
            "a #hash",
            "-leading-dash",
            "?question",
            "\"quoted",
            "'single",
            "ends:",
            "trailing ",
            " leading",
            "with\\backslash",
            "multi\nline",
        ).forEach { value ->
            assertEquals("value <$value> did not round-trip", value, categoryAfterWrite(value))
        }
    }

    @Test
    fun `existing field is replaced, everything else untouched`() {
        val withCategory = SkillFrontmatterParser.upsertField(base, "category", "old")!!
        val rewritten = SkillFrontmatterParser.upsertField(withCategory, "category", "新-分类")!!
        val parsed = SkillFrontmatterParser.parse(rewritten)
        assertEquals("新-分类", parsed["category"])
        assertEquals("some-skill", parsed["name"])
        assertEquals("a skill", parsed["description"])
        assertEquals("Body line.", SkillFrontmatterParser.extractBody(rewritten))
    }

    @Test
    fun `content without frontmatter is refused instead of guessed`() {
        assertNull(SkillFrontmatterParser.upsertField("# just markdown", "category", "dev"))
    }
}
