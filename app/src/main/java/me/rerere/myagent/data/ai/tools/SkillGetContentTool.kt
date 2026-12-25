package me.rerere.myagent.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.files.SkillContent
import me.rerere.myagent.data.files.SkillMetadata

/**
 * Phase 16 audit fix — `skill_get_content` LLM tool.
 *
 * Read-only accessor that returns a skill's full SKILL.md body, description, format,
 * source label, and current enabled state. Sits alongside `use_skill` under the same
 * skills surface (see [createSkillTools]) and needs no approval: it only reads disk,
 * unlike `use_skill` which loads a skill into the active turn.
 *
 * Works on every installed skill — there is no enable state any more; the progressive
 * surface makes all of them callable. A `category` field in the payload tells the model where
 * the skill is filed.
 *
 * [allSkills] is every skill on disk, used to build the `available_skills` list in the
 * not-found envelope and to report the skill's current category. [contentReader] resolves a
 * skill name to its on-disk content — production wiring passes `SkillManager::getContent`;
 * JVM tests pass a tmp-dir-free fake (the narrow-seam pattern, same as `SkillSaver`).
 */
fun skillGetContentTool(
    allSkills: List<SkillMetadata>,
    contentReader: (String) -> SkillContent?,
): Tool = Tool(
    name = "skill_get_content",
    description = """
        Show a skill's full markdown content, description and category without loading it into
        the turn. Read-only — use this to display a skill to the user or inspect one before
        calling use_skill. Returns
        { name, description, category, format, source_label, content_md, args_schema,
        license, allowed_tools, metadata } on success, or
        { error: "skill_not_found", available_skills: [...] } if the name is unknown.
        `license`, `allowed_tools` and `metadata` come from the Agent Skills frontmatter and
        `allowed_tools` is advisory only — it lists the tools the skill's author expects, it
        does not restrict what you may call.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "The name of the skill to read.")
                })
            },
            required = listOf("name"),
        )
    },
    execute = { json ->
        fun notFound(name: String): List<UIMessagePart> = listOf(
            UIMessagePart.Text(buildJsonObject {
                put("error", "skill_not_found")
                put("name", name)
                put("available_skills", buildJsonArray {
                    allSkills.forEach { add(JsonPrimitive(it.name)) }
                })
            }.toString())
        )

        val name = json.jsonObject["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: return@Tool listOf(
                UIMessagePart.Text(buildJsonObject {
                    put("error", "missing_required_arg")
                    put("detail", "skill_get_content requires a 'name' argument.")
                    put("available_skills", buildJsonArray {
                        allSkills.forEach { add(JsonPrimitive(it.name)) }
                    })
                }.toString())
            )

        val content = contentReader(name) ?: return@Tool notFound(name)
        val payload = buildJsonObject {
            put("name", content.name)
            put("description", content.description)
            allSkills.firstOrNull { it.name == name }?.let { put("category", it.category) }
            content.format?.let { put("format", it) }
            content.sourceLabel?.let { put("source_label", it) }
            put("content_md", content.contentMd)
            content.argsSchema?.let { put("args_schema", it) }
            content.license?.let { put("license", it) }
            if (content.allowedTools.isNotEmpty()) {
                put("allowed_tools", buildJsonArray {
                    content.allowedTools.forEach { add(JsonPrimitive(it)) }
                })
            }
            if (content.metadata.isNotEmpty()) {
                put("metadata", buildJsonObject {
                    content.metadata.forEach { (key, value) -> put(key, value) }
                })
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
