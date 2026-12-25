package me.rerere.myagent.data.ai.tools

import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.files.SkillFrontmatterParser
import me.rerere.myagent.data.files.SkillManager
import me.rerere.myagent.data.files.SkillMetadata
import me.rerere.myagent.data.files.SkillPaths
import me.rerere.myagent.data.files.normalizeSkillCategory
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.data.model.Tag

/**
 * How many skills are listed in the per-turn index without a search call.
 *
 * The index exists so the model knows *which* domain skills exist; it is not meant to be a
 * full listing. System skills (shipped in `assets/default-skills/`) are always pinned because
 * they are the capability map of the build, and an assistant tag matching a category pins that
 * whole category. Everything else is reachable through `skill_search` — progressive loading:
 * zero tokens until the task actually calls for it.
 */
internal const val SKILL_INDEX_MAX_PINNED = 24

/** Description cap inside the per-turn index; full text comes from `skill_search`. */
internal const val SKILL_INDEX_DESCRIPTION_CHARS = 100

/** `skill_search` response cap per call. */
internal const val SKILL_SEARCH_MAX_RESULTS = 20

/** Default when the model omits `limit`. */
internal const val SKILL_SEARCH_DEFAULT_RESULTS = 8

/**
 * Categories pinned into the per-turn skill index because the assistant carries a tag with
 * the same name (e.g. assistant tag `dev` → every `dev`-category skill is listed without a
 * search call). Tag names are normalised the same way categories are, so
 * `"Device Ops"` on a skill and `"device-ops"` on a tag match.
 *
 * Assistant tags are therefore the *only* per-assistant skill preference left: they do not
 * restrict anything (all skills stay callable), they only decide what is pre-listed.
 */
fun assistantPreferredSkillCategories(assistant: Assistant, tags: List<Tag>): Set<String> {
    if (assistant.tags.isEmpty() || tags.isEmpty()) return emptySet()
    val wanted = assistant.tags.toSet()
    return tags.filter { it.id in wanted }
        .mapNotNull { normalizeSkillCategory(it.name) }
        .toSet()
}

/**
 * Progressive skill surface.
 *
 * There is no per-assistant enable switch any more. Every skill on disk is callable by name,
 * and the prompt carries only:
 *
 *  1. the bodies of `auto_load` skills (the capability map), unchanged;
 *  2. an *index* of the system skills plus any category pinned by an assistant tag;
 *  3. a category census of the rest, so `skill_search` has something to aim at.
 *
 * @param preferredCategories categories the calling assistant is interested in, derived from
 *   its tags (`Assistant.tags` → `Settings.assistantTags` names). Those skills are pinned into
 *   the index; every other skill stays searchable. Empty = only the system skills are pinned.
 * @param skillWriter enables `skill_write`; null means read-only (sub-agents may omit it).
 * @param categoryWriter enables `skill_classify`, the model's own re-filing tool. It receives
 *   `(skillName, category)` and returns the normalised category on success.
 */
fun createSkillTools(
    allSkills: List<SkillMetadata>,
    skillManager: SkillManager? = null,
    preferredCategories: Set<String> = emptySet(),
    skillWriter: (suspend (skillName: String, relativePath: String, content: String) -> Result<File>)? = null,
    categoryWriter: (suspend (skillName: String, category: String) -> Result<String>)? = null,
): List<Tool> {
    if (allSkills.isEmpty()) return emptyList()

    val pinned = pinnedSkills(allSkills, preferredCategories)
    val deferred = allSkills.filterNot { it.autoLoad || it in pinned }

    return listOfNotNull(
        skillSearchTool(allSkills),
        categoryWriter?.let { writer -> skillClassifyTool(allSkills, writer) },
        skillWriter?.let { writer -> skillWriteTool(allSkills = allSkills, writer = writer) },
        skillManager?.let { manager ->
            skillGetContentTool(allSkills = allSkills, contentReader = manager::getContent)
        },
        useSkillTool(
            allSkills = allSkills,
            skillManager = skillManager,
            pinned = pinned,
            deferred = deferred,
        ),
    )
}

