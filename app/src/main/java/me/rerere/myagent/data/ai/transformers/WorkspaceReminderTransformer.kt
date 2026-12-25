package me.rerere.myagent.data.ai.transformers

import android.util.Log
import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.db.entity.WorkspaceEntity
import me.rerere.myagent.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import java.io.ByteArrayOutputStream
import java.nio.file.Paths

/**
 * Workspace 系统提示注入转换器
 *
 * 根据 workspace 状态向系统提示注入不同内容, 让模型"认知"到 workspace 并能在需要时指导用户:
 * - 已绑定且 shell 就绪: 注入完整 <workspace> 引导 (workspace_* 工具可用), 并读取
 *   ~/.agents、/workspace 和会话当前目录中的 AGENTS.md 作为工作区指令。
 * - 已绑定但 shell 未就绪: 注入 <workspace-setup>, 告知模型如何引导用户让 shell 就绪。
 * - 未绑定但存在至少一个 workspace: 注入 <workspace-setup>, 告知模型如何引导用户绑定。
 * - 完全没有 workspace: 不注入。
 *
 * 引导中包含 Rootfs 实际使用的 shell 与发行版, 避免模型默认按 bash / apt 来写命令。
 *
 * 工具是否真正提供仍由 ChatService.createWorkspaceToolsIfReady 决定 (仅 READY 时提供),
 * 本转换器只扩展模型对 workspace 的认知, 不改变工具可用性。
 */
