---
name: remote-dev
description: Work on a real machine over SSH from the phone — exec, SFTP, remote LSP diagnostics and renames, and DAP debugging — instead of driving a terminal UI on a screen.
category: dev
allowed-tools: ssh_exec ssh_exec_saved save_ssh_host list_ssh_hosts delete_ssh_host ssh_upload ssh_download ssh_forget_host_key remote_lsp remote_debug shizuku_exec mcp_add mcp_list mcp_test workspace_shell
---

# Remote development

The phone is the controller, not the machine. Anything that is really "code work" belongs on a
host reached over SSH — file edits go through SFTP, semantic questions go to the remote language
server, and only interactive TUIs need the app's SSH terminal window.

## Pick the right channel

| Job | Channel |
|---|---|
| One-off command, script, build | `ssh_exec` (ad-hoc host) / `ssh_exec_saved` (saved host name) |
| Read/write a file | `ssh_download` / `ssh_upload` (SFTP) — not `cat` over `ssh_exec` |
| "Where is this symbol used?", rename, type errors | `remote_lsp` — runs **on** the host |
| Step a real debugger | `remote_debug` |
| An MCP server that lives on the host | `mcp_add` with an `ssh_stdio` transport |
| Linux tooling with no host at all | `workspace_shell` (PRoot inside `~`) |
| Interactive TUI you must watch | tell the user to open 抽屉 → SSH 窗口; your tools are line-oriented |

## First contact

1. `list_ssh_hosts` — a saved host already carries credentials, key and `known_hosts`.
2. Nothing suitable? ask the user for host / user / auth, then `save_ssh_host`. Never put a
   password in a message; use `request_secret` and store it in the vault.
3. `ssh_exec_saved` with something harmless (`uname -a && pwd`) before assuming the shape of the
   environment.

## Two failure modes that look like "the host is down"

- **The login shell is not bash.** `fish` (common on Arch) rejects `$(…)`, `&&`, `2>&1`. Wrap
  POSIX syntax: `ssh_exec(command="bash -lc 'cd /srv && make -j4'")`. If you see
  `Unknown command` on a line that works locally, this is why.
- **The channel is not the process.** A non-interactive exec dies with its channel. Long work
  must be detached — `tmux new -d -s job 'make'` or `nohup … > log 2>&1 &` — then poll the log.
  A `sleep 3600` in a foreground exec will time out and be killed.

Exit status, stderr and truncation are returned as structured fields. Read them; do not treat an
empty stdout as success.

## File edits

Round-trip through SFTP: `ssh_download` → edit locally with `workspace_edit_file` → `ssh_upload`.
For a one-line fix a `sed -i` over `ssh_exec` is fine only when the pattern is unambiguous; verify
by re-reading the file (`ssh_download` to a temp path, or `sed -n` of the range).

After a host re-key you get a host-key mismatch: `ssh_forget_host_key` once, then retry. Do not
work around it by disabling verification.

## Code intelligence

`remote_lsp` answers what text search cannot: diagnostics for a file, definition, references,
hover type, safe rename. Prefer it over `grep` for "what breaks if I change this".

`remote_debug` speaks DAP: set breakpoints, launch/attach, continue, step, read stack frames and
variables. It needs the remote debug adapter installed; a missing adapter is an explicit error,
not a silent no-op.

## MCP on the host

`mcp_add` accepts an `ssh_stdio` transport — the server process runs on the remote machine and its
tools appear in this assistant's tool list. After adding: `mcp_test` (handshake), `mcp_list_tools`
(names and schemas), then call them by their exposed names. `mcp_set_tool_approval` decides which
of those tools may run without a card.

## Do not

- Do not paste keys or passwords into `ssh_exec` commands — they land in the transcript.
- Do not run destructive remote commands (`rm -rf`, migrations, `git reset --hard`) without
  stating the exact target and getting a confirmation.
- Do not assume `sudo` is passwordless; probe with `sudo -n true`.
