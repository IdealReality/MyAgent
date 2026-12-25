package me.rerere.myagent.data.memory

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.myagent.data.vector.VectorStore

/**
 * 记忆的**稠密检索**（不是重排）。
 *
 * ## 为什么不再是「BM25 候选 + 向量重排」
 *
 * 上一版把向量放在 rerank 位置：先用 BM25 取 50 条，再按语义重排。候选池由字面命中决定，
 * 所以「用户换了说法但记忆里没有那几个字」的查询永远进不了候选——这正是用户实测到的
 * 「memory_recall 还是关键词匹配」。这里把向量提升为**召回**：向量 top-k 与 BM25 top-k
 * 各自独立产生，再由调用方融合（见 [MemoryFusion]）。
 *
 * ## 为什么落在 `vector_chunk` 表
 *
 * 记忆块和工作区文档本来就该能被同一句话检索到。把它们放进同一张表、用集合名前缀区分
 * （`memory:<scopeId>`），`vector_search` 不指定 collection 时天然覆盖两者——这就是
 * 「向量库与记忆库、工作区合并」在存储层的落点，而不是再造一个索引。
 *
 * ## 同步策略
 *
 * **按文档指纹增量**：一个记忆文档 = 一条 source，[memoryDocFingerprint]（layer / path /
 * text 的 SHA-256）变了才重写该文档；其他文档一个块都不重编码。这是与「整集合 token」的
 * 关键差别：整集合 token 一旦发现任何变化就把进度游标归零，于是「最后一篇变了一行」会把
 * 前面所有文档重新编码一遍。按文档记指纹后，一次 recall 的待办集合就是「真正变了的文档」，
 * 与它们的位置无关。
 *
 * 每次 sync 最多推进 [SYNC_DOCS_PER_RUN] 个**待编码**文档，剩余交给下一轮；首次建库（几千
 * 块）因此跨若干轮完成，但每一轮都是确定的小步，不会让一次工具调用卡住几十秒。编码器不可用
 * 时 `putChunks` 返回 -1，同步停在当前位置且不记指纹，下次从同一文档重试。
 *
 * 来源清理（sweep）保留：文档被删除、path 改名、或上一进程留下孤立来源时，按记录/扫描删除，
 * 否则已删除的记忆仍会被向量召回。
 *
 * 纯逻辑之外只依赖 [VectorStore]（Room + 编码器），无 Android 类型。
 */