class WorkspaceReminderTransformer(
    private val workspaceRepository: WorkspaceRepository,
    private val vmRepository: me.rerere.myagent.data.repository.VmRepository,
) : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val workspaceId = ctx.assistant.workspaceId?.toString()
        val workspace = workspaceId?.let { workspaceRepository.getById(it) }
        // 仅在未解析到绑定的 workspace 时才需要查询是否存在其它 workspace (短路避免多余查询)
        val hasAnyWorkspace = workspace != null || workspaceRepository.getAll().isNotEmpty()

        val readyWorkspace = workspace?.takeIf { it.shellStatus == WorkspaceShellStatus.READY.name }
        var prompt = buildWorkspaceReminder(
            workspace = workspace,
            hasAnyWorkspace = hasAnyWorkspace,
            cwd = ctx.workspaceCwd,
            shell = readyWorkspace?.let { workspaceRepository.rootfsShell(it.id) },
            distro = readyWorkspace?.let { readDistroName(it.id) },
        ) ?: return messages

        // 与 ChatToolFactory.createWorkspaceToolsIfReady 保持一致: 仅在 shell 就绪时才读取 AGENTS.md 作为工作区指令
        if (readyWorkspace != null) {
            prompt += buildAgentsPrompt(readyWorkspace.id, ctx.workspaceCwd)
            prompt += buildVmPrompt(readyWorkspace.id)
        }

        // 追加到第一条 system 消息; 若不存在则插入一条
        val systemIndex = messages.indexOfFirst { it.role == MessageRole.SYSTEM }
        return if (systemIndex >= 0) {
            messages.toMutableList().apply {
                this[systemIndex] = this[systemIndex]
                    .appendText("\n\n$prompt")
                    .copy(isSynthetic = true)
            }
        } else {
            listOf(UIMessage.system(prompt).copy(isSynthetic = true)) + messages
        }
    }

    /**
     * 这个工作区里装了哪些整机环境。模型必须知道「Linux 沙盒」之外还有一台 Android，
     * 否则它会把所有需求都当成在 proot 里解决。
     */
    private suspend fun buildVmPrompt(workspaceId: String): String {
        val vms = runCatching { vmRepository.instances(workspaceId) }.getOrDefault(emptyList())
        if (vms.isEmpty()) return ""
        return buildString {
            appendLine()
            appendLine()
            appendLine("<virtual-environments>")
            appendLine("This workspace also hosts virtual machines running under QEMU inside the same rootfs. These are whole operating systems, not containers:")
            vms.forEach { vm ->
                append("- \"${vm.name}\" (${vm.imageName.ifBlank { vm.imageId }}), state=${vm.vmState().name}")
                if (vm.vmState() == me.rerere.vm.VmState.RUNNING) {
                    append(", adb=127.0.0.1:${vm.adbPort}, vnc=127.0.0.1:${vm.vncPort}")
                }
                appendLine()
            }
            appendLine("Tools: `vm_list`, `vm_status`, `vm_start`, `vm_stop`, `vm_shell` (runs INSIDE the guest, root on Android images), `vm_push`/`vm_pull`, `vm_screencap`, `vm_install_apk`, `vm_input` (tap/swipe/text/key), `vm_ui_dump`, `vm_logcat`, `vm_install_image`.")
            appendLine("Use the Linux tools (`workspace_shell`) for the host rootfs and the `vm_*` tools for anything that must run inside the VM. Booting can take minutes under pure TCG emulation; poll `vm_status` instead of retrying blindly.")
            append("</virtual-environments>")
        }
    }

    private suspend fun buildAgentsPrompt(workspaceId: String, cwd: String?): String {
        // ProotShellRunner 将 HOME 固定为 /root；相对 PWD 按 /workspace 解析。
        val workingDirectory = Paths.get("/workspace")
            .resolve(cwd?.takeIf { it.isNotBlank() } ?: ".")
            .normalize()
        val paths = linkedSetOf(
            "/root/.agents/AGENTS.md",
            "/workspace/AGENTS.md",
            workingDirectory.resolve("AGENTS.md").toString(),
        )
        val instructions = paths.mapNotNull { path ->
            readRootfsText(workspaceId, path, MAX_AGENTS_BYTES)?.let { path to it }
        }
        if (instructions.isEmpty()) return ""
        return buildString {
            appendLine()
            appendLine()
            appendLine("<workspace_instructions>")
            appendLine("Follow the AGENTS.md instructions below.")
            instructions.forEach { (path, content) ->
                appendLine()
                appendLine("AGENTS.md source: $path")
                appendLine(content)
            }
            append("</workspace_instructions>")
        }
    }

    private suspend fun readDistroName(workspaceId: String): String? =
        OS_RELEASE_PATHS.firstNotNullOfOrNull { path ->
            readRootfsText(workspaceId, path, MAX_OS_RELEASE_BYTES)?.let(::parseOsReleaseName)
        }

    // 文件不存在、过大或不可读时返回 null, 不影响提示词的其余部分
    private suspend fun readRootfsText(workspaceId: String, path: String, maxBytes: Long): String? {
        return try {
            val size = workspaceRepository.rootfsFileSize(workspaceId, path)
            require(size <= maxBytes) { "$path exceeds $maxBytes bytes" }
            // 每次重建提示词都会重读这几份文件（AGENTS.md ×3 + /etc/os-release），而它们几小时
            // 才变一次。size 变了立刻重读；否则 TTL 内复用，跨 transform 实例共享。
            val key = "$workspaceId:$path"
            val now = System.currentTimeMillis()
            val cached = textCache[key]
            if (cached != null && cached.size == size && now - cached.readAtMs < CACHE_TTL_MS) {
                cached.text
            } else {
                val content = ByteArrayOutputStream().use { output ->
                    workspaceRepository.exportRootfsFile(workspaceId, path, output)
                    output.toString(Charsets.UTF_8.name())
                }
                val result = content.takeIf { it.isNotBlank() }
                if (textCache.size >= MAX_CACHE_ENTRIES) textCache.clear()
                textCache[key] = CachedText(size, result, now)
                result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("WorkspaceReminder", "Skipping workspace file: $path", e)
            null
        }
    }

    private data class CachedText(val size: Long, val text: String?, val readAtMs: Long)

    private companion object {
        const val MAX_AGENTS_BYTES = 64L * 1024
        const val MAX_OS_RELEASE_BYTES = 16L * 1024
        const val CACHE_TTL_MS = 60_000L
        const val MAX_CACHE_ENTRIES = 64
        val textCache = java.util.concurrent.ConcurrentHashMap<String, CachedText>()
        val OS_RELEASE_PATHS = listOf("/etc/os-release", "/usr/lib/os-release")
    }
}

/**
 * 纯函数: 根据 workspace 状态选择要注入的系统提示, 返回 null 表示不注入。
 * 抽离出来以便单元测试, 不依赖 Android / Repository。
 *
 * - workspace 就绪 (READY): 完整工具引导。
 * - workspace 已绑定但未就绪: 指导用户安装/修复 rootfs。
 * - 未绑定但存在 workspace: 指导用户绑定。
 * - 其它 (无 workspace): null。
 */
