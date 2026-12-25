package me.rerere.myagent.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A per-chat approval must cover the call the user approved, not the tool. These tests pin
 * the two properties that matters: equal arguments produce one fingerprint (so a repeat of
 * the exact call stays approved), and any different argument produces another (so the grant
 * cannot be spent on a different path, command or recipient).
 */
class ToolApprovalScopeTest {

    private fun args(raw: String): JsonElement = Json.parseToJsonElement(raw)

    @Test
    fun `same tool and same arguments are one call`() {
        val first = ToolApprovalScope.fingerprint("workspace_write_file", args("""{"path":"a.txt","content":"hi"}"""))
        val second = ToolApprovalScope.fingerprint("workspace_write_file", args("""{"path":"a.txt","content":"hi"}"""))

        assertEquals(first, second)
    }

    @Test
    fun `a different argument is a different call`() {
        val toA = ToolApprovalScope.fingerprint("workspace_write_file", args("""{"path":"a.txt"}"""))
        val toB = ToolApprovalScope.fingerprint("workspace_write_file", args("""{"path":"b.txt"}"""))
        val sameToolOtherArg = ToolApprovalScope.fingerprint("workspace_write_file", args("""{"path":"a.txt","mode":"append"}"""))

        assertNotEquals(toA, toB)
        assertNotEquals(toA, sameToolOtherArg)
    }

    @Test
    fun `a different tool with identical arguments is a different call`() {
        val write = ToolApprovalScope.fingerprint("workspace_write_file", args("""{"path":"a.txt"}"""))
        val remove = ToolApprovalScope.fingerprint("workspace_delete_file", args("""{"path":"a.txt"}"""))

        assertNotEquals(write, remove)
    }

    @Test
    fun `key order does not change the fingerprint`() {
        val one = ToolApprovalScope.fingerprint("web_fetch", args("""{"method":"POST","url":"https://x"}"""))
        val other = ToolApprovalScope.fingerprint("web_fetch", args("""{"url":"https://x","method":"POST"}"""))

        assertEquals(one, other)
    }

    @Test
    fun `nested values are part of the identity`() {
        val plain = ToolApprovalScope.fingerprint("mcp__gh__create_issue", args("""{"body":"x"}"""))
        val nested = ToolApprovalScope.fingerprint(
            "mcp__gh__create_issue",
            args("""{"body":"x","labels":["bug"]}"""),
        )

        assertNotEquals(plain, nested)
    }

    @Test
    fun `missing arguments still produce a stable short fingerprint`() {
        val first = ToolApprovalScope.fingerprint("get_time_info", null)
        val second = ToolApprovalScope.fingerprint("get_time_info", null)

        assertEquals(first, second)
        assertEquals(16, first.length)
        assertTrue(first.all { it in "0123456789abcdef" })
    }
}
