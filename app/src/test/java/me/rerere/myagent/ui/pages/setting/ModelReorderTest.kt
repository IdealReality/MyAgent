package me.rerere.myagent.ui.pages.setting

import me.rerere.ai.provider.Model
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelReorderTest {

    private fun models(count: Int) = List(count) { index ->
        Model(modelId = "m$index", displayName = "m$index")
    }

    @Test
    fun `drop on a model row resolves by key`() {
        val list = models(8)
        assertEquals(5, reorderTargetIndex(list, list[5].id, toRow = 6))
    }

    @Test
    fun `drop one row past the last model lands on the last model`() {
        // row 8 with 8 models: header (row 0) + models (rows 1..8) → the reported crash.
        assertEquals(7, reorderTargetIndex(models(8), toKey = null, toRow = 8))
    }

    @Test
    fun `drop on the header means the first model`() {
        assertEquals(0, reorderTargetIndex(models(8), toKey = null, toRow = 0))
    }

    @Test
    fun `drop on the last model row lands on the last model`() {
        // row 8 is the last model row itself (header 0 + models 1..8).
        assertEquals(7, reorderTargetIndex(models(8), toKey = null, toRow = 8))
    }

    @Test
    fun `drop below the last row still lands on the last model`() {
        assertEquals(7, reorderTargetIndex(models(8), toKey = null, toRow = 9))
    }

    @Test
    fun `drop on a middle model row maps past the header`() {
        assertEquals(2, reorderTargetIndex(models(8), toKey = null, toRow = 3))
    }

    @Test
    fun `unknown key falls back to the row`() {
        assertEquals(2, reorderTargetIndex(models(8), toKey = "not-a-model", toRow = 3))
    }

    @Test
    fun `key hit wins over the row mapping regardless of header layout`() {
        // Key lookup must take priority: a drop whose target row is nonsense (999) but whose key
        // names a model has to land on that model, not on the clamped end of the list.
        val list = models(8)
        assertEquals(5, reorderTargetIndex(list, toKey = list[5].id, toRow = 999, headerRows = 1))
        assertEquals(5, reorderTargetIndex(list, toKey = list[5].id, toRow = 999, headerRows = 0))
    }

    @Test
    fun `empty list has no target`() {
        assertEquals(-1, reorderTargetIndex(emptyList(), toKey = null, toRow = 0))
    }

    @Test
    fun `layout without a header shifts by zero`() {
        // The header item is only composed when models is non-empty, so the caller passes 0 for a
        // list that has no header row; the same drop row then maps one row lower.
        val list = models(8)
        assertEquals(3, reorderTargetIndex(list, toKey = null, toRow = 3, headerRows = 0))
        assertEquals(7, reorderTargetIndex(list, toKey = null, toRow = 8, headerRows = 0))
        assertEquals(0, reorderTargetIndex(list, toKey = null, toRow = 0, headerRows = 0))
    }
}