internal fun buildWorkspaceReminder(
    workspace: WorkspaceEntity?,
    hasAnyWorkspace: Boolean,
    cwd: String? = null,
    shell: String? = null,
    distro: String? = null,
): String? = when {
    workspace != null && workspace.shellStatus == WorkspaceShellStatus.READY.name ->
        buildWorkspacePrompt(workspace, shell ?: "/bin/bash", distro, cwd)

    workspace != null -> buildWorkspaceNotReadyPrompt(workspace)

    hasAnyWorkspace -> buildWorkspaceUnboundPrompt()

    else -> null
}


private const val MAX_DISTRO_NAME_LENGTH = 80

/** 从 os-release 内容中取发行版名称, 优先 PRETTY_NAME, 其次 NAME + VERSION_ID */
internal fun parseOsReleaseName(content: String): String? {
    val values = content.lineSequence()
        .map { it.trim() }
        .filter { !it.startsWith("#") && it.indexOf('=') > 0 }
        .associate { line ->
            line.substringBefore('=') to line.substringAfter('=').trim().removeSurrounding("\"").removeSurrounding("'")
        }
    val name = values["PRETTY_NAME"]?.takeIf { it.isNotBlank() }
        ?: listOfNotNull(values["NAME"], values["VERSION_ID"]).joinToString(" ")
    // 内容来自 Rootfs 内的文件, 拼进系统提示前去掉控制字符并限制长度
    return name.filterNot { it.isISOControl() }.trim().take(MAX_DISTRO_NAME_LENGTH).ifBlank { null }
}

private fun buildWorkspacePrompt(
    workspace: WorkspaceEntity,
    shell: String,
    distro: String?,
    cwd: String? = null,
): String = buildString {
    appendLine("<workspace>")
    appendLine("You have access to a persistent Linux workspace named \"${workspace.name}\", running in a sandboxed proot rootfs environment.")
    appendLine("- The workspace files area is mounted at `/workspace`. Use it as your working directory; files written there persist across turns of this conversation.")
    appendLine("- All paths passed to workspace tools must be absolute and inside the Rootfs (for example `/workspace/notes.md`).")
    if (distro != null) {
        appendLine("- The Rootfs distribution is $distro. Use its native package manager when you need to install missing tools.")
    }
    if (shell == "/bin/bash") {
        appendLine("- `workspace_shell` runs commands with `/bin/bash`.")
    } else {
        appendLine("- `workspace_shell` runs commands with `$shell`, a POSIX shell. Bash is not installed, so avoid bash-only syntax such as arrays, here-strings (`<<<`) and brace expansion.")
    }
    appendLine("- Available tools:")
    appendLine("  - `workspace_read_file`: read file contents.")
    appendLine("  - `workspace_write_file` / `workspace_edit_file`: create files, or make precise edits to existing files.")
    appendLine("  - `workspace_create_folder`: create a directory (and missing parents).")
    appendLine("  - `workspace_read_folder`: recursively list a directory as an indented tree.")
    appendLine("  - `workspace_shell`: run shell commands (the files area is mounted at /workspace).")
    appendLine("  - `workspace_run_background`: start a long-running command that persists across tool calls and survives after the call returns (dev servers, long installs, file watchers, batch jobs); returns a task id. The command runs in the FOREGROUND of its own persistent process, so do NOT append `&`.")
    appendLine("  - `workspace_background_status`: check status and recent output of background tasks (all, or one by task id).")
    appendLine("  - `workspace_background_kill`: stop a background task by task id.")
    appendLine("- Prefer `workspace_shell` for tasks that standard Unix tools handle well, and prefer `workspace_edit_file` for targeted edits over rewriting whole files.")
    appendLine("- To preview web files in the browser, start a static server with `workspace_run_background` (for example `python3 -m http.server 8000`) and then open it, since file:// breaks ES modules and fetch.")
    appendLine("- The skills directory is mounted at `/skills`. Each skill is a subdirectory `/skills/<skill-name>/` containing a `SKILL.md` (with `name` and `description` frontmatter) plus any supporting files. Read a skill's `SKILL.md` before using it, and follow its instructions.")
    appendLine("- Files the user uploaded are mounted at `/upload`. Treat `/upload` as READ-ONLY: read uploaded files from `/upload/<file-name>`, but never modify, overwrite, or delete anything there. If you need to change an uploaded file, copy it into `/workspace` first and edit the copy.")
    appendLine("- This app's own SQLite databases are mounted at `/app-db` (the main one is `/app-db/my_agent`, alongside its `-wal` and `-shm` files). Treat `/app-db` as READ-ONLY: query it with `sqlite3 -readonly /app-db/my_agent 'SELECT ...'`, and never write, delete, move, or vacuum those files — the app keeps the database open, and a stray write can corrupt the user's chat history, memory, and settings. If you need to transform data, copy the file into `/workspace` and work on the copy. Core tables: `ConversationEntity` (id, title, update_at), `message_node` (conversation_id, messages), `MemoryEntity` (assistant_id, content), `vector_chunk` (collection, source, chunk_index, text, embedding BLOB of little-endian float32, dim, model — the dense vector library behind the `vector_*` tools), `favorites`, `managed_files`, `workspaces`. If the rootfs has no `sqlite3`, install it with the distro's package manager (`apt-get install -y sqlite3` or `apk add sqlite`). If a read-only open fails with `unable to open database file` (the `-shm` file is absent), copy the database into `/workspace` first and query the copy.")
    if (!cwd.isNullOrBlank()) {
        appendLine("- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands.")
    }
    append("</workspace>")
}

