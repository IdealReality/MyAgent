package me.rerere.myagent.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.AppScope
import me.rerere.myagent.data.db.AppDatabase
import me.rerere.myagent.data.db.AppDatabaseFactory
import me.rerere.myagent.data.db.entity.MessageNodeEntity
import me.rerere.myagent.data.db.fts.MessageFtsManager
import me.rerere.myagent.data.files.FilesManager
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.model.MessageNode
import me.rerere.myagent.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ConversationRepositoryLoneSurrogateTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: File
    private lateinit var database: AppDatabase
    private lateinit var repository: ConversationRepository

    @Before
    fun setUp() {
        directory = Files.createTempDirectory(context.cacheDir.toPath(), "lone-surrogate-test-").toFile()
        database = AppDatabaseFactory.create(context, File(directory, "db").path)
        repository = ConversationRepository(
            conversationDAO = database.conversationDao(),
            conversationCompactionDAO = database.conversationCompactionDao(),
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            database = database,
            filesManager = FilesManager(context, FilesRepository(database.managedFileDao()), AppScope()),
            messageFtsManager = MessageFtsManager(database),
            appScope = AppScope(),
        )
    }

    @After
    fun tearDown() {
        database.close()
        directory.deleteRecursively()
    }

    private fun text(message: UIMessage) = (message.parts.single() as UIMessagePart.Text).text

    @Test
    fun sqliteSwallowsCharacterAfterLoneSurrogate() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random())
        repository.insertConversation(conversation)
        val raw = JsonInstant.encodeToString(listOf(UIMessage.assistant("word \"\uD83D\" [action: click]")))
        database.messageNodeDao().insertAll(
            listOf(MessageNodeEntity(Uuid.random().toString(), conversation.id.toString(), 0, raw, 0))
        )

        val stored = database.messageNodeDao().getNodesOfConversationPaged(conversation.id.toString(), 10, 0)
            .single().messages
        assertTrue(stored, stored.contains("👜\" [action: click]"))
    }

    @Test
    fun loneSurrogateSurvivesSaving() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.assistant("word \"\uD83D\" [action: click]"))),
        )
        repository.insertConversation(conversation)

        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals("word \"�\" [action: click]", text(loaded.messageNodes.single().currentMessage))
    }

    @Test
    fun brokenNodesAreRepairedOrSkipped() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random())
        repository.insertConversation(conversation)
        val id = conversation.id.toString()
        fun node(index: Int, messages: String) =
            MessageNodeEntity(Uuid.random().toString(), id, index, messages, 0)
        database.messageNodeDao().insertAll(
            listOf(
                node(0, JsonInstant.encodeToString(listOf(UIMessage.user("hello")))),
                // 旧版本直接写入的落单代理字符，存进去后已经是坏 JSON
                node(1, JsonInstant.encodeToString(listOf(UIMessage.assistant("word \"\uD83D\" end")))),
                node(2, "not json"),
                node(3, JsonInstant.encodeToString(listOf(UIMessage.user("bye 👜")))),
            )
        )

        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals(
            listOf("hello", "word \"�\" end", "bye 👜"),
            loaded.messageNodes.map { text(it.currentMessage) },
        )
    }

    @Test
    fun chatSuggestionsWithLoneSurrogateStillLoad() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random())
        repository.insertConversation(conversation)
        // 本仓没有 updateChatSuggestions，走实体映射写回（716288868 修复的正是这条路径）
        val withSuggestions = conversation.copy(chatSuggestions = listOf("ask \uD83D", "next"))
        database.conversationDao().update(
            repository.conversationToConversationEntity(withSuggestions)
        )

        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals(listOf("ask \uFFFD", "next"), loaded.chatSuggestions)
    }

    @Test
    fun unchangedMessageWithLoneSurrogateIsNotReindexed() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("a\uD83Db"))),
        )
        repository.insertConversation(conversation)
        val before = indexedNodeIds()
        assertTrue("precondition: node should be indexed", before.isNotEmpty())
        repository.updateConversation(conversation)

        assertEquals(before, indexedNodeIds())
    }

    // 本仓 message_fts 是单表、无 message_fts_rowid 映射表，用 node_id 集合等价判断"索引未变动"
    private fun indexedNodeIds(): List<String> =
        database.openHelper.readableDatabase.query("SELECT DISTINCT node_id FROM message_fts ORDER BY node_id").use {
            buildList { while (it.moveToNext()) add(it.getString(0)) }
        }
}
