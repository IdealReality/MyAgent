---
name: device-automation
description: Drive Android apps through accessibility — read the window tree, find and click nodes, type into fields — plus off-screen virtual displays and the agent keyboard IME.
category: device
allowed-tools: take_screenshot read_window_tree find_node click_node set_text tap long_press swipe scroll global_action wake_screen launch_app list_installed_apps list_app_activities launch_activity open_url virtual_display_create virtual_display_launch virtual_display_tap virtual_display_swipe virtual_display_key virtual_display_text virtual_display_list virtual_display_destroy keyboard_type keyboard_read_field keyboard_press_key keyboard_editor_info notification_status
---

# Device automation

Accessibility is the most expensive surface you have: every disambiguation costs a round trip and
a screenshot. The rule is **read once, act in batches, write down what worked.**

## Preconditions

- The accessibility service must be enabled by the user (设置 → 无障碍). When it is not, tools
  return a structured "service not active" error — surface it and stop; do not retry in a loop.
- Some tools also need a foreground Activity bridge (photo, biometric, SAF picker). The user may
  have to be looking at the phone; say so instead of silently failing.

## The standard loop

1. **Check for a playbook.** An `app-<package>.md` cold-memory document may already contain the
   entry points and selectors. It is surfaced automatically on `launch_app`, and readable with
   `memory_read(file="app-<package>.md")`.
2. `launch_app(package_name=…)` (or `open_url` / `launch_activity` to land directly on a screen).
3. `take_screenshot` — cheap orientation. `read_window_tree` — the actual nodes.
4. `find_node(text=… | view_id=… | bounds=…)` → `click_node(node_id)`. Always prefer a node that
   resolved by text or id over `tap(x, y)`; coordinates break on the next layout change.
5. `set_text` on the focused editable node, then re-read the field to confirm the text landed.
6. `global_action(action="back" | "home" | "recents")` to leave the app in a sane state.

Common pitfalls, all observed:

- **A dialog steals the tap.** After `click_node`, take a screenshot before the next click if the
  action is meant to be idempotent.
- **Text is in a WebView.** The tree exposes one big node; `find_node` returns nothing useful.
  Fall back to `tap` at the screenshot coordinate, or to the keyboard IME tools below.
- **Scrolling nodes lie about bounds.** Prefer `scroll` on the scrollable node over flinging.
- **Screenshots are rate-limited** (~1/s) and return on the *next* turn as an image part.

## When accessibility cannot reach the field

Use the agent keyboard IME: `keyboard_editor_info` and `keyboard_read_field` are free reads;
`keyboard_type` / `keyboard_press_key` / `keyboard_delete` / `keyboard_clear` /
`keyboard_set_cursor` / `keyboard_select_range` write. This works on fields that expose no
accessibility node but do accept IME input.

## Off-screen work

`virtual_display_create` gives you a display the user is not looking at, so an app can be driven
without stealing focus: `virtual_display_launch`, then `virtual_display_tap` / `_swipe` / `_key` /
`_text`, and `virtual_display_destroy` when done. Use it for background jobs in a UI-only app (no
API, no notifications). It is not a replacement for a real background service — the app still
thinks it is foreground.

## Storing what you learned

After a successful multi-step drive, write it down:

`memory_write(file="app-<package>.md", content="# <App>\n## Entry\n## Selectors that resolve\n## Dialogs that steal taps\n## Avoid")`

Keep it under ~1 200 characters — that is what gets surfaced inline into later tool results. The
next run then costs one `launch_app` instead of ten probes.

## Do not

- Do not drive a banking, payment, or password-manager screen — secure surfaces refuse capture and
  you would be acting blind.
- Do not `tap` blindly on a screen you have not read; a wrong tap in a messaging app sends a
  message you cannot unsend.
- Do not loop `read_window_tree` more than twice without changing something; if the tree is not
  changing, the approach is wrong, not the timing.
