package me.rerere.myagent.web.routes

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.model.MessageNode
import me.rerere.myagent.web.dto.ConversationDto
import me.rerere.myagent.web.dto.MessageNodeDto
import me.rerere.myagent.web.dto.toDto

/**
 * How long the stream folds upstream conversation emissions into one SSE frame.
 *
 * The repository emits a new [Conversation] for every streamed token; converting each of those
 * to a full [ConversationDto] and writing it to the socket is what made the detail stream hot.
 * 80 ms keeps the UI visually live (12.5 fps of token updates) while collapsing bursts.
 */
internal const val CONVERSATION_STREAM_FRAME_MILLIS = 80L

/** Heartbeat cadence. Long enough not to wake the radio every second, short enough to notice a dead link. */
internal const val CONVERSATION_STREAM_HEARTBEAT_MILLIS = 15_000L

/**
 * One SSE frame for the conversation detail stream.
 *
 * [NodeUpdate] carries only the node that changed; [Snapshot] is the full conversation and is
 * reserved for the first frame after connect, metadata changes and multi-node/structural changes.
 */
internal sealed interface ConversationStreamFrame {
    data class Snapshot(val conversation: ConversationDto) : ConversationStreamFrame

    data class NodeUpdate(
        val nodeIndex: Int,
        val node: MessageNodeDto,
        val updateAt: Long,
        val isGenerating: Boolean,
    ) : ConversationStreamFrame

    data object Unchanged : ConversationStreamFrame
}

/**
 * Picks the cheapest frame that describes `previous -> current`.
 *
 * The comparison runs on the model layer (reference equality first: the streaming hot path only
 * copies the last node), so a token update costs one [MessageNode.toDto] instead of re-encoding
 * the whole history on every emission.
 */
internal fun conversationStreamFrame(
    previous: Conversation?,
    previousIsGenerating: Boolean,
    current: Conversation,
    isGenerating: Boolean,
): ConversationStreamFrame {
    if (previous == null) {
        return ConversationStreamFrame.Snapshot(current.toDto(isGenerating))
    }

    // Anything the client cannot express as "replace one node by index" needs the full DTO.
    if (!sameStreamMetadata(previous, current)) {
        return ConversationStreamFrame.Snapshot(current.toDto(isGenerating))
    }
    // Generation start/stop flips the composer and the typing indicator. A snapshot keeps the
    // client contract simple (node_update always carries a node).
    if (previousIsGenerating != isGenerating) {
        return ConversationStreamFrame.Snapshot(current.toDto(isGenerating))
    }

    return when (val diff = singleNodeDiff(previous, current)) {
        NodeDiff.None -> ConversationStreamFrame.Unchanged
        NodeDiff.RequiresSnapshot -> ConversationStreamFrame.Snapshot(current.toDto(isGenerating))
        is NodeDiff.Single -> ConversationStreamFrame.NodeUpdate(
            nodeIndex = diff.nodeIndex,
            node = diff.node.toDto(),
            updateAt = current.updateAt.toEpochMilli(),
            isGenerating = isGenerating,
        )
    }
}

internal sealed interface NodeDiff {
    data class Single(val nodeIndex: Int, val node: MessageNode) : NodeDiff
    data object None : NodeDiff
    data object RequiresSnapshot : NodeDiff
}

/**
 * Finds the single node whose content/index changed.
 *
 * Node updates are applied client-side by node id, or by index when the node is appended, so a
 * replacement is safe for any in-place change (streaming text, branch switch, branch deletion
 * inside one node). Removing a node or changing several at once cannot be expressed that way.
 */
internal fun singleNodeDiff(previous: Conversation, current: Conversation): NodeDiff {
    val previousNodes = previous.messageNodes
    val nodes = current.messageNodes

    if (nodes.size < previousNodes.size) {
        return NodeDiff.RequiresSnapshot
    }
    if (nodes.size > previousNodes.size + 1) {
        return NodeDiff.RequiresSnapshot
    }

    var changedIndex = -1
    for (index in 0 until minOf(previousNodes.size, nodes.size)) {
        val previousNode = previousNodes[index]
        val node = nodes[index]
        // Fast path: the streaming hot path reuses every untouched node reference.
        if (previousNode === node) continue
        if (sameNodeContent(previousNode, node)) continue

        if (changedIndex != -1) {
            return NodeDiff.RequiresSnapshot
        }
        changedIndex = index
    }

    if (nodes.size == previousNodes.size + 1) {
        // Appending is fine only when it is the only change; otherwise the client would skip the
        // other edits until the next snapshot.
        if (changedIndex != -1) {
            return NodeDiff.RequiresSnapshot
        }
        changedIndex = nodes.lastIndex
    }

    if (changedIndex == -1) {
        return NodeDiff.None
    }
    return NodeDiff.Single(nodeIndex = changedIndex, node = nodes[changedIndex])
}

private fun sameNodeContent(previous: MessageNode, current: MessageNode): Boolean {
    if (previous.id != current.id || previous.selectIndex != current.selectIndex) {
        return false
    }
    if (previous.messages.size != current.messages.size) {
        return false
    }
    // Reference equality is the streaming hot path: untouched branches keep their UIMessage
    // instance, so the common case never walks the text. Deep equality only runs when a node
    // was rebuilt with different instances (branch edits, restored state).
    if (previous.messages.indices.all { previous.messages[it] === current.messages[it] }) {
        return true
    }
    return previous.messages == current.messages
}

/**
 * Fields that [ConversationDto] exposes besides the message list. `updateAt` is deliberately
 * excluded: it changes on every streamed token, while the DTO's message list already carries the
 * content change. A pure `updateAt` bump (e.g. a no-op save) needs no frame at all.
 */
private fun sameStreamMetadata(previous: Conversation, current: Conversation): Boolean {
    return previous.id == current.id &&
        previous.assistantId == current.assistantId &&
        previous.title == current.title &&
        previous.chatSuggestions == current.chatSuggestions &&
        previous.isPinned == current.isPinned &&
        previous.customSystemPrompt == current.customSystemPrompt &&
        previous.modeInjectionIds == current.modeInjectionIds &&
        previous.lorebookIds == current.lorebookIds &&
        previous.workspaceCwd == current.workspaceCwd &&
        previous.folderId == current.folderId &&
        previous.createAt == current.createAt
}

/**
 * Coalescing throttle for the token stream.
 *
 * Emits the first upstream value immediately, then at most one frame per [intervalMillis],
 * always carrying the newest value seen (intermediate values are dropped, never delayed
 * indefinitely — unlike `debounce`, a stream that never goes quiet still produces frames).
 * The final value is emitted before completion because the loop drains after close.
 */
internal fun <T> Flow<T>.coalescedFrames(intervalMillis: Long): Flow<T> = channelFlow {
    val latest = Channel<T>(Channel.CONFLATED)
    val upstream = launch {
        this@coalescedFrames.collect { value -> latest.send(value) }
        latest.close()
    }
    try {
        for (value in latest) {
            var frame = value
            while (true) {
                val next = latest.tryReceive().getOrNull() ?: break
                frame = next
            }
            send(frame)
            delay(intervalMillis)
        }
    } finally {
        upstream.cancel()
    }
}
