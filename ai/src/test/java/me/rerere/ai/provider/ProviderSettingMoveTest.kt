package me.rerere.ai.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The reported crash was `IndexOutOfBoundsException: Index 8 out of bounds for length 8` thrown
 * from `OpenAI.moveMove` while a drag finished. The UI now resolves indices by key, but the
 * provider-level move must also survive a stale index — it is called from gestures, and a throw
 * there kills the app mid-drag.
 */
class ProviderSettingMoveTest {

    private fun provider(vararg names: String) = ProviderSetting.OpenAI(
        models = names.map { Model(modelId = it, displayName = it) },
    )

    private fun ProviderSetting.order() = models.map { it.displayName }

    @Test
    fun `move reorders models`() {
        val moved = provider("a", "b", "c").moveMove(0, 2)
        assertEquals(listOf("b", "c", "a"), moved.order())
    }

    @Test
    fun `move to the very end of the list works`() {
        val moved = provider("a", "b", "c").moveMove(2, 2)
        assertEquals(listOf("a", "b", "c"), moved.order())
    }

    @Test
    fun `index one past the end leaves the list intact instead of crashing`() {
        val subject = provider("a", "b", "c")
        val moved = subject.moveMove(3, 3)
        assertEquals(listOf("a", "b", "c"), moved.order())
        assertSame(subject.models, moved.models)
    }

    @Test
    fun `out of range and negative indices leave the list intact`() {
        val subject = provider("a", "b", "c")
        assertEquals(listOf("a", "b", "c"), subject.moveMove(0, 3).order())
        assertEquals(listOf("a", "b", "c"), subject.moveMove(-1, 0).order())
        assertEquals(listOf("a", "b", "c"), subject.moveMove(8, 8).order())
    }

    @Test
    fun `move within an empty list is a no-op`() {
        val subject = provider()
        assertEquals(emptyList<String>(), subject.moveMove(0, 1).order())
    }
}