/**
 * Skills listed in the per-turn index: system skills (they *are* the shipped capability map)
 * plus every skill whose category matches one of the assistant's tag names.
 */
internal fun pinnedSkills(
    allSkills: List<SkillMetadata>,
    preferredCategories: Set<String>,
): List<SkillMetadata> {
    val preferred = preferredCategories.mapNotNull { normalizeSkillCategory(it) }.toSet()
    return allSkills.filter { skill ->
        !skill.autoLoad && (skill.isBundled || skill.category in preferred)
    }.take(SKILL_INDEX_MAX_PINNED)
}

/**
 * Ranked search over every installed skill. Pure so the ranking is unit-testable without a
 * device: the tool is a thin JSON wrapper around this.
 *
 * A blank [query] with a [category] lists that category; a blank query with no category lists
 * everything, category-major — the "show me what exists" call.
 */
internal fun searchSkills(
    allSkills: List<SkillMetadata>,
    query: String,
    category: String?,
): List<SkillMetadata> {
    val q = query.trim().lowercase()
    val normalizedCategory = normalizeSkillCategory(category)
    val pool = if (normalizedCategory == null) {
        allSkills
    } else {
        allSkills.filter { it.category == normalizedCategory }
    }
    if (q.isEmpty()) {
        return pool.sortedWith(compareBy({ it.category }, { it.name }))
    }
    val tokens = q.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }
    return pool
        .mapNotNull { skill ->
            val score = skillMatchScore(skill, q, tokens)
            if (score > 0) skill to score else null
        }
        .sortedWith(compareByDescending<Pair<SkillMetadata, Int>> { it.second }.thenBy { it.first.name })
        .map { it.first }
}

internal fun skillMatchScore(skill: SkillMetadata, query: String, tokens: List<String>): Int {
    val name = skill.name.lowercase()
    val description = skill.description.lowercase()
    val category = skill.category.lowercase()
    var score = 0
    if (query.isNotEmpty()) {
        when {
            name == query -> score += 100
            name.contains(query) -> score += 40
        }
        if (category.contains(query)) score += 20
        if (description.contains(query)) score += 8
    }
    for (token in tokens) {
        if (name.contains(token)) score += 10
        if (category.contains(token)) score += 8
        if (description.contains(token)) score += 4
    }
    return score
}

