import type { ConversationDto, ConversationNodeUpdateEventDto } from "~/types";

/**
 * Pure state transitions for the conversation detail stream.
 *
 * Kept out of the route component so the race between the one-shot `GET /conversations/{id}`
 * and the SSE snapshot, plus node-update application, can be unit tested without a browser.
 */

/** First reconnect delay; doubled per consecutive drop up to {@link STREAM_RECONNECT_MAX_DELAY_MS}. */
export const STREAM_RECONNECT_BASE_DELAY_MS = 1_000;
export const STREAM_RECONNECT_MAX_DELAY_MS = 15_000;

/**
 * Delay before opening a fresh detail stream after an unexpected close.
 *
 * A clean server-side close is treated like a drop: the next connection starts with a snapshot,
 * which is the only way to recover frames missed while the socket was down.
 */
export function streamReconnectDelay(attempt: number): number {
  const exponent = Math.min(Math.max(attempt, 0), 4);
  return Math.min(STREAM_RECONNECT_BASE_DELAY_MS * 2 ** exponent, STREAM_RECONNECT_MAX_DELAY_MS);
}

export interface NodeUpdateResult {
  conversation: ConversationDto;
  /**
   * The event cannot be placed in the local node list (a frame was missed).
   * The caller must drop the connection so the reconnect's snapshot resyncs the history.
   */
  needsResync: boolean;
}

/**
 * Merge one `node_update` into the locally rendered conversation.
 *
 * The server sends at most one changed node per frame (see `ConversationDiff.kt`); a node is
 * located by id (branch switches keep the id, streaming keeps the id) or appended by index when
 * it is new. Anything else means the client missed a frame, so it asks for a snapshot instead of
 * rendering a hole.
 */
export function applyNodeUpdate(
  conversation: ConversationDto,
  event: ConversationNodeUpdateEventDto,
): NodeUpdateResult {
  if (conversation.id !== event.conversationId) {
    return { conversation, needsResync: false };
  }

  // A snapshot/detail response that is newer than this frame already contains its content.
  if (conversation.updateAt > event.updateAt) {
    return { conversation, needsResync: false };
  }

  const nextNodes = [...conversation.messages];
  const indexById = nextNodes.findIndex((node) => node.id === event.nodeId);
  const targetIndex = indexById >= 0 ? indexById : event.nodeIndex;

  if (targetIndex < 0) {
    return { conversation, needsResync: false };
  }

  if (targetIndex < nextNodes.length) {
    nextNodes[targetIndex] = event.node;
  } else if (targetIndex === nextNodes.length) {
    nextNodes.push(event.node);
  } else {
    return { conversation, needsResync: true };
  }

  return {
    conversation: {
      ...conversation,
      messages: nextNodes,
      updateAt: event.updateAt,
      isGenerating: event.isGenerating,
    },
    needsResync: false,
  };
}

/**
 * Whether a full conversation payload (SSE snapshot or the one-shot detail response) may replace
 * `current`.
 *
 * The detail `GET` is issued before the stream opens, but its response can land after an SSE
 * snapshot that already reflects newer writes. Applying it blindly would roll the UI back one
 * update. `updateAt` is the server's write clock, so equal timestamps are accepted (same content,
 * avoids keeping a stale object) and only an older payload is dropped.
 */
export function shouldApplyConversation(
  current: ConversationDto | null,
  incoming: ConversationDto,
): boolean {
  if (!current) return true;
  if (current.id !== incoming.id) return true;
  return incoming.updateAt >= current.updateAt;
}
