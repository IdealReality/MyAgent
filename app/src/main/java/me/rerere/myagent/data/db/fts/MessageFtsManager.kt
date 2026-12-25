package me.rerere.myagent.data.db.fts

import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.db.AppDatabase
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.model.MessageNode
import me.rerere.myagent.utils.replaceLoneSurrogates
import java.time.Instant

data class MessageSearchResult(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Instant,
    val snippet: String,
)

enum class MessageSearchSort(val orderBy: String) {
    RELEVANCE("rank, update_at DESC"),
    NEWEST_FIRST("update_at DESC, rank"),
    OLDEST_FIRST("update_at ASC, rank"),
}

private const val TAG = "MessageFtsManager"

/** SQLite caps bound variables per statement (999 on older builds); keep the IN list well under. */
private const val FTS_NODE_CHUNK = 200

/**
 * Schema for the message_fts FTS5 virtual table. Defined here so the table-init path in
 * DataSourceModule and the Doctor's "rebuild search index" repair path use the same DDL.
 * If the columns ever change, both the CREATE in DataSourceModule and the INSERT in
 * [MessageFtsManager.indexConversation] need updating in lock-step.
 */
const val MESSAGE_FTS_CREATE_SQL = """
    CREATE VIRTUAL TABLE IF NOT EXISTS message_fts USING fts5(
        text,
        node_id UNINDEXED,
        message_id UNINDEXED,
        conversation_id UNINDEXED,
        title UNINDEXED,
        update_at UNINDEXED,
        tokenize = 'simple'
    )
"""

class MessageFtsManager(private val database: AppDatabase) {

    private val db get() = database.openHelper.writableDatabase

    /**
     * Drop and recreate the message_fts virtual table. Use this when SQLite reports
     * a malformed inverted index (PRAGMA integrity_check) — DELETE-from-FTS5 doesn't
     * free corrupted index pages, only DROP TABLE does. Safe because message_fts is a
     * standalone search projection; the actual content lives in `messages` and gets
     * reinserted by the caller (see [me.rerere.myagent.data.repository.ConversationRepository.rebuildAllIndexes]).
     */
    suspend fun dropAndRecreate() = withContext(Dispatchers.IO) {
        db.execSQL("DROP TABLE IF EXISTS message_fts")
        db.execSQL(MESSAGE_FTS_CREATE_SQL.trimIndent())
    }

    /**
     * 索引操作抛出 SQLITE_CORRUPT 后调用。FTS5 的倒排索引和内容对不上时也会报这个错（SQLITE_CORRUPT_VTAB），
     * 此时主库本身是好的，丢掉索引表重建即可。先跑 quick_check：只有它报的问题全都出在 message_fts 上
     * （FTS5 会在 quick_check 里报 "malformed inverted index for FTS5 table main.message_fts"）才动手删表，返回 true。
     * 报了别的问题或检查本身出错，说明是真正的库文件损坏，返回 false，不做任何写入，交给调用方抛出。
     * 删表后索引是空的，调用方需要重新索引全部会话。
     * 移植自 rikkahub upstream a09e4dc54；适配本仓单表 message_fts 的 DDL（无 message_fts_rowid）。
     */
    suspend fun resetIfOnlyIndexCorrupt(): Boolean = withContext(Dispatchers.IO) {
        val problems = runCatching {
            db.query("PRAGMA quick_check").use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
        }.onFailure {
            Log.e(TAG, "resetIfOnlyIndexCorrupt: quick_check failed", it)
        }.getOrNull() ?: return@withContext false
        val onlyIndexBroken = problems.isNotEmpty() &&
            problems.all { it == "ok" || it.endsWith("FTS5 table main.message_fts") }
        if (!onlyIndexBroken) {
            Log.e(TAG, "resetIfOnlyIndexCorrupt: database itself is corrupt, quick_check = $problems")
            return@withContext false
        }
        database.withTransaction {
            db.execSQL("DROP TABLE IF EXISTS message_fts")
            db.execSQL(MESSAGE_FTS_CREATE_SQL.trimIndent())
        }
        Log.w(TAG, "resetIfOnlyIndexCorrupt: message index dropped and recreated")
        true
    }

    suspend fun indexConversation(conversation: Conversation) = withContext(Dispatchers.IO) {
        val conversationId = conversation.id.toString()
        db.execSQL("DELETE FROM message_fts WHERE conversation_id = ?", arrayOf(conversationId))
        conversation.messageNodes.forEach { node ->
            insertNodeRows(conversationId, conversation.title, conversation.updateAt, node)
        }
    }

