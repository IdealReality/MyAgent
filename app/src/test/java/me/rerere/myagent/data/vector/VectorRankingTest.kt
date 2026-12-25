package me.rerere.myagent.data.vector

import me.rerere.myagent.data.db.dao.VectorScanRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 检索排序内核的判定表。
 *
 * 造几个 2 维向量，让余弦可以直接心算：查询 (1,0) 与 (1,0) 相同 → 1.0；(0,1) 正交 → 0.0；
 * (-1,0) 相反 → -1.0。这样断言的是「排序对不对」，而不是「代码跑没跑」。
 */
class VectorRankingTest {

    private fun row(id: Long, vector: FloatArray, dim: Int = vector.size) = VectorScanRow(
        id = id,
        collection = "default",
        source = "/workspace/doc-$id.md",
        chunkIndex = 0,
        title = "",
        text = "chunk $id",
        embedding = VectorCodec.encode(VectorCodec.normalize(vector)),
        dim = dim,
    )

    @Test
    fun `rows are ranked by cosine similarity`() {
        val query = VectorCodec.normalize(floatArrayOf(1f, 0f))
        val scored = listOf(
            row(1, floatArrayOf(0f, 1f)),
            row(2, floatArrayOf(1f, 0f)),
            row(3, floatArrayOf(-1f, 0f)),
        ).mapNotNull { r -> VectorRanking.score(query, r)?.let { VectorRanking.Scored(r, it) } }

        val top = VectorRanking.topK(scored, 3)

        assertEquals(listOf(2L, 1L, 3L), top.map { it.row.id })
        assertEquals(1f, top[0].score, 1e-6f)
        assertEquals(0f, top[1].score, 1e-6f)
        assertEquals(-1f, top[2].score, 1e-6f)
    }

    @Test
    fun `a row whose blob length disagrees with the query is not comparable`() {
        val query = VectorCodec.normalize(floatArrayOf(1f, 0f))

        assertNull(VectorRanking.score(query, row(1, floatArrayOf(1f, 0f, 0f))))
    }

    @Test
    fun `a row whose dim column lies about its blob is uncomparable`() {
        // blob 是 3 个 float，但列里写 2：读取端不能信列。
        val query = VectorCodec.normalize(floatArrayOf(1f, 0f))
        val lying = row(1, floatArrayOf(1f, 0f, 0f), dim = 2)

        assertNull(VectorRanking.score(query, lying))
    }

    @Test
    fun `top-k keeps the globally highest scores`() {
        val scored = (1..10).map { i ->
            VectorRanking.Scored(row(i.toLong(), floatArrayOf(i.toFloat(), 1f)), i.toFloat())
        }

        val top = VectorRanking.topK(scored, 3)

        assertEquals(listOf(10L, 9L, 8L), top.map { it.row.id })
    }

    @Test
    fun `top-k with zero asks for nothing`() {
        val scored = listOf(VectorRanking.Scored(row(1, floatArrayOf(1f, 0f)), 0.5f))

        assertEquals(emptyList<VectorRanking.Scored>(), VectorRanking.topK(scored, 0))
    }
}