private fun skillSearchTool(allSkills: List<SkillMetadata>): Tool = Tool(
    name = "skill_search",
    description = """
        Find skills by what you need to do. Every installed skill is always available — nothing
        has to be enabled or switched on first. Returns ranked { name, description, category,
        source } entries. Omit `query` to list skills (optionally restricted to one `category`)
        so you can see what this device knows how to do. Follow a hit with `use_skill(name)` to
        read its instructions.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Task words, e.g. \"ssh remote edit\", \"屏幕点击\", \"生成图片\". Omit to list by category.")
                })
                put("category", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional category filter (see the category census in the system prompt).")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Max results, ${SKILL_SEARCH_DEFAULT_RESULTS} by default, capped at $SKILL_SEARCH_MAX_RESULTS.")
                })
            },
            required = emptyList(),
        )
    },
    execute = { json ->
        val obj = json.jsonObject
        val query = obj["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val category = obj["category"]?.jsonPrimitive?.contentOrNull
        val limit = (obj["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            ?: SKILL_SEARCH_DEFAULT_RESULTS).coerceIn(1, SKILL_SEARCH_MAX_RESULTS)

        val ranked = searchSkills(allSkills, query, category)
        val hits = ranked.take(limit)
        val payload = buildJsonObject {
            put("total", ranked.size)
            put("shown", hits.size)
            if (query.isBlank() && category.isNullOrBlank()) {
                put("categories", buildJsonObject {
                    allSkills.groupingBy { it.category }.eachCount().toSortedMap()
                        .forEach { (name, count) -> put(name, count) }
                })
            }
            put("skills", buildJsonArray {
                hits.forEach { skill ->
                    add(buildJsonObject {
                        put("name", skill.name)
                        put("description", skill.description)
                        put("category", skill.category)
                        put("source", if (skill.isBundled) "system" else "user")
                    })
                }
            })
            val hint = when {
                hits.isEmpty() && !category.isNullOrBlank() && query.isNotBlank() ->
                    "Nothing matched in category '${normalizeSkillCategory(category)}'. Retry without the category filter, or with different words."
                hits.isEmpty() && category.isNullOrBlank() ->
                    "Nothing matched. Call skill_search with no arguments to see the category census."
                hits.isEmpty() -> "No skills in that category. Call skill_search with no arguments to see which categories exist."
                hits.size < ranked.size -> "Showing ${hits.size} of ${ranked.size}; raise `limit` or narrow the query."
                else -> "Load one with use_skill(name). Pass path=\"…\" only for files linked from that SKILL.md."
            }
            put("hint", hint)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

private fun skillClassifyTool(
    allSkills: List<SkillMetadata>,
    writer: suspend (skillName: String, category: String) -> Result<String>,
): Tool = Tool(
    name = "skill_classify",
    description = """
        Re-file a skill under a different category (writes `category:` into its SKILL.md
        frontmatter). Use it when you find a skill whose category does not match what it does.
        System skills cannot be re-filed — they ship with the app. Returns
        { ok, skill, category } or { error, detail, available_skills }.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Skill name exactly as returned by skill_search.")
                })
                put("category", buildJsonObject {
                    put("type", "string")
                    put("description", "New category label, e.g. dev, media, ops, 设备.")
                })
            },
            required = listOf("name", "category"),
        )
    },
    execute = { json ->
        val obj = json.jsonObject
        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val category = obj["category"]?.jsonPrimitive?.contentOrNull.orEmpty()
        fun fail(error: String, detail: String): List<UIMessagePart> = listOf(
            UIMessagePart.Text(buildJsonObject {
                put("error", error)
                put("detail", detail)
                put("available_skills", buildJsonArray { allSkills.forEach { add(JsonPrimitive(it.name)) } })
            }.toString())
        )
        if (name.isEmpty()) return@Tool fail("missing_required_arg", "skill_classify requires 'name'.")
        if (normalizeSkillCategory(category) == null) {
            return@Tool fail("invalid_category", "Give a non-empty category label.")
        }
        val skill = allSkills.firstOrNull { it.name == name }
            ?: return@Tool fail("skill_not_found", "No skill named '$name'.")
        if (skill.isBundled) {
            return@Tool fail(
                "skill_locked",
                "'$name' is a system skill shipped in the app; its category is fixed by the build.",
            )
        }
        writer(name, category).fold(
            onSuccess = { normalized ->
                listOf(
                    UIMessagePart.Text(buildJsonObject {
                        put("ok", true)
                        put("skill", name)
                        put("category", normalized)
                        put("note", "The new category applies from the next skill listing.")
                    }.toString())
                )
            },
            onFailure = { error ->
                fail("classify_failed", error.message ?: "could not rewrite the frontmatter")
            },
        )
    },
)

