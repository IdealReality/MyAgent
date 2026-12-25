# Tools — group-by-group reference

One section per **toggle group** on 设置 → 助理 → 本地工具. A group that is off contributes no
tools; the names below exist only while its group is on (plus the always-on rows marked so).
Every entry says what it is for and — where it bites — the gotcha.

Read with: `use_skill(name="agent-core", path="TOOLS.md")`.

## Always on

- **`side_review`** — ask the app's built-in adversarial reviewer to attack a claim, patch or plan
  before you commit to it. Returns findings with anchors; takes no side.
- **`web_fetch`** / **`web_extract`** — HTTP text fetch and main-content extraction. Controlled by
  设置 → **搜索** (`enableWebFetchTools`), not by a local-tools group.

## Base (javascript_engine · time_info · clipboard · tts · ask_user · secrets)

- **`eval_javascript`** — QuickJS: arithmetic, string/JSON transforms. No Node, no DOM, ~5 s wall
  clock. Dead domain (no network, no Android APIs).
- **`get_time_info`** — date, weekday, ISO time, timezone, epoch ms. Call before scheduling.
- **`clipboard_tool`** — read/write the clipboard. Never write unless asked.
- **`text_to_speech`** — speak text; returns immediately, plays in background.
- **`ask_user`** — ask with optional canned options. One question, not three; use it when guessing
  would waste real work.
- **`request_secret`** — secure input card for a token/password; lands in the encrypted vault,
  never in the transcript. **`secret_list`** / **`secret_delete`** manage that vault by name.

## Device read-only (battery · audio_info · telephony_info · wifi_info · sensors · storage_info · usage_ledger)

- **`get_battery_status`**, **`get_audio_info`**, **`get_telephony_info`**, **`get_wifi_info`**,
  **`get_storage_info`** — one snapshot each; telephony needs `READ_PHONE_STATE`, wifi needs fine
  location.
- **`list_sensors`** / **`read_sensor`** — enumerate and sample any sensor (accelerometer,
  light, proximity…).
- **`usage_export`** / **`usage_get_prices`** / **`usage_set_prices`** — the token/cost ledger
  (`usage_ledger.db`): attribution by purpose, frozen cost per row, price editing.

## Output & hardware (toast · notification · share · torch · vibrate · brightness · volume)

- **`show_toast`** — transient overlay, not stored. **`post_notification`** — real notification,
  survives the app going to background. Choose by whether the user must see it later.
- **`share`** — system share sheet for text/file.
- **`set_torch`**, **`vibrate`** (`pattern` XOR `duration_ms`), **`set_wallpaper`**.
- **`get_brightness`** / **`set_brightness`** — 1..255; 0 is invisible on most builds, so "lowest"
  means `1`. Needs `WRITE_SETTINGS`.
- **`get_volume`** / **`set_volume`** — per stream; needs DND access.

## Media (media_player · media_scanner · download)

- **`play_media`** STARTs a session and **replaces** any current one (destructive). Use
  **`resume_media`** to continue. **`pause_media`**, **`seek_media`**, **`stop_media`**,
  **`get_media_status`** (free, no approval).
- **`scan_media`** — tell the media scanner about new files so Gallery/Music see them.
- **`download_file`** — URL → Downloads via DownloadManager. **`write_text_file`** — text file,
  refuses to overwrite by default.

## Personal data (location · contacts · call_log · sms_inbox · sms_send)

- **`get_location`**, **`search_contacts`** / **`list_contacts`**, **`list_call_log`**.
- **`list_sms_inbox`** / **`search_sms`** — read only. **`send_sms`** actually sends: confirm the
  recipient and body with the user first.

## Capture & speech (camera_photo · mic_recorder · speech_to_text · fingerprint)

- **`take_photo`** — camera through an Activity bridge; the user may have to be on screen.
- **`record_audio`** — mic capture to a file.
- **`recognizer_status`** — free pre-flight: is on-device transcription usable?
  **`transcribe_audio_file`** — decode any audio file (OGG/Opus voice notes, WAV, MP3, M4A, FLAC)
  and transcribe in-process. **`speech_to_text`** — live mic → text.
- **`verify_fingerprint`** — biometric prompt as an approval gesture.

## Screen automation (screen_automation · app_launcher)

Needs the accessibility service enabled; a disabled service returns a structured
"service not active" envelope, not a crash.

- **`take_screenshot`** — vision input next turn; secure surfaces (DRM, banking, password fields)
  refuse gracefully. ~1/sec OS rate limit.
