---
name: long-run-governance
description: Keep a multi-hour run alive and affordable on a phone — on-demand tool exposure, context compaction, tool-result budgets, retries, budgets/ledger, detached jobs and keep-alive.
category: ops
allowed-tools: tool_search tool_open tool_close compact_context check_token_usage usage_export schedule_job list_jobs workspace_run_background workspace_background_status workspace_background_kill subagent_dispatch subagent_list subagent_cancel
---

# Long-run governance

A phone run dies from four things: every schema on every turn, one `logcat` flooding the context,
a background step that silently stalled, and a process killed while thinking. Each has a
deliberate tool here. Use them before the run is already in trouble.

## 1. Do not carry schemas you are not using

When the assistant is configured for on-demand exposure, most groups are not in your context; a
directory is. Work it like this:

- `tool_search(query="…")` — ranked name + one-line summary. Search by **intent** ("rename a
  symbol on a server", "read SMS"), not by guessed tool name.
- `tool_open(names=[…])` — pulls the schema(s) in; from then on you can call them normally.
- `tool_close(names=[…])` — evict what you are done with. Do this after a big detour; a turn that
  opened 40 schemas and closed none pays for them in every later request.

A tool that is not open is not callable. "Unknown tool" almost always means "open it first".

## 2. Keep the context honest

- Tool output over budget comes back as **head + tail with the middle elided**, and the full text
  is spilled to a file whose path is in the result. Read the spill with `read_file` /
  `workspace_read_file`; do not re-run the command to see it.
- `compact_context` replaces older turns with a model-written summary, keeping a recent tail.
  Originals are not deleted; the shorter form applies from the **next** turn. Call it when you are
  done with exact earlier wording and the window is getting tight — not as a routine step.
- Never paste a whole file or log into a message when a path plus the relevant range says it.

## 3. Costs are visible, so check them

- `check_token_usage` — current conversation spend against its cap.
- `usage_export` — per-call rows by purpose (`MAIN`, `TOOL_LOOP`, `COMPACTION`, `SUBAGENT`,
  `CRON`, `WORKFLOW`, …). When a run feels expensive, the purpose column says why.
- Orchestrations can be capped **before** dispatch: a refused dispatch returns a readable reason,
  not a silent truncation. Raise the cap deliberately or split the job.

## 4. Background work

- `workspace_run_background` starts a job inside the PRoot workspace and returns at once; poll
  `workspace_background_status`, and `workspace_background_kill` to stop it. Never block a turn on
  a long build.
- Remote work: detach on the host (`tmux new -d …` / `nohup … &`) — see the `remote-dev` skill.
- `schedule_job` is for **recurring** work that should survive this conversation entirely; a
  headless run has a narrower approval policy, so do not write a job whose first step needs the
  user to tap Allow.

## 5. Delegate instead of stretching

`subagent_dispatch` runs a named expert with its own model, tool face, namespace and memory, in
parallel with you. Use it when a sub-problem needs a different model, a different tool face, or
just isolation from this context. `subagent_list` / `subagent_get` / `subagent_cancel` manage
live runs.

A sub-agent starts blank: its `task` must be self-contained. Hand it paths, contracts and the
acceptance criterion — not "continue what we were doing".

## 6. Survival habits

- Assume process death between turns. Durable findings go to `~` files, cold memory, a skill, or a
  scheduled job — never only into this context.
- Prefer idempotent steps: re-running a step must not double-apply (append vs write, `cp -n`,
  a marker file, a `git` working tree).
- If a tool fails twice with the same shape, change the approach. The third identical retry buys
  nothing; the retry policy exists for transient IO, not for logic errors.

## Signs you are doing it wrong

| Symptom | Fix |
|---|---|
| Every request is huge, answers get vaguer | `tool_close` unused tools; `compact_context` |
| "Unknown tool" | `tool_search` → `tool_open` first |
| A turn takes minutes with no output | A foreground sleep/build — move it to a background job |
| The same error three times | Stop. Read the error. Change the plan. |
| Cost spike with no user-visible progress | `usage_export` by purpose; likely a tool loop |
