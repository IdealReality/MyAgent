package me.rerere.myagent.data.db

/**
 * One stored row of `message_node`, reduced to the fields a write plan compares.
 *
 * Deliberately free of Room/Android types: the planning logic below is exercised by plain JVM
 * unit tests (this module has no Robolectric or mocking library), and the repository adapts
 * [NodeSnapshot] to/from [me.rerere.myagent.data.db.entity.MessageNodeEntity].
 */
data class NodeSnapshot(
    val id: String,
    val nodeIndex: Int,
    val body: String,
    val selectIndex: Int,
)

/**
 * Minimal set of row writes that turns the stored node list into the wanted one.
 *
 * Rows are compared by position: `old[0..common)` and `new[0..common)` carry the same node ids,
 * so a row only needs rewriting when its index, JSON body or selected branch actually changed.
 * Everything after `common` is deleted from the old side and inserted from the new side.
 */
internal data class MessageNodeWritePlan(
    /** Delete old rows with `node_index >= this`. `null` = nothing to delete. */
    val deleteFromOldIndex: Int?,
    /** New rows to UPDATE in place (id already exists). */
    val rewriteIndices: List<Int>,
    /** New rows to INSERT from here to the end. */
    val insertFromNewIndex: Int,
    val newCount: Int,
) {
    val isEmpty: Boolean
        get() = deleteFromOldIndex == null && rewriteIndices.isEmpty() && insertFromNewIndex >= newCount
}

/** Longest prefix where the stored ids and the wanted ids agree, position by position. */
internal fun commonNodePrefix(oldIds: List<String>, newIds: List<String>): Int {
    val limit = minOf(oldIds.size, newIds.size)
    var common = 0
    while (common < limit && oldIds[common] == newIds[common]) common += 1
    return common
}

/**
 * Positional diff for an explicit save (edit, delete, branch switch, regenerate).
 *
 * [differs] is asked only about rows inside the common prefix — the caller compares the stored
 * body against the new one there, which is why this function takes ids instead of bodies and
 * stays testable without Room. The previous implementation deleted and re-inserted every node
 * on every save, so appending a single message rewrote the whole conversation.
 */
internal fun planMessageNodeWrites(
    oldIds: List<String>,
    newIds: List<String>,
    differs: (index: Int) -> Boolean,
): MessageNodeWritePlan {
    val common = commonNodePrefix(oldIds, newIds)
    val rewrite = if (common == 0) emptyList() else (0 until common).filter(differs)
    return MessageNodeWritePlan(
        deleteFromOldIndex = if (common < oldIds.size) common else null,
        rewriteIndices = rewrite,
        insertFromNewIndex = common,
        newCount = newIds.size,
    )
}

/** Node-scoped FTS maintenance derived from one storage write plan. */
internal data class FtsNodeSync(
    val deleteNodeIds: Set<String>,
    val insertNodeIds: Set<String>,
) {
    val isEmpty: Boolean
        get() = deleteNodeIds.isEmpty() && insertNodeIds.isEmpty()
}

/**
 * Which nodes the search projection has to touch, given the rows the storage plan wrote.
 *
 * `message_fts` keys on node id (UNINDEXED, so it is a scan, not an index lookup), which means
 * "delete these node ids, insert those" produces exactly the rows a full rebuild would — without
 * re-tokenizing nodes that did not change. Derived purely from [plan], so it stays testable
 * without Room and can never disagree with what was actually written to `message_node`.
 *
 * Removed nodes are deleted only; rewritten nodes and appended ones are deleted-then-inserted.
 */
internal fun planFtsNodeSync(
    oldIds: List<String>,
    newIds: List<String>,
    plan: MessageNodeWritePlan,
): FtsNodeSync {
    val delete = buildSet {
        for (i in plan.insertFromNewIndex until oldIds.size) add(oldIds[i])
        for (i in plan.rewriteIndices) add(newIds[i])
    }
    val insert = buildSet {
        for (i in plan.rewriteIndices) add(newIds[i])
        for (i in plan.insertFromNewIndex until newIds.size) add(newIds[i])
    }
    return FtsNodeSync(delete, insert)
}

/**
 * Fast path for the 500 ms streaming snapshot (`STREAMING_PERSIST_INTERVAL_MS`), where the only
 * legal mutation is "last node grows, nodes may be appended".
 *
 * Takes the stored ids only — never the bodies — so a long conversation costs one index scan
 * instead of a full re-read and re-write of every JSON blob. Returns `null` when the ids are
 * not a prefix of the new ones (truncation, edit, branch switch, or a node replaced in place):
 * the caller must then fall back to [planMessageNodeWrites], which compares bodies and is
 * therefore always correct.
 *
 * The streaming invariant is the one ChatService already documents for this path ("chunk only
 * appends/updates the current message, never removes attachments"). Any edit that touches an
 * earlier node goes through an explicit save, which uses the exact plan.
 */
internal fun planMessageNodeTailRewrite(
    oldIds: List<String>,
    newIds: List<String>,
): MessageNodeWritePlan? {
    if (newIds.isEmpty()) return null
    if (newIds.size < oldIds.size) return null
    for (i in oldIds.indices) {
        if (oldIds[i] != newIds[i]) return null
    }
    // With nothing stored yet every node is an insert.
    if (oldIds.isEmpty()) {
        return MessageNodeWritePlan(
            deleteFromOldIndex = null,
            rewriteIndices = emptyList(),
            insertFromNewIndex = 0,
            newCount = newIds.size,
        )
    }
    // The last stored node is the one a stream is filling in: rewrite it unconditionally, and
    // insert whatever was appended after it.
    val tailIndex = oldIds.lastIndex
    return MessageNodeWritePlan(
        deleteFromOldIndex = null,
        rewriteIndices = listOf(tailIndex),
        insertFromNewIndex = tailIndex + 1,
        newCount = newIds.size,
    )
}
