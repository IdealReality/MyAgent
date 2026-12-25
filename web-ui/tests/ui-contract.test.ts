import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

/**
 * Source contracts for the web chat surface that no DOM test runner covers in this repo.
 *
 * These assert intent (which API a component must use), not formatting: a rename that drops
 * reconnection, virtualization, deferred highlighting or touch sizing makes the test fail.
 */
const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");

function read(relativePath: string): string {
  return readFileSync(join(root, relativePath), "utf8");
}

test("conversation detail stream reconnects and guards the GET/snapshot race", () => {
  const source = read("web-ui/app/routes/conversations.tsx");

  assert.match(source, /streamReconnectDelay\(/);
  assert.match(source, /shouldApplyConversation\(/);
  assert.match(source, /applyNodeUpdate\(/);
  assert.match(source, /controller\.signal\.aborted/);
});

test("long histories use browser-level virtualization without hiding the streaming tail", () => {
  const route = read("web-ui/app/routes/conversations.tsx");
  const css = read("web-ui/app/app.css");

  assert.match(route, /conversation-message-window/);
  assert.match(css, /\.conversation-message-window\s*\{[^}]*content-visibility:\s*auto/);
  assert.match(css, /contain-intrinsic-size/);
});

test("streaming code fences render plain text until the message finishes", () => {
  const markdown = read("web-ui/app/components/markdown/markdown.tsx");
  const codeBlock = read("web-ui/app/components/markdown/code-block.tsx");

  assert.match(markdown, /deferHighlight=\{isAnimating\}/);
  assert.match(codeBlock, /deferHighlight/);
  assert.match(codeBlock, /!deferHighlight/);
});

test("touch targets and reduced motion are handled in CSS", () => {
  const css = read("web-ui/app/app.css");

  assert.match(css, /@media \(pointer: coarse\)/);
  assert.match(css, /data-touch-hit="44"/);
  assert.match(css, /@media \(prefers-reduced-motion: reduce\)/);
});

test("mobile sidebar dismisses when a conversation is chosen", () => {
  const sidebar = read("web-ui/app/components/conversation-sidebar.tsx");

  assert.match(sidebar, /setOpenMobile\(false\)/);
  assert.match(sidebar, /handleSelectConversation/);
  assert.match(sidebar, /handleCreateConversation/);
});

test("citation badges are keyboard reachable buttons", () => {
  const markdown = read("web-ui/app/components/markdown/markdown.tsx");

  assert.match(markdown, /<button[^>]*className="citation-badge"/);
});

test("the html element and close labels are localized, not hardcoded English", () => {
  const rootLayout = read("web-ui/app/root.tsx");
  const sheet = read("web-ui/app/components/ui/sheet.tsx");
  const dialog = read("web-ui/app/components/ui/dialog.tsx");

  assert.match(rootLayout, /<html lang=/);
  assert.match(sheet, /sheet\.close/);
  assert.match(dialog, /dialog\.close/);
});

test("the SSE server coalesces frames and keeps a long heartbeat", () => {
  const routes = read("app/src/main/java/me/rerere/myagent/web/routes/ConversationRoutes.kt");
  const diff = read("app/src/main/java/me/rerere/myagent/web/routes/ConversationDiff.kt");

  assert.match(routes, /coalescedFrames\(CONVERSATION_STREAM_FRAME_MILLIS\)/);
  assert.match(routes, /CONVERSATION_STREAM_HEARTBEAT_MILLIS\.milliseconds/);

  const frameMillis = Number(diff.match(/CONVERSATION_STREAM_FRAME_MILLIS\s*=\s*(\d+)L/)?.[1]);
  assert.ok(
    frameMillis >= 50 && frameMillis <= 100,
    `frame window must be 50-100ms, got ${frameMillis}`,
  );

  const heartbeatMillis = Number(
    diff
      .match(/CONVERSATION_STREAM_HEARTBEAT_MILLIS\s*=\s*(\d+)_?(\d*)L/)
      ?.slice(1)
      .join(""),
  );
  assert.equal(heartbeatMillis, 15_000);

  // The diff must run on the model layer so a token update only converts one node.
  assert.match(diff, /data\.model\.Conversation/);
});

test("in-conversation find is local-only and resets per conversation", () => {
  const route = read("web-ui/app/routes/conversations.tsx");
  const find = read("web-ui/app/components/conversation-find.tsx");

  assert.match(route, /<ConversationFind key=\{activeId\} items=\{findItems\} \/>/);
  assert.match(find, /getConversationMessageAnchorId/);
  assert.match(find, /window\.setTimeout\(\(\) => setAppliedQuery\(query\), 200\)/);
  // Local only: the find bar never calls the network.
  assert.doesNotMatch(find, /fetch\(|\bky\(|\bapi\./);
});
