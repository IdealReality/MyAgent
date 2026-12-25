package me.rerere.myagent.ui.util

/**
 * Moves the item at [from] to [to] in this list, never throwing.
 *
 * Reorder callbacks get their indices from a `LazyColumn`, so they drift from the data list in two
 * ways: non-data rows (headers, empty-state rows) shift every index, and a drag released on the
 * drop indicator reports one past the last row. Unguarded `removeAt`/`add` on those crash the app
 * mid-gesture (`IndexOutOfBoundsException: Index 8 out of bounds for length 8`). An index outside
 * the list has no meaningful target, so the list comes back unchanged instead of throwing.
 *
 * [to] is clamped to the last index, so "drag to the bottom" still lands on the last row rather
 * than silently doing nothing.
 */
fun <T> List<T>.movedTo(from: Int, to: Int): List<T> {
    if (from !in indices) return this
    val target = to.coerceIn(0, lastIndex)
    if (from == target) return this
    return toMutableList().apply { add(target, removeAt(from)) }
}