- **`read_window_tree`** — the current screen as a node tree. Always read before tapping.
- **`find_node`** → **`click_node`** — by text / id / bounds. **`tap`** / **`long_press`** /
  **`swipe`** / **`scroll`** — coordinates; the last resort.
- **`set_text`** — into a focused editable node. **`global_action`** — back / home / recents /
  notifications. **`wake_screen`**.
- **`launch_app`**, **`list_installed_apps`**, **`list_app_activities`**, **`launch_activity`**
  (deep link into a screen), **`open_url`**.
- Write an `app-<package>.md` cold-memory playbook after a successful multi-step drive; the next
  run surfaces it automatically on launch.

## Virtual display (virtual_display)

Runs an app off-screen so nothing steals the foreground:
**`virtual_display_create`**, **`virtual_display_launch`**, **`virtual_display_tap`**,
**`virtual_display_swipe`**, **`virtual_display_key`**, **`virtual_display_text`**,
**`virtual_display_list`**, **`virtual_display_destroy`**. Use it for background work in an app
the user is not looking at.

## Keyboard (keyboard_control)

Drives the focused text field through the co-signed agent-keyboard IME:
**`keyboard_read_field`**, **`keyboard_editor_info`** (free), **`keyboard_type`**,
**`keyboard_press_key`**, **`keyboard_delete`**, **`keyboard_clear`**, **`keyboard_set_cursor`**,
**`keyboard_select_range`**. Better than `set_text` when a field is not an accessibility node.

## Remote development (ssh)

- **`save_ssh_host`** / **`list_ssh_hosts`** / **`delete_ssh_host`** — hosts by name; password or
  private key, real JSch handshake. **`ssh_exec`** one-shot; **`ssh_exec_saved`** by host name.
- **`ssh_upload`** / **`ssh_download`** — SFTP. **`ssh_forget_host_key`** after a re-key.
- **`remote_lsp`** — diagnostics / definitions / references / rename, computed on the remote
  machine. **`remote_debug`** — DAP: breakpoints, steps, frames.
- Non-obvious: the remote login shell may be `fish`; wrap POSIX syntax in `bash -lc '…'`. A
  long-running process needs `tmux`/`nohup`, or it dies with the channel.
- **`shizuku_exec`** — root-adjacent commands through Shizuku when SSH is not the point.

## Reusable assets (memory · sub_agents · workflows · skill_import · js_skills · assistant_config)

- **`memory_tool`** — hot records in context (`create` / `edit` / `delete`). **`memory_index`** →
  **`memory_read`** → **`memory_write`** — cold Markdown knowledge base; free until read.
- **`subagent_dispatch`** — run a named expert (own prompt, model, tool face, namespace, memory);
  **`subagent_list`**, **`subagent_get`**, **`subagent_cancel`**, and the roster writes
  **`subagent_create`**, **`subagent_update`**, **`subagent_delete`**.
- **`workflow_create`** / **`list`** / **`get`** / **`update`** / **`delete`** /
  **`set_enabled`** / **`run`** — multi-step pipelines with data flow and an encrypted secret
  store. Prefer a workflow over a long imperative chain you would otherwise repeat.
- **`skill_install_from_url`** / **`skill_install_from_text`** — install a SKILL.md package.
  **`skill_write`** / **`list_skills`** / **`skill_search`** / **`skill_classify`** — author,
  inspect and file your own.
  **`run_js`** — execute a JS skill in QuickJS. **`use_skill`** / **`skill_get_content`** — load
  one. No skill needs enabling: they are all callable, and `skill_search` is the cheap way to
  find the right one.
- **`read_assistant_config`**, **`update_system_prompt`**, **`upsert_lorebook`**,
  **`delete_lorebook`**, **`upsert_mode_injection`**, **`delete_mode_injection`** — read and
  rewrite your own assistant. Changing your own prompt changes every later turn: state the change.

## Scheduling (cron_jobs)

**`schedule_job`**, **`list_jobs`**, **`delete_job`**, **`pause_job`**, **`resume_job`**,
**`trigger_job_now`** (fires without disturbing the schedule), **`get_job_history`**.
Cron or `@every 30m` / `@daily`; timezone defaults to the device. Bounds
(`start_at_unix_ms`, `end_at_unix_ms`, `max_runs`) and catch-up (`skip` / `fire_once` /
`fire_all`) are cron-only. A headless run has a narrower approval policy — write jobs that do not
depend on the user tapping Allow.

## Messaging gateways (telegram_bot · notification_listener)

