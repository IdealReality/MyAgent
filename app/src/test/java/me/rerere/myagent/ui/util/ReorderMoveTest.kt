package me.rerere.myagent.ui.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ReorderMoveTest {

    private val subject = listOf("a", "b", "c")

    @Test
    fun `moves an item forward`() {
        assertEquals(listOf("b", "c", "a"), subject.movedTo(0, 2))
    }

    @Test
    fun `moves an item backward`() {
        assertEquals(listOf("c", "a", "b"), subject.movedTo(2, 0))
    }

    @Test
    fun `drop indicator one past the end lands on the last row`() {
        assertEquals(listOf("b", "c", "a"), subject.movedTo(0, 3))
    }

    @Test
    fun `negative target clamps to the first row`() {
        // A header row above the data shifts indices by one; dragging onto it can report -1.
        assertEquals(listOf("c", "a", "b"), subject.movedTo(2, -1))
    }

    @Test
    fun `source out of range leaves the list untouched`() {
        assertSame(subject, subject.movedTo(3, 0))
        assertSame(subject, subject.movedTo(-1, 0))
    }

    @Test
    fun `same position leaves the list untouched`() {
        assertSame(subject, subject.movedTo(1, 1))
    }

    @Test
    fun `empty list is a no-op`() {
        assertEquals(emptyList<String>(), emptyList<String>().movedTo(0, 0))
    }
}
