package me.rerere.myagent.data.ai.tools

import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * What a "allow for this chat" grant actually covers.
 *
 * Before this, [ToolApprovalAllowList] keyed only on the tool *name*: approving one
 * `keyboard_type` or one `workspace_write_file` silenced every later call of that tool in the
 * conversation, so a model that had been talked into different arguments (or an injected
 * instruction) could spend the grant on anything. Approvals are supposed to bind the action,
 * not the tool, so the grant key now includes a fingerprint of the exact arguments.
 *
 * The fingerprint is stable for semantically identical JSON (object keys are sorted) and
 * intentionally not secret: it is an identity, not a MAC. Callers that show it in the card
 * are showing the user which call they are approving.
 */
object ToolApprovalScope {

    /** Bytes of SHA-256 kept: 8 bytes = 16 hex chars, enough that a collision is not a thing. */
    private const val FINGERPRINT_BYTES = 8

    /**
     * Identity of one concrete call: tool name plus canonical argument JSON.
     *
     * `sha256` rather than `hashCode` because this value is persisted and compared across
     * process restarts; Java's string hash is 32-bit and not stable across implementations.
     */
    fun fingerprint(toolName: String, args: JsonElement?): String {
        val canonical = canonical(args)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((toolName + '\n' + canonical).toByteArray(Charsets.UTF_8))
        return buildString(FINGERPRINT_BYTES * 2) {
            for (index in 0 until FINGERPRINT_BYTES) {
                val byte = digest[index].toInt() and 0xFF
                append(HEX[byte ushr 4])
                append(HEX[byte and 0x0F])
            }
        }
    }

    /** Sorted-key JSON so two encodings of the same arguments produce one fingerprint. */
    private fun canonical(element: JsonElement?): String = when (element) {
        null -> ""
        is JsonObject -> element.entries
            .sortedBy { it.key }
            .joinToString(separator = ",", prefix = "{", postfix = "}") { entry ->
                canonical(entry.value).let { quoted(entry.key) + ':' + it }
            }

        is JsonArray -> element.joinToString(separator = ",", prefix = "[", postfix = "]") { canonical(it) }
        else -> element.toString()
    }

    /**
     * Only object keys need quoting; scalars already come back as JSON from
     * [JsonElement.toString], and re-quoting them would make two equal numbers differ.
     */
    private fun quoted(key: String): String = buildString(key.length + 2) {
        append('"')
        key.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                else -> append(ch)
            }
        }
        append('"')
    }

    private const val HEX = "0123456789abcdef"
}
