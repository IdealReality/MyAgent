package me.rerere.myagent.data.ai.tools

import kotlin.uuid.Uuid

/**
 * In-memory "Allow for this chat" allow-list. Holds `(conversationId, toolName, call
 * fingerprint)` entries granted by the user clicking "Allow for this chat" on a tool-approval
 * prompt. Resets on:
 *   - /new in Telegram (handleResetCommand calls clearChat)
 *   - Starting a fresh in-app chat (ChatService can call clearChat on new conversation)
 *   - App process restart (this object is process-local)
 *
 * The fingerprint ([ToolApprovalScope.fingerprint]) is what makes the grant cover *the call
 * the user approved* rather than the tool forever: approving `workspace_write_file` for one
 * path must not authorize a later write to a different one. Callers that pass no fingerprint
 * get the pre-existing name-level scope, which is why every in-app approval now passes one.
 *
 * There is no persistent counterpart: the blacklist in [ToolApprovalPreferences]
 * (DataStore-backed) is where a tool stops asking for good, so a per-chat grant is the only
 * shortcut, and it dies with the conversation.
 */
object ToolApprovalAllowList {

    private val perChat: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun key(conversationId: Uuid, toolName: String, fingerprint: String) =
        "$conversationId::$toolName::$fingerprint"

    private fun toolPrefix(conversationId: Uuid, toolName: String) = "$conversationId::$toolName::"

    /**
     * True iff "Allow for this chat" was granted for this exact call. An empty
     * [fingerprint] asks about the tool as a whole, keeping the old name-level semantics for
     * callers that have no arguments at hand (Telegram's inline approval).
     */
    fun isAllowedForChat(
        conversationId: Uuid,
        toolName: String,
        fingerprint: String = "",
    ): Boolean {
        if (fingerprint.isNotEmpty() && perChat.contains(key(conversationId, toolName, fingerprint))) {
            return true
        }
        // A tool granted with the empty fingerprint is a name-level grant; honour it so a
        // grant made before arguments were available does not silently stop applying.
        return perChat.contains(key(conversationId, toolName, ""))
    }

    /** Record an "Allow for this chat" grant for one concrete call. */
    fun grantForChat(conversationId: Uuid, toolName: String, fingerprint: String = "") {
        perChat.add(key(conversationId, toolName, fingerprint))
    }

    /** Drop every per-chat grant for the given conversation. Used by /new and the fresh-
     *  chat reset path so a new conversation starts with a clean slate. */
    fun clearChat(conversationId: Uuid) {
        val prefix = "$conversationId::"
        perChat.removeIf { it.startsWith(prefix) }
    }

    /** Revoke every grant for one tool in a conversation — all fingerprints, so the chat
     *  cannot be left half-authorized for a tool the user just took back. */
    fun revokeForChat(conversationId: Uuid, toolName: String) {
        val prefix = toolPrefix(conversationId, toolName)
        perChat.removeIf { it.startsWith(prefix) }
    }

    /** Tool names with at least one active grant in [conversationId], de-duplicated and
     *  sorted, for the "what have I allowed?" surface and its revoke button. */
    fun listForChat(conversationId: Uuid): List<String> {
        val prefix = "$conversationId::"
        return perChat.asSequence()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix).substringBefore("::") }
            .distinct()
            .sorted()
            .toList()
    }
}
