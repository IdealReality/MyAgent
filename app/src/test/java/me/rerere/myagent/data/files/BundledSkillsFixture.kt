package me.rerere.myagent.data.files

import java.io.File

/**
 * Reads the **shipped** skill assets straight from the source tree, so JVM tests can assert on the
 * real `SKILL.md` files rather than hand-written stand-ins.
 *
 * Gradle's unit-test working directory is the module (`app/`), but the lookup walks up so the same
 * fixture works from the repo root or an IDE. `BundledSkillsIntegrityTest` already fails loudly if
 * the directory goes missing; this fixture is the shared accessor for the content tests.
 */
internal object BundledSkillsFixture {

    val root: File by lazy {
        val cwd = System.getProperty("user.dir") ?: "."
        generateSequence(File(cwd).absoluteFile) { it.parentFile }
            .map { File(it, "app/src/main/assets/default-skills") }
            .firstOrNull { it.isDirectory }
            ?: error("assets/default-skills not found from cwd=$cwd")
    }

    fun dir(name: String): File = File(root, name)

    /**
     * Metadata exactly as the app derives it: `name` / `description` / `auto_load` /
     * `auto_load_path` from the real frontmatter, directory from the asset tree. A frontmatter typo
     * therefore fails the test that consumes it.
     */
    fun metadata(name: String): SkillMetadata {
        val skillDir = dir(name)
        val skillMd = File(skillDir, "SKILL.md")
        require(skillMd.isFile) { "bundled skill '$name' has no SKILL.md at $skillMd" }
        val frontmatter = SkillFrontmatterParser.parse(skillMd.readText())
        return SkillMetadata(
            name = frontmatter["name"] ?: error("'$name': frontmatter name missing"),
            description = frontmatter["description"].orEmpty(),
            category = normalizeSkillCategory(frontmatter["category"]) ?: DEFAULT_BUNDLED_SKILL_CATEGORY,
            autoLoad = frontmatter.boolean("auto_load"),
            autoLoadPath = frontmatter["auto_load_path"]?.takeIf { it.isNotBlank() },
            isBundled = true,
            skillDir = skillDir,
        )
    }
}
