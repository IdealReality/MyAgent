package me.rerere.myagent.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `planFtsNodeSync` decides which `message_fts` rows follow a storage write. The projection is
 * only correct if, for every storage plan shape, "delete these node ids then insert those"
 * reproduces exactly what a full rebuild would contain — so each case pins the two id sets.
 */
class FtsNodeSyncPlanTest {

    private fun ids(vararg names: String) = names.toList()

    private fun rewritePlan(deleteFrom: Int?, rewrite: List<Int>, insertFrom: Int, newCount: Int) =
        MessageNodeWritePlan(deleteFrom, rewrite, insertFrom, newCount)

    @Test
    fun `streaming tail rewrite reindexes only the tail node`() {
        val old = ids("a", "b", "c")
        val plan = planMessageNodeTailRewrite(old, old)!!

        val fts = planFtsNodeSync(old, old, plan)

        assertEquals(setOf("c"), fts.deleteNodeIds)
        assertEquals(setOf("c"), fts.insertNodeIds)
    }

    @Test
    fun `appended node is inserted and the tail is refreshed`() {
        val old = ids("a", "b")
        val new = ids("a", "b", "c")
        val plan = planMessageNodeTailRewrite(old, new)!!

        val fts = planFtsNodeSync(old, new, plan)

        assertEquals(setOf("b"), fts.deleteNodeIds)
        assertEquals(setOf("b", "c"), fts.insertNodeIds)
    }

    @Test
    fun `truncated nodes are deleted and never reinserted`() {
        val old = ids("a", "b", "c")
        val new = ids("a")
        val plan = planMessageNodeWrites(old, new) { false }

        val fts = planFtsNodeSync(old, new, plan)

        assertEquals(setOf("b", "c"), fts.deleteNodeIds)
        assertTrue(fts.insertNodeIds.isEmpty())
    }

    @Test
    fun `edited node is deleted and reinserted`() {
        val old = ids("a", "b", "c")
        val plan = planMessageNodeWrites(old, old) { it == 1 }

        val fts = planFtsNodeSync(old, old, plan)

        assertEquals(setOf("b"), fts.deleteNodeIds)
        assertEquals(setOf("b"), fts.insertNodeIds)
    }

    @Test
    fun `replaced suffix deletes old ids and inserts new ones`() {
        val old = ids("a", "b", "c")
        val new = ids("a", "x")
        val plan = planMessageNodeWrites(old, new) { false }

        val fts = planFtsNodeSync(old, new, plan)

        assertEquals(setOf("b", "c"), fts.deleteNodeIds)
        assertEquals(setOf("x"), fts.insertNodeIds)
    }

    @Test
    fun `full rewrite touches every stored and wanted id`() {
        val old = ids("a", "b")
        val new = ids("a", "b")
        val plan = rewritePlan(deleteFrom = 0, rewrite = emptyList(), insertFrom = 0, newCount = 2)

        val fts = planFtsNodeSync(old, new, plan)

        assertEquals(setOf("a", "b"), fts.deleteNodeIds)
        assertEquals(setOf("a", "b"), fts.insertNodeIds)
    }

    @Test
    fun `unchanged conversation plans no projection work`() {
        val old = ids("a", "b")
        val plan = planMessageNodeWrites(old, old) { false }

        val fts = planFtsNodeSync(old, old, plan)

        assertTrue(fts.isEmpty)
    }

    @Test
    fun `empty storage inserts everything`() {
        val new = ids("a", "b")
        val plan = planMessageNodeWrites(emptyList(), new) { false }

        val fts = planFtsNodeSync(emptyList(), new, plan)

        assertTrue(fts.deleteNodeIds.isEmpty())
        assertEquals(setOf("a", "b"), fts.insertNodeIds)
    }

    /**
     * 长会话的流式收尾：FTS 同步集合必须只含最后一篇，不能随消息数增长——否则「真的只同步
     * 本轮节点」这条修复会在长会话上退化成整篇重建。
     */
    @Test
    fun `final streaming flush of a long conversation touches only the tail node`() {
        val old = (1..25).map { "n$it" }
        val plan = planMessageNodeTailRewrite(old, old)!!

        val fts = planFtsNodeSync(old, old, plan)

        assertEquals(setOf("n25"), fts.deleteNodeIds)
        assertEquals(setOf("n25"), fts.insertNodeIds)
    }

    /**
     * 流式期间发生了不该发生的变化（节点的 id 不再满足前缀关系，例如中途换了分支）：快速路径
     * 返回 null，精确计划只同步被替换的后缀，而不是整篇重建。
     */
    @Test
    fun `mid-stream id divergence falls back to the exact plan for the replaced suffix`() {
        val old = ids("a", "b", "c", "d")
        val new = ids("a", "edited", "c", "d")

        // 快速路径拒绝这次变化（ids 不再满足前缀关系）。
        assertTrue(planMessageNodeTailRewrite(old, new) == null)

        val plan = planMessageNodeWrites(old, new) { it == 1 }
        val fts = planFtsNodeSync(old, new, plan)

        // 位置 1 之后整体替换：删 b/c/d，插 edited/c/d（c、d 的 id 没变但位置前移，按位置重写）。
        assertEquals(setOf("b", "c", "d"), fts.deleteNodeIds)
        assertEquals(setOf("edited", "c", "d"), fts.insertNodeIds)
    }
}
