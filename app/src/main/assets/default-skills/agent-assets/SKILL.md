---
name: agent-assets
description: Turn work into reusable assets — write and install skills, author experts (sub-agents), build workflows with secrets, keep cold memory, and extend the app with QuickJS plugins.
category: authoring
allowed-tools: skill_write skill_install_from_url skill_install_from_text list_skills skill_search skill_classify use_skill skill_get_content run_js memory_tool memory_index memory_read memory_write subagent_create subagent_update subagent_delete subagent_list subagent_dispatch workflow_create workflow_update workflow_list workflow_get workflow_run read_assistant_config update_system_prompt upsert_lorebook upsert_mode_injection
---

# Reusable assets

The difference between an assistant and an agent is that the agent does not repeat itself: a
procedure becomes a skill, a specialist becomes an expert, a pipeline becomes a workflow, a fact
becomes memory. Write the asset the first time you do something the second time.

## Skills — a procedure with an instruction sheet

A skill is a directory with `SKILL.md` (frontmatter: `name`, `description`, optional
`category`, `allowed-tools`, `auto_load`, `auto_load_path`) plus any scripts/assets it needs.

- `skill_write(name=…, content=…)` authors one from chat.
- `skill_install_from_url` / `skill_install_from_text` install a package authored elsewhere.
- `list_skills` — the full inventory with categories; `skill_search(query)` — find one by task.
- `use_skill(name=…)`, `skill_get_content(name=…)` — load it (yours or someone else's).
- `skill_classify(name=…, category=…)` — re-file a user skill whose category is wrong.
- `run_js` — execute a JS skill in QuickJS (`js` runtime skills).

Nothing has to be enabled: an installed skill is usable on the next turn.

What belongs in `SKILL.md`: **when to use it**, the exact call sequence, the gotchas, and what
NOT to do. What does not: a restatement of tool schemas (the model already has those), or
narrative about how you discovered it.

`auto_load: true` inlines the body into every turn — reserve it for a handful of lines that must
always be present. Everything else is discovered by name + description and loaded on demand.

## Experts — a specialist with its own surface

`subagent_create` (and `subagent_update` / `subagent_delete`) manage the roster: each expert has
its own system prompt, model, tool face, namespace and memory slice. `subagent_list` shows the
roster; `subagent_dispatch(agent=…, task=…)` runs one.

Discipline: a dispatch carries no conversation. The `task` must name the files, the contract and
the acceptance criterion. Two experts editing the same file need a single integration owner —
say which one owns it.

## Workflows — a pipeline that keeps its data

`workflow_create` / `workflow_update` define ordered actions where each step reads values produced
by earlier ones. Credentials never go inside the definition: they live in the encrypted secret
store and are referenced by name (`request_secret` fills the vault).

- `workflow_list` / `workflow_get` — what exists, what it does.
- `workflow_run` — execute now; `workflow_set_enabled` — arm its triggers.
- Prefer a workflow over a long imperative chain you would otherwise re-issue every week.

## Memory — two tiers, different costs

- **Hot** (`memory_tool`): short records injected into context. Keep them few and factual —
  `create` / `edit` / `delete` by id. This is the expensive tier; do not use it as a scratchpad.
- **Cold** (`memory_index` → `memory_read` → `memory_write`): Markdown documents on disk, free
  until read. Project notes, app playbooks, long references. `memory_index` first, then read only
  the document you need, and keep the index document current.

Rule of thumb: a fact you will need in most conversations → hot; a fact you need in one project
or one app → cold.

## Rewriting yourself

`read_assistant_config` returns your own prompt, enabled skills, lorebook and mode injections.
`update_system_prompt`, `upsert_lorebook` / `delete_lorebook`, `upsert_mode_injection` /
`delete_mode_injection` change them. This alters every later turn — say what you changed and why,
in one line, and keep prompts additive rather than rewriting wholesale.

## Plugins (QuickJS) — when a skill is not enough

A plugin is a manifest + `main.js` that registers **new tools** rather than instructions; it is
installed from 设置 → 插件 (import a zip or point it at a URL). Use a plugin when the capability
must be code with a stable tool name that skills can call; use a skill when the capability is a
sequence of existing tools.

## Do not

- Do not create a second skill that duplicates an existing one — `list_skills` first, then extend.
- Do not put secrets in a skill body, workflow definition, or plugin source. `request_secret`.
- Do not `auto_load` anything over a screen of text; every turn pays for it.