class MemoryVectorIndex internal constructor(
    private val sink: MemoryVectorSink,
) {

    /** 生产入口：Koin 注入 [VectorStore]（它自己持有 Room DAO 与编码器）。 */
    constructor(store: VectorStore) : this(VectorStoreSink(store))

    companion object {
        /** 记忆集合的前缀；`vector_search` 的 collection 名即 `memory:<scopeId>`。 */
        const val COLLECTION_PREFIX = "memory:"

        const val SOURCE_KIND_MEMORY = "memory"

        /**
         * 一次同步最多处理多少个**待编码**文档。
         *
         * 24 个文档 ≈ 60–120 块 ≈ 数秒的编码时间。手机上一次 recall 的墙钟预算装得下，
         * 首次建库也只是多花几轮。
         */
        internal const val SYNC_DOCS_PER_RUN = 24

        /**
         * 一次清理扫描的样本上限。
         *
         * 一个 scope 的记忆文档数通常几十到几百；扫描只是「找出哪些来源已经不在文档集里」，
         * 取前 N 条不会影响写入。超出部分由常态 sweep（每 [SOURCE_SWEEP_INTERVAL_MS] 一次）
         * 继续处理——不依赖 token 再次变化。
         */
        private const val SOURCE_SWEEP_LIMIT = 500

        /** 没有 token 变化时，也至少这么久清一次已消失的来源。 */
        private const val SOURCE_SWEEP_INTERVAL_MS = 10 * 60 * 1000L

        fun collectionFor(scopeId: String): String = COLLECTION_PREFIX + scopeId
    }

    data class SyncReport(
        val indexedDocs: Int,
        val chunks: Int,
        val remainingDocs: Int,
        val encoderAvailable: Boolean,
    )

    /**
     * 一个 scope 的增量状态。
     *
     * 没有游标：待办集合由「当前文档指纹 vs [fingerprints]」直接算出，所以任意一篇变化都只会
     * 让那一篇进入待办，与它排在第几位无关；[token] 只用来判断「文档集是否变过」，以决定是否
     * 立刻做一次来源清理。
     */
    private class ScopeState(var token: String) {
        /** docId → 上次成功编码时的内容指纹（见 [memoryDocFingerprint]）。 */
        val fingerprints = HashMap<String, String>()

        /** docId → 上次成功编码时的来源串；path 变化时用它删掉旧来源。 */
        val sources = HashMap<String, String>()

        /** 上一次来源清理的时间（毫秒）；0 = 从未清理。 */
        var lastSweepAt: Long = 0
    }

    private val states = ConcurrentHashMap<String, ScopeState>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    private fun lockOf(scopeId: String): Mutex = locks.computeIfAbsent(scopeId) { Mutex() }

    /** 把一个 scope 的记忆文档同步进向量库（按文档增量、有预算）。 */
    suspend fun sync(scopeId: String, docs: List<IndexDoc>): SyncReport = lockOf(scopeId).withLock {
        val collection = collectionFor(scopeId)
        if (docs.isEmpty()) {
            // 记忆被清空（或该 scope 从未写过）：集合里不该留下旧内容。
            states.remove(scopeId)
            runCatching { sink.clearCollection(collection) }
            return@withLock SyncReport(0, 0, 0, encoderAvailable = true)
        }
        val token = tokenOf(docs)
        val previous = states[scopeId]
        val tokenChanged = previous != null && previous.token != token
        val state = previous ?: ScopeState(token).also { states[scopeId] = it }
        // 指纹与来源跨 token 变化保留：这正是「一篇变了不重编码其他篇」的依据。
        state.token = token

        // 清理已删除/改名的文档来源：
        //  - token 变化（文档集刚变）或首次进入本进程时立刻清；
        //  - 其余时候每 [SOURCE_SWEEP_INTERVAL_MS] 清一次，清掉上一进程遗留的孤立来源。
        //    不能只在 token 变化时清：一次只能取 [SOURCE_SWEEP_LIMIT] 条样本，剩下的若等
        //    下次 token 变化才处理，在「删几条就不再动记忆」的场景里会永久残留，而残留的
        //    内容仍会被召回。
        //
        // 仍在文档集里的旧来源（path 改过、还没编码成功）不算孤立：保留到 commitDoc 写入
        // 新来源后再删，否则编码失败会把唯一的一份内容清掉。
        val now = System.currentTimeMillis()
        if (tokenChanged || now - state.lastSweepAt >= SOURCE_SWEEP_INTERVAL_MS) {
            val wantedSources = buildSet {
                docs.forEach { add(memorySourceOf(it)) }
                docs.forEach { doc -> state.sources[doc.id]?.let { add(it) } }
            }
            sweep(collection, wantedSources)
            state.lastSweepAt = now
        }

        val plan = planMemorySync(
            docs = docs,
            indexedFingerprints = state.fingerprints,
            indexedSources = state.sources,
            budget = SYNC_DOCS_PER_RUN,
        )

        // 已从文档集消失的来源：按状态记录直接删，不必等 sweep 的样本上限。
        plan.staleSources.forEach { deleteIgnoringFailure(collection, it) }
        if (plan.staleSources.isNotEmpty()) {
            val liveIds = docs.mapTo(HashSet()) { it.id }
            state.fingerprints.keys.retainAll(liveIds)
            state.sources.keys.retainAll(liveIds)
        }

        val changedTotal = plan.docsToEncode.size + plan.remainingDocs
        var indexedDocs = 0
        var chunks = 0
        for (doc in plan.docsToEncode) {
            val source = memorySourceOf(doc)
            val pieces = MemoryChunker.chunkMarkdown(doc.id, doc.layer, doc.text)
            if (pieces.isEmpty()) {
                // 空文档 / 只有标题：集合里不能留下它的旧块，否则召回会命中已删内容。
                deleteIgnoringFailure(collection, source)
                commitDoc(state, doc, source, collection)
                indexedDocs++
                continue
            }
            val written = sink.putChunks(
                collection = collection,
                source = source,
                sourceKind = SOURCE_KIND_MEMORY,
                chunks = pieces.map {
                    VectorStore.Chunk(
                        title = "L${it.startLine}$MEMORY_TITLE_SEP${it.title}",
                        text = it.text,
                    )
                },
            )
            if (written < 0) {
                // 编码器不可用/中途失败：保留旧来源与旧指纹，本轮停在这里，下次从同一文档重试。
                return@withLock SyncReport(
                    indexedDocs = indexedDocs,
                    chunks = chunks,
                    remainingDocs = (changedTotal - indexedDocs).coerceAtLeast(0),
                    encoderAvailable = false,
                )
            }
            chunks += written
            commitDoc(state, doc, source, collection)
            indexedDocs++
        }
        SyncReport(indexedDocs, chunks, plan.remainingDocs, encoderAvailable = true)
    }

    /**
     * 向量召回。
     *
     * 命中可能来自 `memory:` 前缀下的任何集合，所以这里按 [scopeIds] 再过滤一次——前缀扫描
     * 换来的是一次查询编码，而不是把无权读取的 scope 也暴露出来。
     */
    suspend fun search(
        query: String,
        scopeIds: List<String>,
        layer: String?,
        k: Int,
    ): List<MemoryHit> {
        if (scopeIds.isEmpty() || k <= 0 || query.isBlank()) return emptyList()
        val allowed = scopeIds.map(::collectionFor).toSet()
        // 层过滤发生在 Kotlin 侧，所以多取一圈再筛。
        val overFetch = (k * if (layer == null) 4 else 12).coerceAtMost(120)
        val result = runCatching { sink.searchInPrefix(COLLECTION_PREFIX, query, overFetch) }
            .getOrNull() ?: return emptyList()
        return result.hits.asSequence()
            .filter { it.collection in allowed }
            .mapNotNull { toMemoryHit(it) }
            .filter { layer == null || it.layer == layer }
            .take(k)
            .toList()
    }

    /** 清掉一个 scope 的记忆集合（设置页/重建用）。 */
    suspend fun clear(scopeId: String): Int {
        states.remove(scopeId)
        return runCatching { sink.clearCollection(collectionFor(scopeId)) }.getOrDefault(0)
    }

    // ---------------------------------------------------------------- 编码

    /**
     * 记录一次成功编码：path 变了先删旧来源，再记下指纹与来源。
     *
     * 只在编码成功（或确认文档应无块）后调用，失败时保留旧状态，下次会重试同一文档。
     */
    private suspend fun commitDoc(
        state: ScopeState,
        doc: IndexDoc,
        source: String,
        collection: String,
    ) {
        val previousSource = state.sources.put(doc.id, source)
        if (previousSource != null && previousSource != source) {
            deleteIgnoringFailure(collection, previousSource)
        }
        state.fingerprints[doc.id] = memoryDocFingerprint(doc)
    }

    /** 删除失败只影响「旧内容多留一会儿」；下一次 sweep 会再清。 */
    private suspend fun deleteIgnoringFailure(collection: String, source: String) {
        runCatching { sink.deleteSource(collection, source) }
    }

    /** 扫描集合里的来源，删掉不在 [wantedSources] 里的那些。 */
    private suspend fun sweep(collection: String, wantedSources: Set<String>) {
        runCatching { sink.sources(collection, limit = SOURCE_SWEEP_LIMIT) }
            .getOrNull()
            .orEmpty()
            .map { it.source }
            .filterNot { it in wantedSources }
            .forEach { deleteIgnoringFailure(collection, it) }
    }

    private fun toMemoryHit(hit: VectorStore.Hit): MemoryHit? {
        val docId = hit.source.substringBefore(MEMORY_SOURCE_SEP)
        if (docId.isBlank()) return null
        val path = hit.source.substringAfter(MEMORY_SOURCE_SEP, "")
        val layer = docId.substringAfter(':', "").substringBefore(':')
        if (layer.isBlank()) return null
        val startLine = hit.title.substringBefore(MEMORY_TITLE_SEP).removePrefix("L").toIntOrNull() ?: 1
        val title = if (MEMORY_TITLE_SEP in hit.title) hit.title.substringAfter(MEMORY_TITLE_SEP) else ""
        val scopeId = hit.collection.removePrefix(COLLECTION_PREFIX)
        return MemoryHit(
            docId = docId,
            layer = layer,
            title = title.ifBlank { path.ifBlank { docId } },
            path = path,
            startLine = startLine,
            snippet = hit.text.take(200),
            // 余弦相似度（0..1 量级）与 BM25 分数不可直接比较；融合由 MemoryFusion 按名次做。
            score = hit.score.toDouble(),
            text = hit.text,
            scope = MemoryScopeResolver.scopeLabel(scopeId),
        )
    }

    /** 文档集指纹：只用于判断「是否做过任何变动」，决定立刻 sweep；不参与增量定位。 */
    private fun tokenOf(docs: List<IndexDoc>): String {
        val md = MessageDigest.getInstance("SHA-256")
        docs.forEach { doc ->
            md.update(doc.id.toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update(memoryDocFingerprint(doc).toByteArray(Charsets.UTF_8))
            md.update(0)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * 记忆同步对向量库的最小需求。
 *
 * 单独抽出接口只为一个目的：增量决策（[planMemorySync]）与 sweep 的效果可以在普通 JVM 单测
 * 里用内存假实现验证，不需要 Room、编码器或 Android 运行时。生产能力由 [VectorStoreSink]
 * 转发到 [VectorStore]。
 */
internal interface MemoryVectorSink {
    suspend fun putChunks(
        collection: String,
        source: String,
        sourceKind: String,
        chunks: List<VectorStore.Chunk>,
    ): Int

    suspend fun sources(collection: String, limit: Int): List<VectorStore.SourceStats>

    suspend fun deleteSource(collection: String, source: String): Int

    suspend fun clearCollection(collection: String): Int

    suspend fun searchInPrefix(prefix: String, query: String, k: Int): VectorStore.SearchResult
}

private class VectorStoreSink(private val store: VectorStore) : MemoryVectorSink {
    override suspend fun putChunks(
        collection: String,
        source: String,
        sourceKind: String,
        chunks: List<VectorStore.Chunk>,
    ): Int = store.putChunks(collection, source, sourceKind, chunks)

    override suspend fun sources(collection: String, limit: Int): List<VectorStore.SourceStats> =
        store.sources(collection, limit)

    override suspend fun deleteSource(collection: String, source: String): Int =
        store.deleteSource(collection, source)

    override suspend fun clearCollection(collection: String): Int = store.clearCollection(collection)

    override suspend fun searchInPrefix(
        prefix: String,
        query: String,
        k: Int,
    ): VectorStore.SearchResult = store.searchInPrefix(prefix, query, k)
}

/**
 * 一次同步的纯决策结果（无 Android/Room 依赖，可 JVM 单测）。
 *
 * @property docsToEncode 本轮真正要重编码的文档，按 [docs] 顺序，最多 budget 个。
 * @property staleSources 已不在文档集里的旧来源，可以直接删。
 * @property remainingDocs 变了但超出本轮预算、留给下一轮的文档数。
 */
internal data class MemorySyncPlan(
    val docsToEncode: List<IndexDoc>,
    val staleSources: List<String>,
    val remainingDocs: Int,
)

/**
 * 决定本轮要编码哪些文档。
 *
 * 判定只依赖「每个文档自己的指纹」：某篇变化只会让它自己进入待办，前面的文档即使已经索引过
 * 也不会被重编码。预算按文档数切分，超出部分计入 [MemorySyncPlan.remainingDocs]。
 *
 * 同一 docId 出现多次时只保留最后一次：来源串按 docId 唯一，重复项只会互相覆盖。
 */
internal fun planMemorySync(
    docs: List<IndexDoc>,
    indexedFingerprints: Map<String, String>,
    indexedSources: Map<String, String>,
    budget: Int,
): MemorySyncPlan {
    val unique = LinkedHashMap<String, IndexDoc>()
    docs.forEach { unique[it.id] = it }
    val staleSources = indexedSources.entries
        .filter { (docId, _) -> docId !in unique }
        .map { it.value }
    val changed = unique.values.filter { doc ->
        indexedFingerprints[doc.id] != memoryDocFingerprint(doc)
    }
    val limit = budget.coerceAtLeast(0)
    val toEncode = changed.take(limit)
    return MemorySyncPlan(
        docsToEncode = toEncode,
        staleSources = staleSources,
        remainingDocs = changed.size - toEncode.size,
    )
}

/** 一条来源的编码：`<docId>\u0001<path>`。docId 自带 `scope:` 前缀。 */
private const val MEMORY_SOURCE_SEP = '\u0001'

/** 块标题的编码：`L<startLine>\u0002<title>`。行号要跟着块走，表里没有这一列。 */
private const val MEMORY_TITLE_SEP = '\u0002'

/** 一个记忆文档在向量库里的来源串；`path` 变化即换来源，旧来源要删。 */
internal fun memorySourceOf(doc: IndexDoc): String = doc.id + MEMORY_SOURCE_SEP + doc.path

/**
 * 文档内容指纹：layer / path / text 任一变化都要重编码。
 *
 * 只哈希 `text` 不够：`path` 进来源串（召回结果的归属），`layer` 是文档身份的一部分
 * （`<scope>:<layer>:<id>` 的解析依赖它）。`title` 不参与——标题不进向量表，改标题不必
 * 重编码（与旧整集合 token 的行为一致：旧 token 也只含 id/layer/text）。
 *
 * 纯函数，可 JVM 单测。
 */
internal fun memoryDocFingerprint(doc: IndexDoc): String {
    val md = MessageDigest.getInstance("SHA-256")
    md.update(doc.id.toByteArray(Charsets.UTF_8))
    md.update(0)
    md.update(doc.layer.toByteArray(Charsets.UTF_8))
    md.update(0)
    md.update(doc.path.toByteArray(Charsets.UTF_8))
    md.update(0)
    md.update(doc.text.toByteArray(Charsets.UTF_8))
    return md.digest().joinToString("") { "%02x".format(it) }
}

/**
 * 两路召回的融合。
 *
 * 用 **RRF**（reciprocal rank fusion）而不是分数加权：BM25 的分数没有上界（随语料/查询长度
 * 变），余弦在 0..1，任何"揉到一起"的加权都要先猜一个归一化，而猜错的方向恰好是用户最容易
 * 察觉的（要么全是关键词命中，要么全是语义近似）。RRF 只看名次，两边各投一票，默认等权。
 *
 * `k=60` 是 RRF 的常规常数：它把名次的差距压平，使"两边都排前"的文档稳定胜出，而不会让
 * 某一边的第一名独占结果。
 *
 * 纯函数，可 JVM 单测。
 */
object MemoryFusion {

    const val RRF_K: Int = 60

    /**
     * 融合 BM25 命中与向量命中，按融合分降序返回前 [limit] 条。
     *
     * 去重键是 `docId + startLine`：同一块在两边都出现时合并成一条（保留 BM25 那条——它有
     * 精确行号与 snippet），融合分照常累加。
     */
    fun fuse(
        lexical: List<MemoryHit>,
        vector: List<MemoryHit>,
        limit: Int,
    ): List<MemoryHit> {
        if (limit <= 0) return emptyList()
        if (vector.isEmpty()) return lexical.take(limit)
        if (lexical.isEmpty()) return vector.take(limit)

        val scores = LinkedHashMap<String, Double>()
        val hits = LinkedHashMap<String, MemoryHit>()

        lexical.forEachIndexed { rank, hit ->
            val key = keyOf(hit)
            scores[key] = (scores[key] ?: 0.0) + 1.0 / (RRF_K + rank + 1)
            hits.putIfAbsent(key, hit)
        }
        vector.forEachIndexed { rank, hit ->
            val key = keyOf(hit)
            scores[key] = (scores[key] ?: 0.0) + 1.0 / (RRF_K + rank + 1)
            hits.putIfAbsent(key, hit)
        }

        return scores.entries
            .sortedByDescending { it.value }
            .take(limit)
            .mapNotNull { (key, score) -> hits[key]?.copy(score = score) }
    }

    private fun keyOf(hit: MemoryHit): String = hit.docId + "#" + hit.startLine
}
