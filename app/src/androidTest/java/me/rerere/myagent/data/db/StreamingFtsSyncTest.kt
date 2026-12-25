package me.rerere.myagent.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.AppScope
import me.rerere.myagent.data.db.fts.MESSAGE_FTS_CREATE_SQL
import me.rerere.myagent.data.db.fts.MessageFtsManager
import me.rerere.myagent.data.files.FilesManager
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.model.MessageNode
import me.rerere.myagent.data.repository.ConversationRepository
import me.rerere.myagent.data.repository.FilesRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 流式保存的**跨层**回归：ChatService → [ConversationRepository.updateConversationStreaming]
 * → `message_node` → `message_fts` → 搜索命中。
 *
 * 报告的缺陷是：每 500 ms 的流式 flush 跳过 FTS（这是对的），但**收尾**那次 flush 也一并跳过
 * 了，于是正常完成/用户停止/传输失败后的最新 assistant 回复永远搜不到，直到下一次显式保存。
 *
 * 这里用真实 Room + 真实 FTS5 投影（含生产环境 `simple` 分词器的 native 扩展）验证两条语义：
 *  - 默认参数（中途 flush）不动搜索投影；
 *  - `updateSearchIndex = true`（收尾 flush）让本轮写入的节点立即可搜，且不重复行。
 */
@RunWith(AndroidJUnit4::class)
class StreamingFtsSyncTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var messageFts: MessageFtsManager
    private lateinit var repository: ConversationRepository

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(SQLiteConfiguration.openHelperFactory(context))
            .build()
        // 生产库由 AppDatabaseFactory 的 onOpen 建这张投影表；内存库没有那个回调。
        runBlocking(Dispatchers.IO) {
            database.openHelper.writableDatabase.execSQL(MESSAGE_FTS_CREATE_SQL.trimIndent())
        }
        messageFts = MessageFtsManager(database)
        repository = ConversationRepository(
            conversationDAO = database.conversationDao(),
            conversationCompactionDAO = database.conversationCompactionDao(),
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            database = database,
            filesManager = FilesManager(
                context = context,
                repository = FilesRepository(database.managedFileDao()),
                appScope = AppScope(),
            ),
            messageFtsManager = messageFts,
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `final streaming flush makes the stopped reply searchable while mid-stream flushes do not`() = runBlocking {
        val userNode = MessageNode.of(message(MessageRole.USER, "please describe the plan"))
        val assistantNode = MessageNode.of(message(MessageRole.ASSISTANT, "the first partial sentence"))
        val conversation = Conversation(
            assistantId = Uuid.random(),
            title = "streaming sync test",
            messageNodes = listOf(userNode, assistantNode),
            updateAt = Instant.ofEpochMilli(1_000),
        )
        repository.insertConversation(conversation)
        assertEquals(2, messageFts.countRows(conversation.id.toString()))

        // 用户按了停止（或传输失败）：最新 assistant 已经长出一段新内容。
        val grown = conversation.copy(
            messageNodes = listOf(
                userNode,
                assistantNode.copy(
                    messages = listOf(message(MessageRole.ASSISTANT, "the first partial sentence zqxstreamtoken"))
                ),
            ),
            updateAt = Instant.ofEpochMilli(2_000),
        )

        // 500 ms 中途 flush：默认参数不能重建搜索投影。
        repository.updateConversationStreaming(grown)
        assertEquals(0, matchCount("zqxstreamtoken"))

        // 收尾 flush：与本轮写入一致，只同步本轮节点，最新 assistant 立即可搜。
        repository.updateConversationStreaming(grown, updateSearchIndex = true)
        assertEquals(1, matchCount("zqxstreamtoken"))
        // 行数仍是 2（用户节点 + assistant 节点各一条），没有重复插入。
        assertEquals(2, messageFts.countRows(conversation.id.toString()))
    }

    @Test
    fun `final streaming flush indexes an appended assistant node`() = runBlocking {
        val userNode = MessageNode.of(message(MessageRole.USER, "start a fresh answer"))
        val conversation = Conversation(
            assistantId = Uuid.random(),
            title = "appended node test",
            messageNodes = listOf(userNode),
            updateAt = Instant.ofEpochMilli(1_000),
        )
        repository.insertConversation(conversation)

        // 流式第一段：assistant 节点刚刚被追加，文本还在增长。
        val appended = conversation.copy(
            messageNodes = listOf(
                userNode,
                MessageNode.of(message(MessageRole.ASSISTANT, "fresh answer zqxappendedtoken")),
            ),
            updateAt = Instant.ofEpochMilli(2_000),
        )
        repository.updateConversationStreaming(appended)
        assertEquals(0, matchCount("zqxappendedtoken"))

        repository.updateConversationStreaming(appended, updateSearchIndex = true)
        assertEquals(1, matchCount("zqxappendedtoken"))
        assertEquals(2, messageFts.countRows(conversation.id.toString()))
    }

    @Test
    fun `final streaming flush reindexes a conversation whose first snapshot skipped search`() = runBlocking {
        val userNode = MessageNode.of(message(MessageRole.USER, "brand new conversation zqxuserprompt"))
        val conversation = Conversation(
            assistantId = Uuid.random(),
            title = "new conversation test",
            messageNodes = listOf(userNode),
            updateAt = Instant.ofEpochMilli(1_000),
        )
        // ChatService 新建会话的中途 flush 走 insertConversation(updateSearchIndex = false)。
        repository.insertConversation(conversation, updateSearchIndex = false)
        assertEquals(0, messageFts.countRows(conversation.id.toString()))

        val finished = conversation.copy(
            messageNodes = listOf(
                userNode,
                MessageNode.of(message(MessageRole.ASSISTANT, "brand new answer zqxnewanswer")),
            ),
            updateAt = Instant.ofEpochMilli(2_000),
        )
        // 只是收尾 flush：投影一行都没有，必须整篇补一次，而不是只补尾部节点。
        repository.updateConversationStreaming(finished, updateSearchIndex = true)

        assertEquals(1, matchCount("zqxnewanswer"))
        assertEquals(1, matchCount("zqxuserprompt"))
    }

    private fun matchCount(token: String): Int {
        database.openHelper.writableDatabase.query(
            "SELECT COUNT(*) FROM message_fts WHERE message_fts MATCH ?",
            arrayOf(token),
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun message(role: MessageRole, text: String) = UIMessage(
        role = role,
        parts = listOf(UIMessagePart.Text(text)),
    )
}