- **`telegram_status`**, **`telegram_set_token`**, **`telegram_enable`** / **`telegram_disable`**,
  **`telegram_add_whitelist`** / **`telegram_remove_whitelist`**,
  **`telegram_set_default_chat`**, **`telegram_set_assistant`**,
  **`telegram_send_message`** / **`_photo`** / **`_document`**,
  **`telegram_set_commands`** / **`_get_commands`** / **`_delete_commands`**.
- **`notification_status`** — is the listener bound? **`list_recent_notifications`** (100-entry
  ring buffer; dismissal does not remove rows), **`list_active_notifications`**,
  **`notification_action_click`**, **`notification_reply`**, **`dismiss_notification`**.

## Files & storage (files · external_storage · archive)

- **`list_files`**, **`read_file`**, **`write_binary_file`**, **`delete_file`**, **`move_file`**,
  **`copy_file`**, **`create_directory`**, **`file_info`**, **`find_files`**, **`show_image`**
  (inline vision), **`open_file`** (hand to another app), **`batch_copy`** / **`batch_move`** /
  **`batch_delete`** (list or glob).
- **`list_storage_volumes`**, **`list_granted_directories`**, **`grant_directory_access`** — SAF
  tree grants; outside granted dirs and `~`, writes are refused.
- **`zip_files`**, **`unzip_file`**, **`list_zip_contents`**.
- **`workspace_shell`** (PRoot Linux shell inside `~`), **`workspace_run_background`**,
  **`workspace_background_status`**, **`workspace_background_kill`**, plus
  **`workspace_read_file`** / **`_write_file`** / **`_edit_file`** / **`_read_folder`** /
  **`_create_folder`**. The workspace is the only place you can install and run Linux tooling.
- **`vm_*`** — QEMU guests: **`vm_start`**, **`vm_status`**, **`vm_stop`**, **`vm_shell`**,
  **`vm_push`**, **`vm_pull`**, **`vm_screencap`**, **`vm_ui_dump`**, **`vm_input`**,
  **`vm_logcat`**, **`vm_install_apk`**, **`vm_install_image`**, **`vm_list`**.

## MCP & external automation

- **`mcp_list`**, **`mcp_get`**, **`mcp_add`**, **`mcp_update`**, **`mcp_delete`**,
  **`mcp_set_enabled`**, **`mcp_test`**, **`mcp_list_tools`**,
  **`mcp_set_tool_approval`** — manage MCP servers (HTTP / OAuth / `ssh_stdio`) at runtime.
- **`external_automation_status`**, **`external_automation_set_enabled`**,
  **`external_automation_add_trusted_package`**, **`external_automation_remove_trusted_package`** —
  let other apps drive this assistant; trusted-package list only.

## Browser (browser — 17 tools, per-tool grants)

Read (default on): **`browser_open`**, **`browser_current_url`**, **`browser_screenshot`**,
**`browser_get_text`**, **`browser_get_dom`**, **`browser_get_links`**, **`browser_back`**,
**`browser_forward`**, **`browser_wait_for`**.
Write (default **off**): **`browser_click`**, **`browser_type`**, **`browser_scroll`**,
**`browser_submit`**, **`browser_select`**, **`browser_press_key`**, **`browser_eval_js`**,
**`browser_click_and_read`** (one round trip instead of click → wait → read).
Loop control: **`browser_done`** — you must call it to leave the loop.
Prefer `browser_get_text` over `browser_get_dom`; the DOM is order-of-magnitude more tokens.

## Generation (image_generation · video_generation · canvas)

- **`generate_image`** (prompt) / **`edit_image`** (source + instruction) — the configured image
  model; results land in the gallery and come back as an image part.
- **`generate_video`** — asynchronous remote job, takes minutes. Download links expire.
- **`canvas_render`** / **`canvas_read`** — HTML canvas / WebView surface for charts, maps,
  interactive embeds; pairs with `show_image` when a still is enough.

## Models & diagnostics (model_control · cost_guards · reliability)

- **`model_list`** (free), **`model_add`**, **`model_update`**, **`model_delete`** — the model
  roster. Writes are approval-gated and refused in headless runs.
- **`check_token_usage`** — current conversation spend against its cap.
- **`generate_bug_report`** — collect logs/state into a report file when something is broken.

## Conversation (always available with chat)

- **`recent_chats`**, **`conversation_search`** — find earlier turns.
- **`compact_context`** — compact the current context when it is nearly full (model-initiated;
  prefer it over silently losing detail).
