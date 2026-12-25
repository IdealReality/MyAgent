package me.rerere.myagent.ui.pages.setting

import me.rerere.ai.provider.Model

/**
 * Which model index a drop targets, given the dragged model ids and the drop row.
 *
 * The row comes from a `LazyColumn` and is not a model index: a "kinds" header sits above the
 * models, and a drag released on the drop indicator can report one row past the last model. The
 * crashed release (`IndexOutOfBoundsException: Index 8 out of bounds for length 8`) was exactly such
 * a row used directly as `removeAt` index.
 *
 * Returns -1 when there is nothing to target (empty list).
 */
internal fun reorderTargetIndex(
    models: List<Model>,
    toKey: Any?,
    toRow: Int,
    headerRows: Int = 1,
): Int {
    if (models.isEmpty()) return -1
    if (toKey != null) {
        val byKey = models.indexOfFirst { it.id == toKey }
        if (byKey >= 0) return byKey
    }
    // Dropped on a non-model row: above the first model (the header) means "move to the top", and
    // at or below the last model (drop indicator) means "move to the end".
    return when {
        toRow < headerRows -> 0
        toRow >= headerRows + models.size -> models.lastIndex
        else -> (toRow - headerRows).coerceIn(0, models.lastIndex)
    }
}
