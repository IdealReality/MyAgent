package me.rerere.myagent.data.memory

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.llamacpp.VectorMath
import me.rerere.myagent.data.vector.LlamaCppVectorEncoder
import me.rerere.myagent.data.vector.VectorEncoder

/**
 * 记忆检索的向量重排（2026-11-19）。
 *
 * 两阶段：BM25 先给候选（字面命中，中文按双字切），这里只对候选按语义重排。
 * 不预建全量向量索引——手机上一次查询编 50 条，比给几千条 chunk 建索引省电得多，
 * 而「候选已经对了，只需要重排」正是 RAG 里 rerank 的标准位置。
 *
 * 融合把两边都拉到 [0,1] 再加权，而不是 RRF。RRF 只看名次、丢掉强度：两条候选各占
 * 一边名次时（BM25 第一 vs 向量第一）它会算出完全相同的结果，实测就是「腕环」压不过
 * 「冷敷」。BM25 分数按候选内最大值归一（这是 BM25 自己的量纲，不是跨查询比较）。
 *
 * 向量缓存按文本 hash 存，LRU 上限 [cacheLimit]。缓存是进程内的：模型换掉就作废，
 * 由 [ensureLoaded] 处理（换模型时调用方应新建一个 instance）。
 */
class MemoryVectorReranker(
    private val encoder: VectorEncoder = LlamaCppVectorEncoder(),
    private val cacheLimit: Int = 2048,
) {

    private val mutex = Mutex()
    private val cache = object : LinkedHashMap<Int, FloatArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, FloatArray>): Boolean =
            size > cacheLimit
    }

    val isReady: Boolean get() = encoder.ready

    /**
     * 载入模型。是否「已经是这个文件」由编码器判断（共享的 [me.rerere.myagent.data.vector.EmbeddingRuntime]
     * 按路径 no-op）；这里不再用 `ready` 短路——共享编码器可能已载入的是**另一个**模型，
     * 那样短路会让重排一直用旧模型的向量。
     */
    suspend fun ensureLoaded(path: String) {
        mutex.withLock { encoder.load(path) }
    }

    suspend fun unload() {
        mutex.withLock { encoder.unload() }
    }

    /**
     * 丢掉文档侧向量缓存。
     *
     * 缓存键是文本 hash，不含模型身份；编码器被换成另一个模型后，同样的文本会命中旧模型
     * 算出的向量，而它与新查询向量不在同一个语义空间——排序会安静地变差。共享编码器的
     * 调用方在换模型时必须调用这里。
     */
    suspend fun clearCache() {
        mutex.withLock { cache.clear() }
    }

    /**
     * [rerank] 的结果：命中列表 + 向量是否**真的参与了排序**。
     *
     * 这个标志存在的理由：`rerank` 在编码失败、查询向量为空、权重 0、单候选时都「正常返回
     * BM25」，调用方只看返回类型分不出「走到向量」和「向量生效」。日志与自检必须有这一位，
     * 否则 `rerank applied` 这类信号会把一次完整的降级报成成功。
     */
    data class RerankOutcome(
        val hits: List<MemoryHit>,
        val vectorContributed: Boolean,
    )

    /** 只要命中列表；需要区分降级时用 [rerankWithStatus]。 */
    suspend fun rerank(
        query: String,
        bm25: List<MemoryHit>,
        limit: Int,
        weight: Float = 0.5f,
    ): List<MemoryHit> = rerankWithStatus(query, bm25, limit, weight).hits

    /**
     * 对 [bm25]（已按字面分数排好序）做语义重排。
     *
     * @param weight 向量在融合里的权重；0 等于退回纯 BM25。
     * @return 至多 [limit] 条，`score` 已被换成融合分（原 BM25 分不再可比）；
     *   [RerankOutcome.vectorContributed] 只有在至少一条候选真的算出了同维向量时才为 true。
     */
    suspend fun rerankWithStatus(
        query: String,
        bm25: List<MemoryHit>,
        limit: Int,
        weight: Float = 0.5f,
    ): RerankOutcome {
        if (bm25.isEmpty()) return RerankOutcome(emptyList(), vectorContributed = false)
        if (!encoder.ready || weight <= 0f) {
            return RerankOutcome(bm25.take(limit), vectorContributed = false)
        }
        if (bm25.size == 1) return RerankOutcome(bm25.take(limit), vectorContributed = false)

        val queryVector = runCatching { encoder.encode(query, isQuery = true) }.getOrNull()
            ?: return RerankOutcome(bm25.take(limit), vectorContributed = false)
        if (queryVector.isEmpty()) {
            return RerankOutcome(bm25.take(limit), vectorContributed = false)
        }

        // 逐条算余弦；算不出来（文本为空/长度不一致）的按最差排序，但不丢弃。
        val encoded = BooleanArray(bm25.size)
        val similarities = FloatArray(bm25.size) { index ->
            val text = bm25[index].text.ifBlank { bm25[index].snippet }
            val vector = vectorFor(text) ?: return@FloatArray -1f
            if (vector.size != queryVector.size) return@FloatArray -1f
            encoded[index] = true
            VectorMath.cosine(queryVector, vector)
        }

        val maxScore = bm25.maxOfOrNull { it.score }?.takeIf { it > 0.0 } ?: 1.0

        val ranked = bm25.indices
            .map { index ->
                val bm25Part = (bm25[index].score / maxScore).coerceIn(0.0, 1.0)
                // 余弦在 [-1,1]，映到 [0,1] 才能和 BM25 加权
                val vectorPart = ((similarities[index] + 1f) / 2f).toDouble().coerceIn(0.0, 1.0)
                bm25[index].copy(score = (1 - weight) * bm25Part + weight * vectorPart)
            }
            .sortedByDescending { it.score }
            .take(limit)

        return RerankOutcome(ranked, vectorContributed = encoded.any { it })
    }

    /**
     * 取一条文本的向量。
     *
     * 只截前 2000 字符：chunk 本来就小，超长文本截断对语义排序几乎没有影响，但能避免
     * 一条异常长的记录把整个查询拖到超时。
     */
    private suspend fun vectorFor(text: String): FloatArray? {
        if (text.isBlank()) return null
        // 文档侧向量的缓存键与查询侧分开：LiteRT 两侧前缀不同，同一个字符串会得到不同向量。
        val key = text.hashCode() * 31 + 1
        mutex.withLock { cache[key] }?.let { return it }
        val vector = runCatching {
            encoder.encode(text.take(2000), isQuery = false)
        }.getOrNull() ?: return null
        mutex.withLock { cache[key] = vector }
        return vector
    }
}
