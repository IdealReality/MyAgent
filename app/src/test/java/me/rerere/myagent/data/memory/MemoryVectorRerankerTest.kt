package me.rerere.myagent.data.memory

import kotlinx.coroutines.runBlocking
import me.rerere.myagent.data.vector.VectorEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 向量重排的判定表。
 *
 * 用一个按关键词给向量的假编码器：查询与「腕环」同向、与「冷敷」正交。这样能证明的
 * 正是融合本身——BM25 把「冷敷」排在前面，重排要把它压下去。
 *
 * 不碰 [me.rerere.llamacpp.LlamaCppEmbedder]：它载入时用 `android.util.JSONObject` 做
 * 内存预检，JVM 单测里那个 API 返回默认值，`weights_bytes = 0` 会被判成「模型不可量」。
 */
class MemoryVectorRerankerTest {

    /** 假编码器：关键词 → 固定方向。 */
    private class FakeEncoder(private val initiallyLoaded: Boolean = true) :
        VectorEncoder {
        private var loaded = initiallyLoaded

        override val ready: Boolean get() = loaded

        override suspend fun load(path: String) {
            loaded = true
        }

        override suspend fun encode(text: String, isQuery: Boolean): FloatArray = when {
            text.contains("腕环") || text.contains("手腕") -> floatArrayOf(1f, 0f, 0f)
            text.contains("冷敷") -> floatArrayOf(0f, 1f, 0f)
            else -> floatArrayOf(0f, 0f, 1f)
        }

        override suspend fun unload() {
            loaded = false
        }
    }

    private fun hit(id: String, text: String, score: Double = 1.0) = MemoryHit(
        docId = id,
        layer = "L2",
        title = id,
        path = "/mem/$id.md",
        startLine = 0,
        snippet = text,
        score = score,
        text = text,
        scope = "a-test",
    )

    private fun candidates() = listOf(
        hit("cold", "伤口用冷敷和渠水敷了一遍，血止住了。"),
        hit("band", "她手腕上的腕环被划掉了一个名字。"),
    )

    @Test
    fun `vector rerank promotes the semantic match`() = runBlocking {
        val reranker = MemoryVectorReranker(FakeEncoder())

        val ranked = reranker.rerank("她手腕上的东西是什么", candidates(), limit = 2, weight = 0.5f)

        assertEquals("band", ranked.first().docId)
    }

    @Test
    fun `zero weight keeps the bm25 order`() = runBlocking {
        val reranker = MemoryVectorReranker(FakeEncoder())

        val ranked = reranker.rerank("她手腕上的东西是什么", candidates(), limit = 2, weight = 0f)

        assertEquals("cold", ranked.first().docId)
    }

    @Test
    fun `an unloaded encoder falls back to the bm25 order`() = runBlocking {
        val reranker = MemoryVectorReranker(FakeEncoder(initiallyLoaded = false))

        val ranked = reranker.rerank("她手腕上的东西是什么", candidates(), limit = 1)

        assertEquals(listOf("cold"), ranked.map { it.docId })
    }

    @Test
    fun `rerank never returns more than the requested limit`() = runBlocking {
        val reranker = MemoryVectorReranker(FakeEncoder())
        val bm25 = (1..10).map { hit("d$it", "第 $it 条记录，腕环。") }

        val ranked = reranker.rerank("腕环", bm25, limit = 3)

        assertEquals(3, ranked.size)
    }

    @Test
    fun `rerank keeps every candidate when the limit is wide enough`() = runBlocking {
        val reranker = MemoryVectorReranker(FakeEncoder())
        val bm25 = (1..5).map { hit("d$it", "第 $it 条记录，腕环。") }

        val ranked = reranker.rerank("腕环", bm25, limit = 5)

        assertEquals(5, ranked.size)
        assertTrue(ranked.all { it.docId.startsWith("d") })
    }

    @Test
    fun `the query goes in as a query and the candidates go in as documents`() = runBlocking {
        val roles = mutableListOf<Boolean>()
        val encoder = object : VectorEncoder {
            override val ready: Boolean get() = true
            override suspend fun load(path: String) = Unit
            override suspend fun encode(text: String, isQuery: Boolean): FloatArray {
                roles += isQuery
                return floatArrayOf(1f, 0f)
            }
            override suspend fun unload() = Unit
        }

        MemoryVectorReranker(encoder).rerank("腕环", candidates(), limit = 2)

        assertEquals(true, roles.first())
        assertTrue(roles.drop(1).all { !it })
    }

    @Test
    fun `a working encoder reports that the vector contributed`() = runBlocking {
        val outcome = MemoryVectorReranker(FakeEncoder())
            .rerankWithStatus("腕环", candidates(), limit = 2)

        assertTrue(outcome.vectorContributed)
    }

    @Test
    fun `an encoder that throws is reported as no vector contribution`() = runBlocking {
        val broken = object : VectorEncoder {
            override val ready: Boolean get() = true
            override suspend fun load(path: String) = Unit
            override suspend fun encode(text: String, isQuery: Boolean): FloatArray =
                throw IllegalStateException("native embed failed")
            override suspend fun unload() = Unit
        }

        val outcome = MemoryVectorReranker(broken).rerankWithStatus("腕环", candidates(), limit = 2)

        assertEquals(false, outcome.vectorContributed)
        assertEquals(listOf("cold", "band"), outcome.hits.map { it.docId })
    }

    @Test
    fun `zero weight or a single candidate reports no vector contribution`() = runBlocking {
        val reranker = MemoryVectorReranker(FakeEncoder())

        assertEquals(
            false,
            reranker.rerankWithStatus("腕环", candidates(), limit = 2, weight = 0f).vectorContributed,
        )
        assertEquals(
            false,
            reranker.rerankWithStatus("腕环", candidates().take(1), limit = 2).vectorContributed,
        )
    }

    @Test
    fun `empty candidates return empty`() = runBlocking {
        val reranker = MemoryVectorReranker(FakeEncoder())

        val ranked = reranker.rerank("腕环", emptyList(), limit = 5)

        assertTrue(ranked.isEmpty())
    }
}
