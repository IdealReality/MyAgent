package me.rerere.myagent.data.memory

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.myagent.data.vector.VectorStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 记忆向量的**按文档指纹增量**回归测试。
 *
 * 旧实现用一个整集合 token 当游标：任何一篇文档变化都会把游标归零，于是「最后一篇改了一行」
 * 会把前 24 篇全部重新编码。这里的每个用例都盯着「实际调用了哪些 source 的 putChunks」，
 * 因为那正是编码开销的来源；只看返回的计数无法发现重复编码。
 */
class MemoryVectorIndexIncrementalTest {

    /** 内存版向量库：记录每次 putChunks 的来源与顺序，用来数编码次数。 */
    private class FakeSink : MemoryVectorSink {
        /** collection → source → 块文本 */
        val rows = HashMap<String, HashMap<String, List<String>>>()

        /** 实际发生过的 putChunks 顺序：(collection, source)。 */
        val putCalls = mutableListOf<Pair<String, String>>()

        val cleared = mutableListOf<String>()

        /** 累计成功写入次数（解码器可用性由 [maxPutsBeforeFailure] 模拟）。 */
        private var putCount = 0

        /** 编码器最多成功写几次就返回 -1（模拟编码失败/模型卸载）。 */
        var maxPutsBeforeFailure: Int = Int.MAX_VALUE

        override suspend fun putChunks(
            collection: String,
            source: String,
            sourceKind: String,
            chunks: List<VectorStore.Chunk>,
        ): Int {
            if (putCount >= maxPutsBeforeFailure) return -1
            putCount++
            putCalls.add(collection to source)
            rows.getOrPut(collection) { HashMap() }[source] = chunks.map { it.text }
            return chunks.size
        }

        override suspend fun sources(collection: String, limit: Int): List<VectorStore.SourceStats> =
            rows[collection].orEmpty().entries.take(limit).map { (source, chunks) ->
                VectorStore.SourceStats(
                    source = source,
                    sourceKind = MemoryVectorIndex.SOURCE_KIND_MEMORY,
                    chunks = chunks.size,
                    dim = 1,
                    model = "fake",
                    updatedAt = 0L,
                )
            }

        override suspend fun deleteSource(collection: String, source: String): Int {
            val removed = rows[collection]?.remove(source) != null
            return if (removed) 1 else 0
        }

        override suspend fun clearCollection(collection: String): Int {
            cleared.add(collection)
            val removed = rows.remove(collection)?.size ?: 0
            return removed
        }

        override suspend fun searchInPrefix(
            prefix: String,
            query: String,
            k: Int,
        ): VectorStore.SearchResult = VectorStore.SearchResult(
            hits = emptyList(),
            queried = 0,
            staleChunks = 0,
            model = "fake",
            dim = 1,
            collections = emptyList(),
        )

        fun has(collection: String, source: String): Boolean = rows[collection]?.containsKey(source) == true
    }

    private fun doc(
        id: String,
        text: String,
        layer: String = "L2",
        path: String = "/memory/$id.md",
    ) = IndexDoc(
        id = id,
        layer = layer,
        title = "doc $id",
        text = text,
        path = path,
        scope = "self",
        scopeId = "scope-1",
    )

    private fun docs(count: Int): List<IndexDoc> =
        (1..count).map { doc("d$it", "content of document $it") }

    @Test
    fun `first sync stops at the per-run budget and the next run finishes`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val all = docs(MemoryVectorIndex.SYNC_DOCS_PER_RUN + 1)

        val first = index.sync("scope-1", all)
        assertEquals(MemoryVectorIndex.SYNC_DOCS_PER_RUN, first.indexedDocs)
        assertEquals(1, first.remainingDocs)
        assertTrue(first.encoderAvailable)
        assertEquals(MemoryVectorIndex.SYNC_DOCS_PER_RUN, sink.putCalls.size)

