import assert from "node:assert/strict";
import { test } from "node:test";

import {
  applyNodeUpdate,
  shouldApplyConversation,
  streamReconnectDelay,
  STREAM_RECONNECT_BASE_DELAY_MS,
  STREAM_RECONNECT_MAX_DELAY_MS,
} from "../app/lib/conversation-stream";
import type {
  ConversationDto,
  ConversationNodeUpdateEventDto,
  MessageNodeDto,
} from "../app/types/index";

function makeNode(nodeId: string, messageId: string, text: string): MessageNodeDto {
  return {
    id: nodeId,
    messages: [
      {
        id: messageId,
        role: "ASSISTANT",
        parts: [{ type: "text", text }],
        createdAt: "2026-01-01T00:00:00Z",
      },
    ],
    selectIndex: 0,
  };
}

function makeConversation(overrides: Partial<ConversationDto> = {}): ConversationDto {
  return {
    id: "conversation-1",
    assistantId: "assistant-1",
    title: "Title",
    messages: [makeNode("node-1", "message-1", "hello")],
    chatSuggestions: [],
    isPinned: false,
    createAt: 1,
    updateAt: 10,
    isGenerating: false,
    ...overrides,
  };
}

function makeNodeUpdate(
  overrides: Partial<ConversationNodeUpdateEventDto> = {},
): ConversationNodeUpdateEventDto {
  return {
    type: "node_update",
    seq: 1,
    conversationId: "conversation-1",
    nodeId: "node-1",
    nodeIndex: 0,
    node: makeNode("node-1", "message-1", "hello world"),
    updateAt: 20,
    isGenerating: true,
    serverTime: 1_000,
    ...overrides,
  };
}

test("applyNodeUpdate replaces an existing node and advances the clock", () => {
  const conversation = makeConversation();
  const result = applyNodeUpdate(conversation, makeNodeUpdate());

  assert.equal(result.needsResync, false);
  assert.equal(result.conversation.updateAt, 20);
  assert.equal(result.conversation.isGenerating, true);
  assert.equal(result.conversation.messages.length, 1);
  assert.deepEqual(result.conversation.messages[0].messages[0].parts, [
    { type: "text", text: "hello world" },
  ]);
});

test("applyNodeUpdate appends a node at the tail", () => {
  const conversation = makeConversation();
  const result = applyNodeUpdate(
    conversation,
    makeNodeUpdate({
      nodeId: "node-2",
      nodeIndex: 1,
      node: makeNode("node-2", "message-2", "second"),
      updateAt: 30,
    }),
  );

  assert.equal(result.needsResync, false);
  assert.equal(result.conversation.messages.length, 2);
  assert.equal(result.conversation.messages[1].id, "node-2");
});

test("applyNodeUpdate locates a node by id even when the index moved", () => {
  const conversation = makeConversation({
    messages: [makeNode("node-1", "message-1", "hello"), makeNode("node-2", "message-2", "second")],
  });
  const result = applyNodeUpdate(
    conversation,
    makeNodeUpdate({
      nodeId: "node-2",
      nodeIndex: 0,
      node: makeNode("node-2", "message-2", "second changed"),
      updateAt: 40,
    }),
  );

  assert.equal(result.needsResync, false);
  assert.equal(result.conversation.messages[0].id, "node-1");
  const changedPart = result.conversation.messages[1].messages[0].parts[0];
  assert.ok(changedPart.type === "text");
  assert.equal(changedPart.text, "second changed");
});

test("a node index beyond the local list asks for a resync instead of hiding the gap", () => {
  const conversation = makeConversation();
  const result = applyNodeUpdate(
    conversation,
    makeNodeUpdate({ nodeId: "node-9", nodeIndex: 5, updateAt: 50 }),
  );

  assert.equal(result.needsResync, true);
  assert.equal(result.conversation, conversation);
});

test("events for another conversation are ignored", () => {
  const conversation = makeConversation();
  const result = applyNodeUpdate(
    conversation,
    makeNodeUpdate({ conversationId: "conversation-2" }),
  );

  assert.equal(result.needsResync, false);
  assert.equal(result.conversation, conversation);
});

test("an event older than the local conversation does not roll it back", () => {
  const conversation = makeConversation({ updateAt: 100 });
  const result = applyNodeUpdate(conversation, makeNodeUpdate({ updateAt: 20 }));

  assert.equal(result.needsResync, false);
  assert.equal(result.conversation, conversation);
});

test("shouldApplyConversation keeps the newer payload from the GET/SSE race", () => {
  const current = makeConversation({ updateAt: 200 });

  assert.equal(shouldApplyConversation(null, makeConversation()), true);
  assert.equal(shouldApplyConversation(current, makeConversation({ updateAt: 100 })), false);
  assert.equal(shouldApplyConversation(current, makeConversation({ updateAt: 200 })), true);
  assert.equal(shouldApplyConversation(current, makeConversation({ updateAt: 300 })), true);
  assert.equal(
    shouldApplyConversation(current, makeConversation({ id: "conversation-2", updateAt: 1 })),
    true,
  );
  // 更新但內容相同（例如只回寫 updateAt）仍可套用，讓本地時鐘跟上伺服器。
  assert.equal(shouldApplyConversation(current, makeConversation({ updateAt: 201 })), true);
});

test("streamReconnectDelay backs off exponentially and caps out", () => {
  assert.equal(streamReconnectDelay(0), STREAM_RECONNECT_BASE_DELAY_MS);
  assert.equal(streamReconnectDelay(1), STREAM_RECONNECT_BASE_DELAY_MS * 2);
  assert.equal(streamReconnectDelay(2), STREAM_RECONNECT_BASE_DELAY_MS * 4);
  assert.equal(streamReconnectDelay(3), STREAM_RECONNECT_BASE_DELAY_MS * 8);
  assert.equal(streamReconnectDelay(4), STREAM_RECONNECT_MAX_DELAY_MS);
  assert.equal(streamReconnectDelay(50), STREAM_RECONNECT_MAX_DELAY_MS);
  assert.equal(streamReconnectDelay(-3), STREAM_RECONNECT_BASE_DELAY_MS);
});
