package me.rerere.myagent.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The write plan is the only thing standing between "conversation appended a message" and a
 * full rewrite of every node row. These cases pin the four shapes the repository actually
 * produces: stream tail growth, append, in-place edit, and truncation.
 */
class MessageNodeWritePlanTest {

    private fun ids(vararg names: String) = names.toList()

    @Test
    fun `stream tail growth rewrites only the last row`() {
        val old = ids("a", "b", "c")
        val new = ids("a", "b", "c")

        val plan = planMessageNodeTailRewrite(old, new)

        assertEquals(MessageNodeWritePlan(null, listOf(2), 3, 3), plan)
    }

    @Test
    fun `stream append after the stored tail rewrites one row and inserts the rest`() {
        val plan = planMessageNodeTailRewrite(ids("a", "b"), ids("a", "b", "c", "d"))

        assertEquals(MessageNodeWritePlan(null, listOf(1), 2, 4), plan)
    }

    @Test
    fun `stream fast path refuses a truncated list`() {
        assertNull(planMessageNodeTailRewrite(ids("a", "b", "c"), ids("a", "b")))
    }

    @Test
    fun `stream fast path refuses when an earlier node was replaced`() {
        assertNull(planMessageNodeTailRewrite(ids("a", "b", "c"), ids("a", "x", "c")))
    }

    @Test
    fun `stream fast path on an empty table inserts everything`() {
        assertEquals(MessageNodeWritePlan(null, emptyList(), 0, 2), planMessageNodeTailRewrite(emptyList(), ids("a", "b")))
    }

    @Test
    fun `exact plan rewrites only rows whose body changed`() {
        val old = ids("a", "b", "c")
        val changedBodies = setOf(1)

        val plan = planMessageNodeWrites(old, old) { index -> index in changedBodies }

        assertEquals(MessageNodeWritePlan(null, listOf(1), 3, 3), plan)
    }

    @Test
    fun `exact plan on unchanged content is empty`() {
        val old = ids("a", "b")
        val plan = planMessageNodeWrites(old, old) { false }

        assertTrue(plan.isEmpty)
    }

    @Test
    fun `exact plan truncates from the first missing node`() {
        val plan = planMessageNodeWrites(ids("a", "b", "c"), ids("a"), differs = { false })

        assertEquals(MessageNodeWritePlan(1, emptyList(), 1, 1), plan)
    }

    @Test
    fun `exact plan replaces the divergent suffix`() {
        val plan = planMessageNodeWrites(ids("a", "b", "c"), ids("a", "x"), differs = { false })

        assertEquals(MessageNodeWritePlan(1, emptyList(), 1, 2), plan)
    }

    @Test
    fun `exact plan on an empty table inserts everything`() {
        val plan = planMessageNodeWrites(emptyList(), ids("a", "b"), differs = { false })

        assertEquals(MessageNodeWritePlan(null, emptyList(), 0, 2), plan)
    }

    @Test
    fun `common prefix stops at the first mismatch`() {
        assertEquals(2, commonNodePrefix(ids("a", "b", "c"), ids("a", "b", "z")))
        assertEquals(0, commonNodePrefix(ids("a"), ids("b")))
        assertEquals(1, commonNodePrefix(ids("a"), ids("a", "b")))
    }
}
