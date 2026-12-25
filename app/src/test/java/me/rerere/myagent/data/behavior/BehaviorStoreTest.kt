package me.rerere.myagent.data.behavior

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BehaviorStoreTest {

    private lateinit var root: File
    private lateinit var store: BehaviorStore

    @Before
    fun setUp() {
        root = Files.createTempDirectory("behavior-store").toFile()
        store = BehaviorStore(root)
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun event(
        ts: Long,
        action: String,
        source: String = BehaviorEvent.SOURCE_AGENT,
        kind: String = BehaviorEvent.KIND_TOOL,
        target: String = "",
        detail: String = "",
        ok: Boolean = true,
    ) = BehaviorEvent(
        id = "b-$ts-$action",
        ts = ts,
        source = source,
        kind = kind,
        action = action,
        target = target,
        detail = detail,
        ok = ok,
    )

    @Test
    fun `append then read returns newest first`() {
        store.append("a-1", event(1_000, "first"))
        store.append("a-1", event(2_000, "second"))
        store.append("a-1", event(3_000, "third"))

        val read = store.readScope("a-1", limit = 10).map { it.action }
        assertEquals(listOf("third", "second", "first"), read)
    }

    @Test
    fun `read merges scopes by time and keeps scope labels`() {
        store.append("a-1", event(1_000, "own"))
        store.append("__global__", event(2_000, "shared-page", source = BehaviorEvent.SOURCE_UI, kind = BehaviorEvent.KIND_PAGE))

        val hits = store.read(listOf("a-1", "__global__"), limit = 10)
        assertEquals(listOf("shared-page", "own"), hits.map { it.event.action })
        assertEquals("__global__", hits[0].scope)
        assertEquals("a-1", hits[1].scope)
    }

    @Test
    fun `read honors limit across files`() {
        repeat(20) { i -> store.append("a-1", event(1_000L + i, "e$i")) }

        val hits = store.readScope("a-1", limit = 5)
        assertEquals(5, hits.size)
        assertEquals("e19", hits.first().action)
    }

    /**
     * 回归：月份文件按名字升序，早期实现从最旧月份读、读满就 break，
     * 会让「最近 3 条」的注入整段落在旧月份上。
     */
    @Test
    fun `readScope takes the newest month first when the limit is small`() {
        val october = millis(2026, 10, 15)
        val november = millis(2026, 11, 20)
        repeat(3) { i -> store.append("a-1", event(october + i, "old-$i")) }
        repeat(3) { i -> store.append("a-1", event(november + i, "new-$i")) }

        val hits = store.readScope("a-1", limit = 3)
        assertEquals(listOf("new-2", "new-1", "new-0"), hits.map { it.action })
        assertTrue("all hits must come from the newest month", hits.all { it.ts >= november })
    }

    @Test
    fun `readScope merges both months when the limit allows`() {
        val october = millis(2026, 10, 15)
        val november = millis(2026, 11, 20)
        store.append("a-1", event(october, "old"))
        store.append("a-1", event(november, "new"))

        assertEquals(listOf("new", "old"), store.readScope("a-1", limit = 10).map { it.action })
    }

    private fun millis(year: Int, month: Int, day: Int): Long =
        java.time.LocalDateTime.of(year, month, day, 12, 0)
            .atZone(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()

    @Test
    fun `search matches action target and detail`() {
        store.append("a-1", event(1_000, "workspace_shell", target = "/data/x.txt"))
        store.append("a-1", event(2_000, "memory_recall", detail = "折叠 section"))
        store.append("a-1", event(3_000, "web_search", target = "https://example.com"))

        assertEquals("workspace_shell", store.search(listOf("a-1"), "data", 10).first().event.action)
        assertEquals("memory_recall", store.search(listOf("a-1"), "折叠", 10).first().event.action)
        assertEquals("web_search", store.search(listOf("a-1"), "example.com", 10).first().event.action)
        assertTrue(store.search(listOf("a-1"), "nothing-matches-this", 10).isEmpty())
    }

    @Test
    fun `search filters by sinceDays`() {
        val now = System.currentTimeMillis()
        store.append("a-1", event(now - 40L * 86_400_000L, "old-action"))
        store.append("a-1", event(now, "new-action"))

        val recent = store.search(listOf("a-1"), "", 10, sinceDays = 7).map { it.event.action }
        assertEquals(listOf("new-action"), recent)
    }

    @Test
    fun `delete removes exactly one event`() {
        store.append("a-1", event(1_000, "keep"))
        store.append("a-1", event(2_000, "drop"))

        assertTrue(store.delete("a-1", "b-2000-drop"))
        assertEquals(listOf("keep"), store.readScope("a-1", 10).map { it.action })
        assertFalse(store.delete("a-1", "b-2000-drop"))
    }

    @Test
    fun `clear empties every month file`() {
        store.append("a-1", event(1_000, "one"))
        store.append("a-1", event(System.currentTimeMillis(), "two"))

        assertTrue(store.clear("a-1"))
        assertTrue(store.readScope("a-1", 10).isEmpty())
        assertEquals(0, store.sizeOf("a-1"))
    }

    @Test
    fun `oversized month file is pruned and keeps the newest lines`() {
        // 每条 ~140 字节 → 6000 条远超 512KB 上限，写入过程中会多次裁剪。
        val base = 1_700_000_000_000L
        repeat(6000) { i -> store.append("a-1", event(base + i, "action-$i", detail = "x".repeat(60))) }

        val remaining = store.sizeOf("a-1")
        assertTrue("pruning should keep at least one window: $remaining", remaining >= BehaviorStore.KEEP_LINES_AFTER_PRUNE)
        assertTrue("pruning should drop history: $remaining", remaining < 6000)

        val bytes = store.dirFor("a-1").listFiles()!!.sumOf { it.length() }
        assertTrue("file must stay near the cap, was $bytes", bytes <= BehaviorStore.MAX_FILE_BYTES + 4_096)

        assertEquals("action-5999", store.readScope("a-1", 1).first().action)
        val actions = store.readScope("a-1", BehaviorStore.MAX_READ_EVENTS).map { it.action }
        assertFalse("oldest lines should be gone", actions.contains("action-0"))
    }
}
