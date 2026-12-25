package me.rerere.myagent.data.ai.tools

import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.files.SkillMetadata

/**
 * `skill_write` — 让模型自己改技能的正文。
 *
 * 与 `skill_get_content` 对称：一个读、一个写。写入落在技能目录里，并且会打上
 * `.user-modified`（由 `SkillManager.writeSkillFile` 负责），否则 `seedDefaultSkillsIfNeeded`
 * 会在下次启动把系统技能按 assets 重写回去——那样「模型自己改技能」只是当场有效。
 *
 * 想恢复系统版走技能目录页的「重装」（`reinstallBundledSkill` 会删掉该标记再 seed）。
 *
 * [writer] 是窄接缝：生产传 `SkillManager::writeSkillFile`，JVM 测试传假实现。
 */
fun skillWriteTool(
    allSkills: List<SkillMetadata>,
    writer: suspend (skillName: String, relativePath: String, content: String) -> Result<File>,
): Tool = Tool(
    name = "skill_write",
    description = """
        Rewrite a file inside a skill directory. Defaults to SKILL.md. Writing marks the skill
        as user-modified, so the app will not overwrite it on the next launch; reinstall it from
        the skills list to go back to the bundled version. Pass the complete new file content
        (frontmatter included for SKILL.md) — this replaces the file, it does not patch it.
        Returns { ok, skill, path, bytes, note } or { error, detail, available_skills }.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("skill", buildJsonObject {
                    put("type", "string")
                    put("description", "Skill name (the directory name).")
                })
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "File path relative to the skill directory. Defaults to SKILL.md.")
                })
                put("content", buildJsonObject {
                    put("type", "string")
                    put("description", "Complete new file content, UTF-8.")
                })
            },
            required = listOf("skill", "content"),
        )
    },
    execute = { json ->
        fun available() = buildJsonArray {
            allSkills.forEach { add(JsonPrimitive(it.name)) }
        }

        fun fail(error: String, detail: String): List<UIMessagePart> = listOf(
            UIMessagePart.Text(buildJsonObject {
                put("error", error)
                put("detail", detail)
                put("available_skills", available())
            }.toString())
        )

        val obj = json.jsonObject
        val skill = obj["skill"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: return@Tool fail("missing_required_arg", "skill_write requires 'skill'.")
        val content = obj["content"]?.jsonPrimitive?.content
            ?: return@Tool fail("missing_required_arg", "skill_write requires 'content'.")
        val path = obj["path"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "SKILL.md"

        if (allSkills.none { it.name == skill }) {
            return@Tool fail("skill_not_found", "No skill named '$skill'.")
        }

        writer(skill, path, content).fold(
            onSuccess = { file ->
                listOf(
                    UIMessagePart.Text(buildJsonObject {
                        put("ok", true)
                        put("skill", skill)
                        put("path", path)
                        put("bytes", content.toByteArray(Charsets.UTF_8).size)
                        put(
                            "note",
                            "Marked user-modified; the app will not overwrite it on next launch. " +
                                "Reinstall the skill to restore the bundled version.",
                        )
                    }.toString())
                )
            },
            onFailure = { e ->
                fail("write_failed", e.message ?: e.toString())
            },
        )
    },
)