    /**
     * Node-scoped counterpart of [indexConversation]: delete the projection rows of
     * [deleteNodeIds], re-insert [insertNodeIds] from [conversation].
     *
     * Produces exactly the rows a full rebuild would, because the plan that decides it is the
     * same one that decided which `message_node` rows changed. `node_id` is UNINDEXED, so each
     * DELETE scans the table — cheap next to re-tokenizing every unchanged message on every save.
     */
    suspend fun syncNodes(
        conversation: Conversation,
        deleteNodeIds: Collection<String>,
        insertNodeIds: Collection<String>,
    ) = withContext(Dispatchers.IO) {
        if (deleteNodeIds.isEmpty() && insertNodeIds.isEmpty()) return@withContext
        deleteNodeIds.chunked(FTS_NODE_CHUNK).forEach { chunk ->
            db.execSQL(
                "DELETE FROM message_fts WHERE node_id IN (${chunk.joinToString(",") { "?" }})",
                chunk.toTypedArray()
            )
        }
        if (insertNodeIds.isEmpty()) return@withContext
        val byId = conversation.messageNodes.associateBy { it.id.toString() }
        insertNodeIds.forEach { nodeId ->
            val node = byId[nodeId] ?: return@forEach
            insertNodeRows(conversation.id.toString(), conversation.title, conversation.updateAt, node)
        }
    }

    /**
     * `title` and `update_at` are denormalized onto every row, and both move whenever the
     * conversation is saved. Updating two short columns across the projection is far cheaper
     * than the delete-all/insert-all it replaces, and keeps result ordering current.
     */
    suspend fun refreshConversationMeta(conversationId: String, title: String, updateAt: Instant) =
        withContext(Dispatchers.IO) {
            db.execSQL(
                "UPDATE message_fts SET title = ?, update_at = ? WHERE conversation_id = ?",
                arrayOf(title, updateAt.toEpochMilli().toString(), conversationId)
            )
        }

    private fun insertNodeRows(
        conversationId: String,
        title: String,
        updateAt: Instant,
        node: MessageNode,
    ) {
        node.messages.forEach { message ->
            val text = message.extractFtsText()
            if (text.isBlank()) return@forEach
            db.execSQL(
                "INSERT INTO message_fts(text, node_id, message_id, conversation_id, title, update_at) VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf(
                    text,
                    node.id.toString(),
                    message.id.toString(),
                    conversationId,
                    title,
                    updateAt.toEpochMilli().toString(),
                )
            )
        }
    }

    suspend fun deleteConversation(conversationId: String) = withContext(Dispatchers.IO) {
        db.execSQL("DELETE FROM message_fts WHERE conversation_id = ?", arrayOf(conversationId))
    }

    /**
     * Projection row count for one conversation. Cheap scan (node_id/conversation_id are
     * UNINDEXED) used to notice a projection that lost its rows while `message_node` kept them,
     * so a save can rebuild instead of silently leaving the conversation unsearchable.
     */
    suspend fun countRows(conversationId: String): Int = withContext(Dispatchers.IO) {
        val cursor = db.query(
            "SELECT COUNT(*) FROM message_fts WHERE conversation_id = ?",
            arrayOf(conversationId)
        )
        cursor.use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    /**
     * Narrow update of the denormalized `title` column for a rename, without touching the
     * indexed message rows. Use this instead of [indexConversation] when only the title
     * changed, so a title-only rename doesn't require deleting/reinserting every message.
     */
    suspend fun updateConversationTitle(conversationId: String, title: String) = withContext(Dispatchers.IO) {
        db.execSQL(
            "UPDATE message_fts SET title = ? WHERE conversation_id = ?",
            arrayOf(title, conversationId)
        )
    }

    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        db.execSQL("DELETE FROM message_fts")
    }

    suspend fun search(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: String? = null,
    ): List<MessageSearchResult> = withContext(Dispatchers.IO) {
        val results = mutableListOf<MessageSearchResult>()
        val assistantFilter = if (assistantId != null) {
            """
            AND EXISTS (
                SELECT 1 FROM conversationentity AS conversation
                WHERE conversation.id = message_fts.conversation_id
                  AND conversation.assistant_id = ?
            )
            """.trimIndent()
        } else {
            ""
        }
        val cursor = db.query(
            """
            SELECT node_id, message_id, conversation_id, title, update_at,
                   simple_snippet(message_fts, 0, '[', ']', '...', 30) AS snippet
            FROM message_fts
            WHERE text MATCH jieba_query(?)
            $assistantFilter
            ORDER BY ${sort.orderBy}
            LIMIT 50
            """.trimIndent(),
            if (assistantId != null) arrayOf(keyword, assistantId) else arrayOf(keyword)
        )
        Log.i(TAG, "search: $keyword")
        cursor.use {
            while (it.moveToNext()) {
                results.add(
                    MessageSearchResult(
                        nodeId = it.getString(0),
                        messageId = it.getString(1),
                        conversationId = it.getString(2),
                        title = it.getString(3),
                        updateAt = Instant.ofEpochMilli(it.getLong(4)),
                        snippet = it.getString(5),
                    )
                )
            }
        }
        results
    }
}

private fun UIMessage.extractFtsText(): String =
    parts.filterIsInstance<UIMessagePart.Text>()
        .joinToString("\n") { it.text }
        .take(10_000)
        // 上游 716288868：落单的代理字符会被 SQLite 和下一个字符拼在一起，存进去的内容和这里算出来的永远对不上
        .replaceLoneSurrogates()
