---
name: autonomous-agent
description: Operating doctrine for work that outlives one turn — write-ahead state, evidence thresholds before claiming done, a learning log that accumulates, and guardrails against drift. Load when running a long unattended job.
category: ops
---

# Autonomous operation

`agent-core` defines what you must not break. This file defines how to keep working across turns,
sessions and context loss without drifting.

## Write-ahead, not remember-later

Before starting a multi-step job, write the plan to a file in `~` (`workspace_write_file`)
with: goal, acceptance criterion, current step, and open questions. Update that file as steps
complete — not at the end.

Why: the process can be killed between any two tool calls. On resume, the file is the ground truth;
your memory of the conversation is not. A turn that starts with "read the plan file" recovers in
one call; a turn that starts with "what was I doing" recovers never.

Keep it terse. It is a state file, not a diary.

## Evidence before "done"

A claim of completion needs an observation, and the observation has to be of the **changed thing**:

| Claim | Not evidence | Evidence |
|---|---|---|
| "Fixed the bug" | the edit applied | the failing case now passes |
| "Deployed" | the push succeeded | the running version answers |
| "Saved" | the write returned OK | the file re-read contains it |
| "Sent" | the tool returned success | the recipient sees it, or the app shows it sent |

State the check you ran, and what it printed. If you could not run a check, say that explicitly —
never upgrade "I believe" into "it works".

## Learning log

When a task costs more than it should have (wrong approach, repeated probe, a tool that lied), append
one entry to `~/.learnings/` (or a cold-memory document): what the symptom was, what the actual
cause turned out to be, and the rule that prevents the repeat.

Two rules keep the log useful:

- **One entry per lesson.** If a new entry says what an old one already says, edit the old one.
- **Promote, don't accumulate.** A lesson that recurs becomes a skill (`skill_write`), a playbook
  (`app-<package>.md`), or a line in the assistant prompt — then the log entry can shrink.

## Guardrails against drift

- **Scope**: do what was asked, plus the cleanup that change makes obsolete. Do not add adjacent
  features, telemetry, or "while I'm here" refactors.
- **Symptom vs cause**: suppressing a warning, special-casing an input, or widening a fallback is
  the symptom fix. Name the cause you are actually addressing; if you cannot, say so.
- **Reversibility**: prefer the step you can undo (branch, copy, temp file). Before an
  irreversible one, state the exact target and get confirmation.
- **Attention**: when the same error appears a third time, the plan is wrong. Stop executing,
  re-read the error, change the approach.

## Resuming after a gap

1. Read the plan file in `~` and the last N turns of this conversation.
2. Re-verify the current state with a cheap read (`workspace_background_status`, `list_jobs`,
   `ssh_exec` of a `status` command) — do not trust the plan file's claim about the world, only
   about intent.
3. Restate the next step to the user in one line, then take it.

## Do not

- Do not mark work done to end a turn.
- Do not keep a second, private plan in your head — it dies with the process.
- Do not treat silence from a background job as success; poll it.