        val second = index.sync("scope-1", all)
        assertEquals(1, second.indexedDocs)
        assertEquals(0, second.remainingDocs)
        assertEquals(all.size, sink.putCalls.size)
    }

    /**
     * 验收判据：25+ 文档里最后一篇变更时，只编码这一篇，不重复编码前面的文档。
     */
    @Test
    fun `changing the last of many documents re-encodes only that document`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val all = docs(MemoryVectorIndex.SYNC_DOCS_PER_RUN + 1)

        // 两轮把 25 篇全部索引完。
        index.sync("scope-1", all)
        index.sync("scope-1", all)
        assertEquals(all.size, sink.putCalls.size)
        sink.putCalls.clear()

        val changed = all.toMutableList()
        changed[changed.lastIndex] = changed.last().copy(text = "an updated sentence")
        val report = index.sync("scope-1", changed)

        assertEquals(1, report.indexedDocs)
        assertEquals(0, report.remainingDocs)
        assertEquals(listOf(memorySourceOf(changed.last())), sink.putCalls.map { it.second })
    }

    @Test
    fun `changing an early document does not reset progress of the unindexed tail`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val all = docs(MemoryVectorIndex.SYNC_DOCS_PER_RUN + 6)

        // 第一轮只编了前 24 篇，后 6 篇还在排队。
        index.sync("scope-1", all)
        assertEquals(MemoryVectorIndex.SYNC_DOCS_PER_RUN, sink.putCalls.size)
        sink.putCalls.clear()

        val changed = all.toMutableList()
        changed[0] = changed[0].copy(text = "first document changed")
        val report = index.sync("scope-1", changed)

        // 待办 = 变了的第 1 篇 + 还没编过的后 6 篇；中间 2..24 一篇都不重编。
        assertEquals(7, report.indexedDocs)
        assertEquals(0, report.remainingDocs)
        val encoded = sink.putCalls.map { it.second }
        assertEquals(7, encoded.size)
        assertEquals(memorySourceOf(changed[0]), encoded.first())
        assertEquals(all.drop(MemoryVectorIndex.SYNC_DOCS_PER_RUN).map(::memorySourceOf), encoded.drop(1))
    }

    @Test
    fun `changing an early document only re-encodes that document`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val all = docs(MemoryVectorIndex.SYNC_DOCS_PER_RUN)
        index.sync("scope-1", all)
        sink.putCalls.clear()

        val changed = all.toMutableList()
        changed[3] = changed[3].copy(text = "rewritten")
        val report = index.sync("scope-1", changed)

        assertEquals(1, report.indexedDocs)
        assertEquals(listOf(memorySourceOf(changed[3])), sink.putCalls.map { it.second })
    }

    @Test
    fun `empty document drops its chunks and is not re-encoded afterwards`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val original = doc("d1", "some real content")
        index.sync("scope-1", listOf(original))
        assertTrue(sink.has("memory:scope-1", memorySourceOf(original)))

        val emptied = original.copy(text = "")
        val report = index.sync("scope-1", listOf(emptied))
        assertEquals(1, report.indexedDocs)
        assertEquals(0, report.chunks)
        assertFalse(sink.has("memory:scope-1", memorySourceOf(emptied)))

        sink.putCalls.clear()
        val again = index.sync("scope-1", listOf(emptied))
        assertEquals(0, again.indexedDocs)
        assertTrue(sink.putCalls.isEmpty())
    }

    @Test
    fun `only headings counts as an empty document`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val original = doc("d1", "body text")
        index.sync("scope-1", listOf(original))

        val headingOnly = original.copy(text = "# just a heading\n\n## another")
        val report = index.sync("scope-1", listOf(headingOnly))
        assertEquals(1, report.indexedDocs)
        assertEquals(0, report.chunks)
        assertFalse(sink.has("memory:scope-1", memorySourceOf(original)))
    }

    @Test
    fun `removed document's source is deleted`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val keep = doc("keep", "kept content")
        val drop = doc("drop", "removed content")
        index.sync("scope-1", listOf(keep, drop))
        assertTrue(sink.has("memory:scope-1", memorySourceOf(drop)))

        val report = index.sync("scope-1", listOf(keep))
        assertEquals(0, report.indexedDocs)
        assertFalse(sink.has("memory:scope-1", memorySourceOf(drop)))
        assertTrue(sink.has("memory:scope-1", memorySourceOf(keep)))
    }

    @Test
    fun `path change re-encodes and removes the old source`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val original = doc("d1", "content", path = "/memory/old.md")
        index.sync("scope-1", listOf(original))
        sink.putCalls.clear()

        val moved = original.copy(path = "/memory/new.md")
        val report = index.sync("scope-1", listOf(moved))

        assertEquals(1, report.indexedDocs)
        assertEquals(listOf(memorySourceOf(moved)), sink.putCalls.map { it.second })
        assertFalse(sink.has("memory:scope-1", memorySourceOf(original)))
        assertTrue(sink.has("memory:scope-1", memorySourceOf(moved)))
    }

    @Test
    fun `layer change re-encodes the document`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val original = doc("d1", "content", layer = "L2")
        index.sync("scope-1", listOf(original))
        sink.putCalls.clear()

        val report = index.sync("scope-1", listOf(original.copy(layer = "L3")))

        assertEquals(1, report.indexedDocs)
        assertEquals(listOf(memorySourceOf(original)), sink.putCalls.map { it.second })
    }

    @Test
    fun `title-only change does not re-encode anything`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val original = doc("d1", "content")
        index.sync("scope-1", listOf(original))
        sink.putCalls.clear()

        val report = index.sync("scope-1", listOf(original.copy(title = "renamed")))

        assertEquals(0, report.indexedDocs)
        assertTrue(sink.putCalls.isEmpty())
    }

    @Test
    fun `encoder failure leaves the failed doc pending and a retry encodes the rest`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val all = docs(3)
        sink.maxPutsBeforeFailure = 1

        val failed = index.sync("scope-1", all)
        assertFalse(failed.encoderAvailable)
        assertEquals(1, failed.indexedDocs)
        assertEquals(2, failed.remainingDocs)

        sink.maxPutsBeforeFailure = Int.MAX_VALUE
        sink.putCalls.clear()
        val retry = index.sync("scope-1", all)
        assertTrue(retry.encoderAvailable)
        assertEquals(2, retry.indexedDocs)
        assertEquals(0, retry.remainingDocs)
        // 只重试没写成的两篇，已经成功的第一篇不再编码。
        assertEquals(all.drop(1).map(::memorySourceOf), sink.putCalls.map { it.second })
    }

    @Test
    fun `empty document list clears the collection`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        index.sync("scope-1", docs(2))

        val report = index.sync("scope-1", emptyList())

        assertEquals(0, report.indexedDocs)
        assertEquals(0, report.remainingDocs)
        assertTrue(sink.rows["memory:scope-1"].isNullOrEmpty())
        assertTrue("memory:scope-1" in sink.cleared)
    }

    @Test
    fun `scopes keep independent incremental state`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val selfDoc = doc("self", "self content")
        val sharedDoc = doc("shared", "shared content")
        index.sync("scope-a", listOf(selfDoc))
        index.sync("scope-b", listOf(sharedDoc))
        sink.putCalls.clear()

        index.sync("scope-a", listOf(selfDoc))
        index.sync("scope-b", listOf(sharedDoc))
        assertTrue(sink.putCalls.isEmpty())

        index.sync("scope-a", listOf(selfDoc.copy(text = "changed")))
        assertEquals(1, sink.putCalls.size)
        assertEquals("memory:scope-a", sink.putCalls.single().first)
    }

    @Test
    fun `concurrent syncs of the same scope encode each document once`() = runBlocking {
        val sink = FakeSink()
        val index = MemoryVectorIndex(sink)
        val all = docs(5)

        coroutineScope {
            launch { index.sync("scope-1", all) }
            launch { index.sync("scope-1", all) }
        }

        assertEquals(all.size, sink.putCalls.size)
    }

    @Test
    fun `planMemorySync respects a zero budget without losing the work`() {
        val all = docs(2)
        val plan = planMemorySync(
            docs = all,
            indexedFingerprints = emptyMap(),
            indexedSources = emptyMap(),
            budget = 0,
        )

        assertTrue(plan.docsToEncode.isEmpty())
        assertEquals(2, plan.remainingDocs)
    }

    @Test
    fun `planMemorySync collapses duplicate document ids`() {
        val first = doc("d1", "first")
        val last = doc("d1", "last")
        val plan = planMemorySync(
            docs = listOf(first, last),
            indexedFingerprints = emptyMap(),
            indexedSources = emptyMap(),
            budget = 10,
        )

        assertEquals(listOf(last), plan.docsToEncode)
    }
}
