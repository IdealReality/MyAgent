package me.rerere.myagent.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.keyboard.MaintenanceClient

/**
 * cyime_maintain — 让 agent 维护用户的 CyIME 键盘（同签名，走 AIDL）。
 *
 * ops:
 *  - status       : 版本、rime 目录、内置资源 revision、被跳过的内置资源、custom 配置
 *  - logs         : 最近日志（默认 200 行）
 *  - read         : 读 rime 目录里的文本配置（rel）
 *  - write        : 写 rime 目录里的文本配置（rel + content，写前自动备份）
 *  - redeploy     : 触发一次完整重新部署（词库重编，几十秒）
 */
fun cyimeMaintainTool(client: MaintenanceClient): Tool = Tool(
    name = "cyime_maintain",
    description = "Maintain the user's CyIME keyboard (com.cyletix.cyime) over a signed AIDL " +
        "channel: op=status reads version/rime dir/bundled-resource filter, op=logs tails the " +
        "keyboard log, op=read/write read or rewrite a Rime config file under the keyboard's " +
        "rime directory (write auto-backs-up first), op=redeploy forces a full Rime redeploy. " +
        "Use it when the keyboard misbehaves (stuck on \"loading dictionaries\", broken schema, " +
        "wrong candidate order) instead of telling the user to fiddle with settings. " +
        "Example: cyime_maintain(op=\"status\").",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("op", buildJsonObject {
                    put("type", "string")
                    put("description", "status | logs | read | write | redeploy")
                })
                put("rel", buildJsonObject {
                    put("type", "string")
                    put("description", "Relative path under the keyboard's rime dir, e.g. " +
                        "\"default.custom.yaml\" or \"rime_ice.schema.yaml\". Required for read/write.")
                })
                put("content", buildJsonObject {
                    put("type", "string")
                    put("description", "Full new file content for op=write.")
                })
                put("lines", buildJsonObject {
                    put("type", "integer")
                    put("description", "How many trailing log lines op=logs returns (default 200).")
                })
            },
            required = listOf("op"),
        )
    },
    execute = { args ->
        val op = args.jsonObject["op"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool env("missing_op", "op is required", "Use op=status first.")
        when (op) {
            "status" -> {
                val json = client.status()
                    ?: return@Tool env(
                        "keyboard_unreachable",
                        "CyIME MaintenanceService is not reachable (not installed, different signature, or blocked)",
                        "Check that CyIME is installed and signed with the same key.",
                    )
                listOf(UIMessagePart.Text(json))
            }
            "logs" -> {
                val lines = args.jsonObject["lines"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 200
                val text = client.recentLogs(lines)
                    ?: return@Tool env("keyboard_unreachable", "log read failed", "Try op=status.")
                listOf(UIMessagePart.Text(text.ifBlank { "(log is empty)" }))
            }
            "read" -> {
                val rel = args.jsonObject["rel"]?.jsonPrimitive?.contentOrNull
                    ?: return@Tool env("missing_rel", "rel is required", "Example: rel=\"default.custom.yaml\"")
                val text = client.readConfig(rel)
                    ?: return@Tool env("read_failed", "cannot read $rel", "Check the path with op=status.")
                listOf(UIMessagePart.Text(text))
            }
            "write" -> {
                val rel = args.jsonObject["rel"]?.jsonPrimitive?.contentOrNull
                    ?: return@Tool env("missing_rel", "rel is required", "Example: rel=\"default.custom.yaml\"")
                val content = args.jsonObject["content"]?.jsonPrimitive?.contentOrNull
                    ?: return@Tool env("missing_content", "content is required", "Pass the full file body.")
                val written = client.writeConfig(rel, content)
                listOf(UIMessagePart.Text(buildJsonObject {
                    put("written", written); put("rel", rel)
                }.toString()))
            }
            "redeploy" -> {
                val result = client.redeploy()
                    ?: return@Tool env("keyboard_unreachable", "redeploy failed", "Try op=status.")
                listOf(UIMessagePart.Text(result))
            }
            else -> env("unknown_op", "unknown op $op", "Use status|logs|read|write|redeploy")
        }
    },
)

/** 本地错误信封：和 KeyboardTools 里的同名函数一致，但那个是 file-private。 */
private fun env(error: String, detail: String, recovery: String): List<UIMessagePart> =
    listOf(
        UIMessagePart.Text(
            buildJsonObject {
                put("error", error)
                put("detail", detail)
                put("recovery", recovery)
            }.toString(),
        ),
    )
