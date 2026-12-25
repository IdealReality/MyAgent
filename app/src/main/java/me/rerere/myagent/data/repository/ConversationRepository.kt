package me.rerere.myagent.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.myagent.AppScope
import me.rerere.common.android.Logging
import me.rerere.myagent.data.db.AppDatabase
import me.rerere.myagent.data.db.MessageNodeWritePlan
import me.rerere.myagent.data.db.commonNodePrefix
import me.rerere.myagent.data.db.planMessageNodeTailRewrite
import me.rerere.myagent.data.db.planMessageNodeWrites
import me.rerere.myagent.data.db.planFtsNodeSync
import me.rerere.myagent.data.db.fts.MessageFtsManager
import me.rerere.myagent.data.db.fts.MessageSearchSort
import me.rerere.myagent.data.db.dao.ConversationDAO
import me.rerere.myagent.data.db.dao.ConversationCompactionDAO
import me.rerere.myagent.data.db.dao.FavoriteDAO
import me.rerere.myagent.data.db.dao.MessageNodeDAO
import me.rerere.myagent.data.db.entity.ConversationEntity
import me.rerere.myagent.data.db.entity.ConversationCompactionEntity
import me.rerere.myagent.data.db.entity.MessageNodeEntity
import me.rerere.myagent.data.favorite.NodeFavoriteAdapter
import me.rerere.myagent.data.files.FilesManager
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.model.ConversationCompaction
import me.rerere.myagent.data.model.MessageNode
import me.rerere.myagent.utils.JsonInstant
import me.rerere.myagent.utils.replaceLoneSurrogates
import me.rerere.myagent.utils.splitSqliteMergedSurrogates
import java.time.Instant
import kotlin.uuid.Uuid

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val conversationCompactionDAO: ConversationCompactionDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
    private val appScope: AppScope,
) {
    companion object {
        private const val TAG = "ConversationRepository"
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
    }

    private val rebuildIndexMutex = Mutex()

    suspend fun hasFileReference(fileUrl: String): Boolean =
        messageNodeDAO.hasFileReference(JsonInstant.encodeToString(fileUrl))

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10): List<Conversation> {
        return conversationDAO.getRecentConversationsOfAssistant(
            assistantId = assistantId.toString(),
            limit = limit
        ).map { entity ->
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        }
    }

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistant(assistantId.toString())
            .map { flow ->
                flow.map { entity ->
                    // 列表视图不需要完整的 nodes，使用空列表
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun getConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getUnfiledConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    /** How many conversations are filed in [folderId] — drives the folder delete guard. */
    fun countInFolderFlow(folderId: Uuid): Flow<Int> =
        conversationDAO.countInFolderFlow(folderId.toString())

    fun getConversationsOfFolderPaging(folderId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfFolderPaging(folderId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString()),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString()),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    fun searchConversations(titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(titleKeyword) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(assistantId: Uuid, titleKeyword: String): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                conversationDAO.searchConversationsOfAssistantPaging(
                    assistantId.toString(),
                    titleKeyword
                )
            }
        ).flow.map { pagingData ->
            pagingData.map { entity ->
                conversationSummaryToConversation(entity)
            }
        }

    suspend fun getConversationById(uuid: Uuid): Conversation? {
        val entity = conversationDAO.getConversationById(uuid.toString())
        return if (entity != null) {
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        } else null
    }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    suspend fun getCompaction(conversationId: Uuid): ConversationCompaction? =
        conversationCompactionDAO.getByConversationId(conversationId.toString())?.let { entity ->
            ConversationCompaction(
                conversationId = Uuid.parse(entity.conversationId),
                summary = entity.summary,
                tailStartNodeId = entity.tailStartNodeId?.let(Uuid::parse),
                sourceEndNodeId = Uuid.parse(entity.sourceEndNodeId),
                summaryModelId = Uuid.parse(entity.summaryModelId),
                isAuto = entity.isAuto,
                sourceTokenEstimate = entity.sourceTokenEstimate,
                createdAt = Instant.ofEpochMilli(entity.createdAt),
            )
        }

    suspend fun upsertCompaction(compaction: ConversationCompaction) {
        conversationCompactionDAO.upsert(
            ConversationCompactionEntity(
                conversationId = compaction.conversationId.toString(),
                summary = compaction.summary,
                tailStartNodeId = compaction.tailStartNodeId?.toString(),
                sourceEndNodeId = compaction.sourceEndNodeId.toString(),
                summaryModelId = compaction.summaryModelId.toString(),
                isAuto = compaction.isAuto,
                sourceTokenEstimate = compaction.sourceTokenEstimate,
                createdAt = compaction.createdAt.toEpochMilli(),
            )
        )
    }

    suspend fun clearCompaction(conversationId: Uuid) {
        conversationCompactionDAO.deleteByConversationId(conversationId.toString())
    }

    suspend fun countConversationsByAssistant(): Map<Uuid, Int> {
        return conversationDAO.countByAssistant().mapNotNull { row ->
            runCatching { Uuid.parse(row.assistantId) }.getOrNull()?.let { it to row.count }
        }.toMap()
    }

    suspend fun insertConversation(
        conversation: Conversation,
        updateSearchIndex: Boolean = true,
    ) {
        database.withTransaction {
            conversationDAO.insert(
                conversationToConversationEntity(conversation)
            )
            saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
        }
        if (updateSearchIndex) {
            withIndexRecovery(Unit) { messageFtsManager.indexConversation(conversation) }
        }
    }

    /**
     * Explicit save: edits, deletes, branch switches, regenerates.
     *
     * Only rows whose id/body/selected branch actually differ are written. Bodies are read for
     * the common id prefix only, so a conversation that appends one message writes one row
     * instead of deleting and re-inserting every node.
     */
    suspend fun updateConversation(
        conversation: Conversation,
        updateSearchIndex: Boolean = true,
    ) {
        val conversationId = conversation.id.toString()
        val nodes = conversation.messageNodes
        val outcome = database.withTransaction {
            conversationDAO.update(
                conversationToConversationEntity(conversation)
            )
            val computed = exactNodeWritePlan(conversationId, nodes)
            applyNodeWritePlan(conversationId, nodes, computed.plan)
            deleteFavoritesForRemovedNodes(conversationId, computed.oldIds, nodes)
            computed
        }
        if (updateSearchIndex) {
            syncSearchIndex(conversation, outcome)
        }
    }

    /**
     * Search projection maintenance for one save.
     *
     * Touches only the nodes the storage plan actually changed, using the same plan that decided
     * the `message_node` writes — the projection can therefore never disagree with the rows.
     * `title` / `update_at` are denormalized onto every row, so they get a column-only UPDATE.
     * If the conversation has nodes but no projection rows at all (a lost rebuild, or a stream
     * that was the first writer of the conversation while `updateSearchIndex` was false), fall
     * back to a full reindex so a conversation can never stay half-indexed.
     *
     * [verifyProjection] makes the coverage check run even when the node diff is non-empty. It is
     * set by the streaming final flush, the one save that can arrive at a conversation whose
     * projection was never written; explicit saves only pay the scan when there is nothing to
     * sync, as before.
     */
    private suspend fun syncSearchIndex(
        conversation: Conversation,
        outcome: NodeWriteOutcome,
        verifyProjection: Boolean = false,
    ) {
        val conversationId = conversation.id.toString()
        val fts = planFtsNodeSync(
            oldIds = outcome.oldIds,
            newIds = conversation.messageNodes.map { it.id.toString() },
            plan = outcome.plan,
        )
        val projectionMissing = conversation.messageNodes.isNotEmpty() &&
            (verifyProjection || fts.isEmpty) &&
            messageFtsManager.countRows(conversationId) == 0
        if (projectionMissing) {
            Log.w(TAG, "syncSearchIndex: empty projection for a non-empty $conversationId; reindexing")
            messageFtsManager.indexConversation(conversation)
            return
        }
        if (!fts.isEmpty) {
            messageFtsManager.syncNodes(conversation, fts.deleteNodeIds, fts.insertNodeIds)
        }
        messageFtsManager.refreshConversationMeta(conversationId, conversation.title, conversation.updateAt)
    }

    /**
     * Streaming snapshot: ChatService flushes one every `STREAMING_PERSIST_INTERVAL_MS` (500 ms)
     * while tokens arrive. The only mutation a stream performs is growing the last node and
     * appending new ones, so the stored id prefix is enough to prove the rest is untouched — no
     * body is read and exactly one row is rewritten. Anything else (an edit landed mid-stream)
     * falls back to [exactNodeWritePlan], which compares bodies and is always correct.
     *
     * [updateSearchIndex] defaults to `false` and must stay that way for the 500 ms flushes: a
     * token-level snapshot may not touch the search projection. The final flush of a finished,
     * stopped or failed stream passes `true`, which syncs only the nodes this snapshot actually
     * wrote (the live tail plus anything appended) — never a delete-all/insert-all rebuild, so
     * the newest assistant reply becomes searchable without re-tokenizing the whole conversation.
     */
    suspend fun updateConversationStreaming(
        conversation: Conversation,
        updateSearchIndex: Boolean = false,
    ) {
        val conversationId = conversation.id.toString()
        val nodes = conversation.messageNodes
        val outcome = database.withTransaction {
            conversationDAO.update(
                conversationToConversationEntity(conversation)
            )
            val oldIds = messageNodeDAO.getNodeIds(conversationId)
            val plan = planMessageNodeTailRewrite(
                oldIds = oldIds,
                newIds = nodes.map { it.id.toString() },
            ) ?: exactNodeWritePlan(conversationId, nodes, knownOldIds = oldIds).plan
            applyNodeWritePlan(conversationId, nodes, plan)
            deleteFavoritesForRemovedNodes(conversationId, oldIds, nodes)
            NodeWriteOutcome(plan, oldIds)
        }
        if (updateSearchIndex) {
            syncSearchIndex(conversation, outcome, verifyProjection = true)
        }
    }

    /**
     * Storage plan plus the ids it was computed from. The FTS projection needs the removed ids
     * to delete their rows, and only this outcome knows which positions those were.
     */
    private data class NodeWriteOutcome(
        val plan: MessageNodeWritePlan,
        val oldIds: List<String>,
    )

    /**
     * Full-pass plan: reads stored ids (cheap) to find the common prefix, then bodies for that
     * prefix only to decide which of those rows actually changed.
     *
     * Reading bodies is new here (the old code only ever wrote them), and a single oversized
     * `messages` blob throws [SQLiteBlobTooBigException] at the CursorWindow limit — the same
     * failure `loadMessageNodes` recovers from. Any read failure therefore degrades to the
     * pre-existing behaviour: rewrite every row. Correctness never depends on the diff.
     */
    private suspend fun exactNodeWritePlan(
        conversationId: String,
        nodes: List<MessageNode>,
        /** Stored ids the caller already read (streaming path); `null` = read them here. */
        knownOldIds: List<String>? = null,
    ): NodeWriteOutcome {
        val oldIds = knownOldIds ?: messageNodeDAO.getNodeIds(conversationId)
        val newIds = nodes.map { it.id.toString() }
        val common = commonNodePrefix(oldIds, newIds)
        val stored = try {
            if (common > 0) messageNodeDAO.getNodeSnapshotsUpTo(conversationId, common) else emptyList()
        } catch (e: SQLiteBlobTooBigException) {
            Log.w(TAG, "exactNodeWritePlan: node body too large to compare (conversationId=$conversationId); rewriting all rows", e)
            return NodeWriteOutcome(fullRewritePlan(oldIds, nodes.size), oldIds)
        } catch (e: CancellationException) {
            // CancellationException 是 IllegalStateException 的子类，必须先重新抛出，否则取消后会在事务内无限循环
            throw e
        } catch (e: IllegalStateException) {
            Log.w(TAG, "exactNodeWritePlan: node body unreadable (conversationId=$conversationId); rewriting all rows", e)
            return NodeWriteOutcome(fullRewritePlan(oldIds, nodes.size), oldIds)
        }
        val bodies = if (common > 0) {
            // 与 saveMessageNodes 落库前的 replaceLoneSurrogates 保持一致，否则每轮比对都会判成"内容变了"
            nodes.subList(0, common).map { JsonInstant.encodeToString(it.messages).replaceLoneSurrogates() }
        } else {
            emptyList()
        }
        val plan = planMessageNodeWrites(oldIds, newIds) { index ->
            val old = stored.getOrNull(index)
            old == null ||
                old.nodeIndex != index ||
                old.selectIndex != nodes[index].selectIndex ||
                old.body != bodies[index]
        }
        return NodeWriteOutcome(plan, oldIds)
    }

    private fun fullRewritePlan(oldIds: List<String>, newCount: Int) = MessageNodeWritePlan(
        deleteFromOldIndex = if (oldIds.isEmpty()) null else 0,
        rewriteIndices = emptyList(),
        insertFromNewIndex = 0,
        newCount = newCount,
    )

    private suspend fun applyNodeWritePlan(
        conversationId: String,
        nodes: List<MessageNode>,
        plan: MessageNodeWritePlan,
    ) {
        if (plan.isEmpty) return
        // Delete first: rewrite indices always sit below deleteFromOldIndex, so the two never
        // touch the same row.
        plan.deleteFromOldIndex?.let { messageNodeDAO.deleteFromIndex(conversationId, it) }
        plan.rewriteIndices.forEach { index ->
            messageNodeDAO.update(nodes[index].toEntity(conversationId, index))
        }
        if (plan.insertFromNewIndex < nodes.size) {
            messageNodeDAO.insertAll(
                (plan.insertFromNewIndex until nodes.size).map { index ->
                    nodes[index].toEntity(conversationId, index)
                }
            )
        }
    }

    /**
     * 节点从会话里移除（删消息、切分支截断）时同步删掉这些节点的收藏：
     * 收藏表和会话没有外键，不删会在收藏页留下悬空条目。放在写事务里保证原子。
     * 移植自 rikkahub upstream 3733bac8f。
     */
    private suspend fun deleteFavoritesForRemovedNodes(
        conversationId: String,
        oldIds: List<String>,
        nodes: List<MessageNode>,
    ) {
        val newIds = nodes.mapTo(HashSet()) { it.id.toString() }
        val removed = oldIds.filterNot { it in newIds }
        if (removed.isEmpty()) return
        removed.chunked(500).forEach { chunk ->
            favoriteDAO.deleteByRefKeys(chunk.map { NodeFavoriteAdapter.buildRefKey(conversationId, it) })
        }
    }

    suspend fun deleteConversation(conversation: Conversation) {
        // 获取完整的 Conversation（包含 messageNodes）以正确清理文件
        val fullConversation = if (conversation.messageNodes.isEmpty()) {
            getConversationById(conversation.id) ?: conversation
        } else {
            conversation
        }
        database.withTransaction {
            // 收藏表和会话没有外键，删会话时要在同一事务里删掉该会话的节点收藏
            favoriteDAO.deleteNodeFavoritesOfConversation(conversation.id.toString())
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.delete(
                conversationToConversationEntity(conversation)
            )
        }
        // message_fts is a derived index over the same rows: only touch it after the
        // authoritative delete has committed, so a failed/rolled-back transaction can't
        // leave the conversation still present but unsearchable (matches insert/update,
        // which already index only after their transaction completes).
        withIndexRecovery(Unit) { messageFtsManager.deleteConversation(conversation.id.toString()) }
        filesManager.deleteChatFiles(fullConversation.files)
    }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid? = null,
    ) = withIndexRecovery(emptyList()) {
        messageFtsManager.search(keyword, sort, assistantId?.toString())
    }

    /**
     * 消息索引只是搜索用的派生数据，出错不能连累会话的保存和删除。
     * 索引报 SQLITE_CORRUPT 且主库完好时，重置索引表、在后台重建全部索引，本次操作返回 [fallback]；
     * 主库本身损坏则原样抛出。
     * 移植自 rikkahub upstream a09e4dc54。
     */
    private suspend fun <T> withIndexRecovery(fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (e: SQLiteDatabaseCorruptException) {
        Log.e(TAG, "withIndexRecovery: message index operation hit corruption", e)
        // 删表和安排重建要一起做完：调用方（比如被 collectLatest 取消的搜索）若在两者之间被取消，
        // 索引表已经清空又不会再报错，搜索就一直是空的
        val recovered = withContext(NonCancellable) {
            messageFtsManager.resetIfOnlyIndexCorrupt().also { reset ->
                if (reset) {
                    appScope.launch {
                        runCatching { rebuildAllIndexes() }.onFailure {
                            if (it is CancellationException) throw it
                            Log.e(TAG, "withIndexRecovery: rebuilding message index failed", it)
                        }
                    }
                }
            }
        }
        if (!recovered) throw e
        fallback
    }

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) =
        rebuildIndexMutex.withLock {
            messageFtsManager.deleteAll()
            val allIds = conversationDAO.getAllIds()
            val total = allIds.size
            allIds.forEachIndexed { index, id ->
                // 读会话和写索引放进同一个事务：事务持有写锁，并发的保存只能整个排在它之前或之后，
                // 不会在读出旧消息之后、写索引之前插进来，被这里用旧内容覆盖掉新索引
                database.withTransaction {
                    val entity = conversationDAO.getConversationById(id) ?: return@withTransaction
                    val nodes = loadMessageNodes(entity.id)
                    messageFtsManager.indexConversation(conversationEntityToConversation(entity, nodes))
                }
                onProgress(index + 1, total)
            }
        }

    /**
     * Repair the FTS5 search index when SQLite reports a malformed inverted index. Drops
     * the message_fts virtual table (frees the corrupted index pages, DELETE alone won't),
     * recreates it via the shared schema, then re-indexes every conversation. Returns the
     * number of conversations re-indexed so the Doctor can report progress.
     */
    suspend fun repairAndRebuildIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }): Int {
        messageFtsManager.dropAndRecreate()
        val allIds = conversationDAO.getAllIds()
        val total = allIds.size
        allIds.forEachIndexed { index, id ->
            val entity = conversationDAO.getConversationById(id) ?: return@forEachIndexed
            val nodes = loadMessageNodes(entity.id)
            val conversation = conversationEntityToConversation(entity, nodes)
            messageFtsManager.indexConversation(conversation)
            onProgress(index + 1, total)
        }
        return total
    }

    suspend fun deleteConversationOfAssistant(assistantId: Uuid) {
        getConversationsOfAssistant(assistantId).first().forEach { conversation ->
            deleteConversation(conversation)
        }
    }

    /**
     * Reassign every conversation of [fromAssistantId] to [toAssistantId] in one UPDATE.
     * Used when an assistant is deleted: its conversations stay, but belong to the
     * default assistant instead of dangling on a removed id.
     */
    suspend fun reassignConversationsOfAssistant(fromAssistantId: Uuid, toAssistantId: Uuid) {
        database.withTransaction {
            conversationDAO.updateAssistantId(
                fromAssistantId = fromAssistantId.toString(),
                toAssistantId = toAssistantId.toString()
            )
        }
    }

    /**
     * 删除助手时的对话清理：把 [assistantId] 名下所有会话的 folder_id 置空。
     *
     * 为什么必须做：对话改派到默认助手后 assistant_id 变了，但 folder_id 仍指向被删助手的
     * 文件夹；而会话列表对「未归类」视图的查询是 `folder_id = ''`，这些对话既不在任何
     * 可见文件夹里、也不在未归类列表里 —— 用户看到的就是对话凭空消失。
     *
     * 与 [reassignConversationsOfAssistant] 放在同一个事务里，保证「改派 + 解绑」原子完成。
     */
    suspend fun reassignAndUnfileConversationsOfAssistant(fromAssistantId: Uuid, toAssistantId: Uuid) {
        database.withTransaction {
            conversationDAO.updateAssistantId(
                fromAssistantId = fromAssistantId.toString(),
                toAssistantId = toAssistantId.toString()
            )
            conversationDAO.clearFolderOfAssistant(fromAssistantId.toString())
        }
    }

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        require(conversation.messageNodes.none { it.messages.any { message -> message.hasBase64Part() } })
        return ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title,
            nodes = "[]",  // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions).replaceLoneSurrogates(),
            isPinned = conversation.isPinned,
            customSystemPrompt = conversation.customSystemPrompt ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
            folderId = conversation.folderId?.toString() ?: "",
            chatModelId = encodeChatModelId(conversation.chatModelId),
            participantIds = JsonInstant.encodeToString(conversation.participantIds),
        )
    }

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>
    ): Conversation {
        return Conversation(
            id = Uuid.parse(conversationEntity.id),
            title = conversationEntity.title,
            messageNodes = messageNodes.filter { it.messages.isNotEmpty() },
            createAt = Instant.ofEpochMilli(conversationEntity.createAt),
            updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
            assistantId = Uuid.parse(conversationEntity.assistantId),
            chatSuggestions = JsonInstant.decodeFromString(conversationEntity.chatSuggestions),
            isPinned = conversationEntity.isPinned,
            customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
            modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
            lorebookIds = JsonInstant.decodeFromString(conversationEntity.lorebookIds),
            workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
            folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            chatModelId = decodeChatModelId(conversationEntity.chatModelId),
            participantIds = runCatching {
                JsonInstant.decodeFromString<List<Uuid>>(conversationEntity.participantIds)
            }.getOrDefault(emptyList()),
        )
    }

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    suspend fun togglePinStatus(conversationId: Uuid) {
        // Single atomic UPDATE: avoids the read->write TOCTOU that existed when
        // we read isPinned with getConversationById() and then flipped it.
        conversationDAO.togglePinStatus(conversationId.toString())
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    /**
     * 批量更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationsFolderId(conversationIds: Collection<Uuid>, folderId: Uuid?) {
        val ids = conversationIds.map { it.toString() }.distinct()
        if (ids.isEmpty()) return
        val folder = folderId?.toString() ?: ""
        // SQLite 默认最多 999 个绑定变量；folderId 占 1 个，按 500 分批避免大批量 IN 失败。
        ids.chunked(500).forEach { chunk ->
            conversationDAO.updateFolderIdBatch(ids = chunk, folderId = folder)
        }
    }

    /**
     * 单列更新会话标题。刻意不走 [updateConversation]：抽屉列表项来自
     * [LightConversationEntity] 投影，messageNodes 为空，若传入 updateConversation
     * 会把消息节点全部删除重建，等于清空聊天记录。
     */
    suspend fun renameConversation(conversationId: Uuid, title: String) {
        conversationDAO.updateTitle(conversationId.toString(), title)
        messageFtsManager.updateConversationTitle(conversationId.toString(), title)
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
        )
    }

    private suspend fun loadMessageNodes(conversationId: String): List<MessageNode> {
        val favoriteNodeIds = favoriteDAO
            .getFavoriteNodeIdsOfConversation(conversationId)
            .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .toSet()

        return database.withTransaction {
            val nodes = mutableListOf<MessageNode>()

            fun toMessageNode(entity: MessageNodeEntity): MessageNode? {
                // 上游 716288868：旧版本写入的落单代理字符可能吞掉 JSON 里的引号或反斜杠，先尝试还原
                val messages = decodeNodeMessages(entity) ?: return null
                val nodeId = Uuid.parse(entity.id)
                return MessageNode(
                    id = nodeId,
                    messages = messages,
                    selectIndex = entity.selectIndex,
                    isFavorite = favoriteNodeIds.contains(nodeId)
                )
            }

            // Fallback for when a whole pageSize-row page fails to decode (a corrupt blob or
            // bad cursor state somewhere in the window): retry one row at a time so only the
            // row(s) that actually can't be read are dropped, instead of silently discarding
            // the entire page like the old `offset += pageSize; continue` did. Returns the
            // number of node_index positions consumed, always pageSize unless the
            // conversation's data ends inside the window, which the caller MUST use to
            // advance its OFFSET-based pagination; advancing by the recovered count instead
            // would re-read rows already added to `nodes` on the next iteration.
            suspend fun recoverPageRowByRow(offset: Int, pageSize: Int): Int {
                for (i in 0 until pageSize) {
                    val rowOffset = offset + i
                    val row = try {
                        messageNodeDAO.getNodesOfConversationPaged(conversationId, 1, rowOffset)
                    } catch (e: SQLiteBlobTooBigException) {
                        Log.e(TAG, "loadMessageNodes: dropping unreadable node (conversationId=$conversationId, position=$rowOffset)", e)
                        continue
                    } catch (e: CancellationException) {
                        // 上游 923ad3d91：取消不是解码失败，不能当作坏行 continue
                        throw e
                    } catch (e: IllegalStateException) {
                        Log.e(TAG, "loadMessageNodes: dropping unreadable node (conversationId=$conversationId, position=$rowOffset)", e)
                        continue
                    }
                    if (row.isEmpty()) return i
                    toMessageNode(row.single())?.let { nodes.add(it) }
                }
                return pageSize
            }

            var offset = 0
            val pageSize = 64
            while (true) {
                val page = try {
                    messageNodeDAO.getNodesOfConversationPaged(conversationId, pageSize, offset)
                } catch (e: SQLiteBlobTooBigException) {
                    Log.e(TAG, "loadMessageNodes: page failed to decode (conversationId=$conversationId, offset=$offset, pageSize=$pageSize); retrying row-by-row", e)
                    val consumed = recoverPageRowByRow(offset, pageSize)
                    offset += consumed
                    if (consumed < pageSize) break else continue
                } catch (e: CancellationException) {
                    // 上游 923ad3d91：取消不是解码失败，不能当作坏页重试
                    throw e
                } catch (e: IllegalStateException) {
                    Log.e(TAG, "loadMessageNodes: page failed to decode (conversationId=$conversationId, offset=$offset, pageSize=$pageSize); retrying row-by-row", e)
                    val consumed = recoverPageRowByRow(offset, pageSize)
                    offset += consumed
                    if (consumed < pageSize) break else continue
                }
                if (page.isEmpty()) break
                page.forEach { entity -> toMessageNode(entity)?.let { nodes.add(it) } }
                offset += page.size
            }
            nodes
        }
    }

    private suspend fun saveMessageNodes(conversationId: String, nodes: List<MessageNode>) {
        messageNodeDAO.insertAll(
            nodes.mapIndexed { index, node -> node.toEntity(conversationId, index) }
        )
    }

    private fun decodeNodeMessages(entity: MessageNodeEntity): List<UIMessage>? {
        try {
            return JsonInstant.decodeFromString<List<UIMessage>>(entity.messages)
        } catch (e: SerializationException) {
            // 旧版本写入的落单代理字符可能吞掉了 JSON 里的引号或反斜杠，先尝试还原
            val repaired = entity.messages.splitSqliteMergedSurrogates()
            if (repaired != entity.messages) {
                try {
                    return JsonInstant.decodeFromString<List<UIMessage>>(repaired).also {
                        Log.w(CONVERSATION_REPOSITORY_TAG, "decodeNodeMessages: repaired node ${entity.id}", e)
                    }
                } catch (_: SerializationException) {
                }
            }
            Log.e(CONVERSATION_REPOSITORY_TAG, "decodeNodeMessages: skip broken node ${entity.id}", e)
            return null
        }
    }

    private fun MessageNode.toEntity(conversationId: String, index: Int) = MessageNodeEntity(
        id = id.toString(),
        conversationId = conversationId,
        nodeIndex = index,
        messages = JsonInstant.encodeToString(messages).replaceLoneSurrogates(),
        selectIndex = selectIndex,
    )
}

private const val CONVERSATION_REPOSITORY_TAG = "ConversationRepository"

/**
 * Encodes [Conversation.chatModelId] for the `chat_model_id` column. `null` (no override)
 * stores as the empty string, matching the `folder_id` convention.
 */
internal fun encodeChatModelId(chatModelId: Uuid?): String = chatModelId?.toString() ?: ""

/**
 * Decodes the `chat_model_id` column back to [Conversation.chatModelId]. A blank column means
 * "no override". A malformed stored value must not throw - a corrupt row would otherwise make
 * the conversation unopenable - so it decodes to `null` with a warning naming the bad value.
 */
internal fun decodeChatModelId(stored: String): Uuid? {
    if (stored.isEmpty()) return null
    return try {
        Uuid.parse(stored)
    } catch (e: IllegalArgumentException) {
        // android.util.Log is unmocked in JVM unit tests (throws instead of logging), so this
        // testable top-level function uses the Logging facade instead - see the identical note
        // in GeminiProvider.kt's resolveStreamFailureCause.
        Logging.log(CONVERSATION_REPOSITORY_TAG, "Malformed chat_model_id \"$stored\" in conversation row; treating as unset: ${e.message}")
        null
    }
}

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
    val folderId: String = "",
)

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)