private fun useSkillTool(
    allSkills: List<SkillMetadata>,
    skillManager: SkillManager?,
    pinned: List<SkillMetadata>,
    deferred: List<SkillMetadata>,
): Tool = Tool(
    name = "use_skill",
    description = """
        Load a skill's instructions into this turn. Call it when the task matches a skill's
        description; no enabling step exists, so any name from `skill_search` works directly.
        Omit `path` to read SKILL.md; pass a relative path only for a file linked from it.
    """.trimIndent().replace("\n", " "),
    systemPrompt = { _, _ ->
        buildString {
            // 1) auto_load bodies — unchanged, the capability map of this build.
            allSkills.filter { it.autoLoad }.forEach { skill ->
                val path = skill.autoLoadPath
                val body = runCatching {
                    if (path.isNullOrBlank()) {
                        skillManager?.readSkillBody(skill.name)
                            ?: SkillFrontmatterParser.extractBody(skill.skillFile.readText())
                    } else {
                        skillManager?.readSkillFileCached(skill.name, path)
                            ?: SkillPaths.resolveSkillFile(skill.skillDir, path)
                                ?.takeIf { file -> file.exists() }
                                ?.readText()
                    }
                }.getOrNull()
                if (!body.isNullOrBlank()) {
                    appendLine(body.trim())
                    appendLine()
                }
            }

            // 2) Per-turn index: system skills + tag-pinned categories.
            if (pinned.isNotEmpty()) {
                appendLine("**Skills available now** — call `use_skill(name)` to read one; nothing needs enabling.")
                appendLine("<available_skills>")
                pinned.forEach { skill ->
                    val summary = skill.description
                        .replace(Regex("\\s+"), " ")
                        .take(SKILL_INDEX_DESCRIPTION_CHARS)
                    appendLine("  <skill category=\"${skill.category}\">")
                    appendLine("    <name>${skill.name}</name>")
                    appendLine("    <description>$summary</description>")
                    appendLine("  </skill>")
                }
                appendLine("</available_skills>")
            }

            // 3) Category census of everything else — progressive: contents cost nothing
            // until the model searches for them.
            if (deferred.isNotEmpty()) {
                val census = deferred.groupingBy { it.category }.eachCount().toSortedMap()
                appendLine("**More skills on this device** (${deferred.size} total, by category):")
                appendLine(census.entries.joinToString(" · ") { (category, count) -> "$category ($count)" })
                appendLine(
                    "Skill loading is progressive: call `skill_search(query, category?)` to find the right one, " +
                        "then `use_skill(name)` for its instructions. Search before improvising a multi-step procedure — " +
                        "device automation, SSH/remote work, media pipelines and long unattended runs all have a skill. " +
                        "`skill_search()` with no arguments lists every category and skill."
                )
            }
        }
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "The name of the skill to use")
                })
                put("path", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Optional relative path to a file inside the skill directory. Omit to read the default SKILL.md instructions. Only use paths extracted from Markdown links in the SKILL.md content. Do NOT guess or infer paths."
                    )
                })
            },
            required = listOf("name"),
        )
    },
    execute = {
        fun err(code: String, detail: String): List<UIMessagePart> = listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("error", code)
                    put("detail", detail)
                    put("recovery", "Call skill_search with the task words, then retry use_skill with an exact name.")
                    put(
                        "available_skills",
                        buildJsonArray {
                            allSkills.take(40).forEach { add(JsonPrimitive(it.name)) }
                        },
                    )
                    if (allSkills.size > 40) put("available_skills_total", allSkills.size)
                }.toString()
            )
        )
        fun tooLargeErr(file: File): List<UIMessagePart> = listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("error", "skill_file_too_large")
                    put("max_bytes", SkillManager.MAX_SKILL_FILE_BYTES)
                    put("size_bytes", file.length())
                }.toString()
            )
        )
        val name = it.jsonObject["name"]?.jsonPrimitive?.content
            ?: return@Tool err(
                "missing_required_arg",
                "use_skill requires a 'name' argument identifying which skill to load.",
            )
        val skill = allSkills.firstOrNull { skill -> skill.name == name }
            ?: return@Tool err(
                "skill_not_found",
                "No skill named '$name'. Call skill_search to discover the installed ones.",
            )
        val path = it.jsonObject["path"]?.jsonPrimitive?.content
        if (path.isNullOrBlank()) {
            val skillMd = skill.skillFile
            if (!skillMd.exists()) {
                return@Tool err(
                    "skill_body_not_found",
                    "Skill '$name' has no SKILL.md on disk.",
                )
            }
            if (skillMd.length() > SkillManager.MAX_SKILL_FILE_BYTES) {
                return@Tool tooLargeErr(skillMd)
            }
            val content = SkillFrontmatterParser.extractBody(skillMd.readText())
            return@Tool listOf(UIMessagePart.Text(content))
        }
        val target = SkillPaths.resolveSkillFile(skill.skillDir, path)
            ?: return@Tool err(
                "path_outside_skill",
                "Path '$path' resolves outside the '$name' skill directory.",
            )
        if (!target.exists()) {
            return@Tool err(
                "skill_file_not_found",
                "File '$path' does not exist in skill '$name'. Use only paths from Markdown links inside SKILL.md.",
            )
        }
        if (target.length() > SkillManager.MAX_SKILL_FILE_BYTES) {
            return@Tool tooLargeErr(target)
        }
        listOf(UIMessagePart.Text(target.readText()))
    }
)
