package me.rerere.myagent.data.vector

import me.rerere.myagent.data.db.dao.VectorScanRow

/**
 * 一次检索要过几千行，排序逻辑本身值得单独验证：它决定「哪一条被返回」，而错的方向不会抛
 * 异常——只会返回一堆看着合理的错结果。
 *
 * 纯函数，不碰 Room/Android，可以由 JVM 单测直接钉住三条前提：维度不一致的行被跳过、
 * 分数下限生效、跨页累积后仍然是全局 top-k。
 */
internal object VectorRanking {

    data class Scored(val row: VectorScanRow, val score: Float)

    /**
     * 一行的相似度；这一行不可比（blob 长度不是整数组、维度与查询不同）时返回 null。
     *
     * 不可比就跳过而不是给 0 分：0 分在余弦里是「正交」，会作为一条合法命中混进结果，
     * 而真正的情况是这行属于另一个模型/维度，根本没有可比性。
     */
    fun score(query: FloatArray, row: VectorScanRow): Float? {
        if (row.embedding.size != VectorCodec.byteSize(query.size)) return null
        val vector = runCatching { VectorCodec.decode(row.embedding) }.getOrNull() ?: return null
        if (vector.size != query.size) return null
        return VectorCodec.dot(query, vector)
    }

    /** 稳定按分数降序取前 [k] 条。 */
    fun topK(scored: List<Scored>, k: Int): List<Scored> =
        scored.sortedByDescending { it.score }.take(k.coerceAtLeast(0))
}