/**
 * 已绑定 workspace 但 shell 未就绪 (DISABLED / INSTALLING / BROKEN): 工具不可用, 指导用户使其就绪。
 */
private fun buildWorkspaceNotReadyPrompt(workspace: WorkspaceEntity): String = buildString {
    appendLine("<workspace-setup>")
    appendLine("A workspace named \"${workspace.name}\" is bound to this assistant, but its Linux shell is not ready (status: ${workspace.shellStatus}), so the workspace tools (workspace_read_file, workspace_write_file, workspace_edit_file, workspace_create_folder, workspace_read_folder, workspace_shell, workspace_run_background, workspace_background_status, workspace_background_kill) are NOT available right now.")
    val howto = when (workspace.shellStatus) {
        WorkspaceShellStatus.INSTALLING.name ->
            "the rootfs is currently installing; ask them to wait for the install to finish, then send a new message."
        WorkspaceShellStatus.BROKEN.name ->
            "the rootfs is broken; ask them to open Extensions > Workspace, open this workspace, and reinstall/repair its rootfs until the shell status shows Ready."
        else ->
            "ask them to open Extensions > Workspace, open this workspace, and install its rootfs until the shell status shows Ready."
    }
    appendLine("If the user wants to use the workspace, explain in the user's language how to make it ready: $howto")
    appendLine("Do not claim to have workspace tools or attempt to call them until the shell status is Ready.")
    append("</workspace-setup>")
}

/**
 * 存在 workspace 但未绑定到当前助手: 工具不可用, 指导用户绑定。
 */
private fun buildWorkspaceUnboundPrompt(): String = buildString {
    appendLine("<workspace-setup>")
    appendLine("The user has a workspace, but none is bound to this assistant, so the workspace tools (workspace_read_file, workspace_write_file, workspace_edit_file, workspace_create_folder, workspace_read_folder, workspace_shell, workspace_run_background, workspace_background_status, workspace_background_kill) are NOT available.")
    appendLine("If the user asks to save files or run shell / Linux commands in a workspace, explain in the user's language how to enable it:")
    appendLine("1. Tap the + button in the chat input bar and select a workspace to bind it to this assistant.")
    appendLine("2. If that workspace's shell is not Ready yet, open Extensions > Workspace, open the workspace, and install its rootfs until the shell status shows Ready.")
    appendLine("Do not claim to have workspace tools or attempt to call them until a workspace is bound and its shell is Ready.")
    append("</workspace-setup>")
}

private fun UIMessage.appendText(extra: String): UIMessage {
    // Append to the LAST text part, not the first: the assistant builds the system message as
    // [stable, volatile] so a cache breakpoint can sit on the stable block, and the workspace
    // reminder (cwd, AGENTS.md, shell state) is per-turn dynamic. Appending it to part 0
    // rewrote the cached prefix every step.
    val updatedParts = parts.toMutableList()
    val lastTextIndex = updatedParts.indexOfLast { it is UIMessagePart.Text }
    if (lastTextIndex >= 0) {
        val text = updatedParts[lastTextIndex] as UIMessagePart.Text
        updatedParts[lastTextIndex] = text.copy(text = text.text + extra)
    } else {
        updatedParts.add(UIMessagePart.Text(extra))
    }
    return copy(parts = updatedParts)
}
