package me.rerere.myagent.data.ai

import android.util.Log
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.myagent.data.agentdef.LocalToolGroups
import me.rerere.myagent.data.ai.tools.LocalToolGroupPolicy
import me.rerere.myagent.data.ai.tools.LocalToolOption
import me.rerere.myagent.data.ai.tools.LocalTools
import me.rerere.myagent.data.ai.tools.TOOL_SURFACE_AUTO_DIRECT_MAX
import me.rerere.myagent.data.ai.tools.TOOL_SURFACE_HARD_DIRECT_MAX
import me.rerere.myagent.data.ai.tools.ToolInvocationContext
import me.rerere.myagent.data.ai.tools.ToolInvocationContexts
import me.rerere.myagent.data.ai.tools.ToolSurfaceMode
import me.rerere.myagent.data.ai.tools.decideCatalog
import me.rerere.myagent.data.model.Assistant
import kotlin.uuid.Uuid

/**
 * P2-01 — the single tool-surface assembly point.
 *
 * ## Why
 *
 * The app used to call `localTools.getTools(assistant.localTools, …)` from six places
 * (workflow fire, cron direct mode, the fast-path router, the rerun/regenerate rebuild, the
 * normal chat turn, and the legacy tool factory), and each one hand-built its own
 * [ToolInvocationContext]. Two consequences, both observed:
 *
 *  1. **Context drift** — a new field (T-04, T-09, the `show_image` modality fix) had to be
 *     threaded through five hand-written literals; miss one and that path silently offers a
 *     different surface than the others.
 *  2. **Surface drift** — a change to *which* options a path assembles had no single owner.
 *
 * [resolve] is now the only caller of `LocalTools.getTools` in the app, and the context
 * factories below are the only place a context literal is produced
 * ([ToolInvocationContexts] holds the actual field values). A future semantic change — the
 * P2-02 per-tool filter, the P2-04 independent sub-agent surface, an extra context field —
 * lands here and is correct at every call site by construction.
 *
 * ## Not (yet) covered
 *
 * This resolves the **local tool face**. The wider chat surface that `ChatService` builds on
 * top of it (workspace / cold-memory / skill / MCP / compaction tools) still has two assembly
 * sites there; unifying those is a follow-up, deliberately kept out of this zero-behaviour
 * refactor.
 */
object ToolSurfaceResolver {

    private const val TAG = "ToolSurface"

    /**
     * What [resolveSmart] decided, so every call site branches on one value instead of
     * re-deriving the mode from the assistant.
     */
    data class ResolvedToolSurface(
        /** Tools that keep a full schema this turn. */
        val tools: List<Tool>,
        /** Local groups withheld from [tools]; empty when [useCatalog] is false. */
        val cataloguedGroups: List<LocalToolOption>,
        /** True when the caller must build the `tool_search` / `tool_open` catalog instead. */
        val useCatalog: Boolean,
    )

    /**
     * Resolve the local surface and decide whether it is catalogued.
     *
     * The decision needs the *real* tool count, which only exists after assembly, so this
     * assembles once and may assemble the direct subset a second time when it has to fall
     * back to the catalogue. That second pass is bounded by
     * [LocalToolGroupPolicy.ALWAYS_DIRECT], and it only happens when a surface is large
     * enough that the extra allocation is irrelevant next to the request it saves.
     *
     * @param extraToolCount tools added outside [LocalTools] (MCP, plugins) that also ride
     *   on every request. Included in the thresholds so a small local surface plus fifty MCP
     *   tools still catalogues.
     */
    fun resolveSmart(
        localTools: LocalTools,
        assistant: Assistant,
        context: ToolInvocationContext,
        extraToolCount: Int = 0,
    ): ResolvedToolSurface {
        val effective = LocalToolGroups.effective(assistant.localTools)
        fun directSurface(): ResolvedToolSurface = ResolvedToolSurface(
            tools = localTools.getTools(
                options = effective,
                invocationContext = context,
                disabledToolNames = assistant.disabledLocalTools,
                workspaceId = assistant.workspaceId?.toString(),
            ),
            cataloguedGroups = emptyList(),
            useCatalog = false,
        )

        val mode = assistant.toolSurfaceMode
        if (mode != ToolSurfaceMode.PROGRESSIVE_CATALOG) {
            val direct = directSurface()
            val count = direct.tools.size + extraToolCount
            if (!decideCatalog(mode, count)) return direct
            if (mode == ToolSurfaceMode.DIRECT) {
                Log.w(
                    TAG,
                    "DIRECT requested but the surface has $count tools (cap " +
                        "${TOOL_SURFACE_HARD_DIRECT_MAX}); cataloguing instead — a schema block " +
                        "that large starves the conversation and the model cannot choose reliably.",
                )
            }
        }

        val partition = LocalToolGroupPolicy.partition(effective)
        val tools = localTools.getTools(
            options = partition.direct,
            invocationContext = context,
            disabledToolNames = assistant.disabledLocalTools,
            workspaceId = assistant.workspaceId?.toString(),
        )
        Log.i(
            TAG,
            "catalogued surface: ${tools.size} direct + $extraToolCount extra tools " +
                "(mode=$mode)",
        )
        return ResolvedToolSurface(tools, partition.catalogued, true)
    }

    /**
     * The ONE place the app asks [LocalTools] for a surface. `assistant.localTools` is the
     * canonical option list for every caller (headless paths included — they pass the
     * assistant the run belongs to).
     */
    fun resolve(
        localTools: LocalTools,
        assistant: Assistant,
        context: ToolInvocationContext,
    ): List<Tool> = localTools.getTools(
        // 默认组（向量检索）并进来：存储里不必写它，旧助手升级后照旧拿到 vector_*。
        options = LocalToolGroups.effective(assistant.localTools),
        invocationContext = context,
        // P2-02 - the per-tool deny-list rides along with the option list it refines.
        disabledToolNames = assistant.disabledLocalTools,
        workspaceId = assistant.workspaceId?.toString(),
    )

    /**
     * Catalog-aware variant: the cheap, frequently-used groups keep a full schema, and the rest
     * are handed to [catalogued] so the caller can expose them through `tool_search` /
     * `tool_open` instead of serializing every schema on every request.
     *
     * Returns the direct tools only. [catalogued] receives the groups that were withheld, in
     * declaration order; it is null in [ToolSurfaceMode.DIRECT], which is the exact behaviour
     * of the plain [resolve] above.
     */
    fun resolvePartitioned(
        localTools: LocalTools,
        assistant: Assistant,
        context: ToolInvocationContext,
        catalogued: ((List<LocalToolOption>) -> Unit)?,
    ): List<Tool> = if (catalogued == null) {
        resolve(localTools, assistant, context)
    } else {
        val effective = LocalToolGroups.effective(assistant.localTools)
        val partition = LocalToolGroupPolicy.partition(effective)
        catalogued(partition.catalogued)
        localTools.getTools(
            options = partition.direct,
            invocationContext = context,
            disabledToolNames = assistant.disabledLocalTools,
            workspaceId = assistant.workspaceId?.toString(),
        )
    }

    /**
     * Interactive turn / tool-loop / rerun rebuild — the model is about to receive these
     * schemas, so the modality and both sub-agent gates come from the assistant + model.
     */
    fun chatContext(
        assistant: Assistant,
        conversationId: Uuid,
        model: Model,
        isHeadless: Boolean,
        appPlaybook: (suspend (fileName: String) -> String?)? = null,
    ): ToolInvocationContext = ToolInvocationContexts.chat(
        assistantId = assistant.id.toString(),
        conversationId = conversationId.toString(),
        isHeadless = isHeadless,
        // show_image keys its result envelope off this — a text-only model gets told it
        // cannot see the image instead of confabulating one.
        modelCanSeeImages = Modality.IMAGE in model.inputModalities,
        // generate_video keys its result envelope off this the same way.
        modelCanSeeVideos = Modality.VIDEO in model.inputModalities,
        // T-04 / (4) — gates subagent_dispatch's `include_recent_turns` parameter.
        subAgentContextRefsEnabled = assistant.enableSubAgentContextRefs,
        // T-09 / (8) — gates subagent_dispatch's `tools` parameter (schema AND behaviour).
        subAgentToolSurfaceEnabled = assistant.enableSubAgentToolSurface,
        // Screen-automation experience memory: the cold-memory reader for an app's playbook.
        // Supplied by ChatService (which owns the workspace binding); null keeps the tool
        // results exactly as they were when cold memory is off.
        appPlaybook = appPlaybook,
    )

    /** Phase 16 fast-path router — tools are executed, never shown to a model. */
    fun fastPathContext(
        assistant: Assistant,
        conversationId: Uuid,
    ): ToolInvocationContext = ToolInvocationContexts.fastPath(
        assistantId = assistant.id.toString(),
        conversationId = conversationId.toString(),
        subAgentToolSurfaceEnabled = assistant.enableSubAgentToolSurface,
    )

    /** Workflow fire / cron direct mode — no conversation, no model, guard is on. */
    fun headlessContext(assistantId: Uuid): ToolInvocationContext =
        ToolInvocationContexts.headless(assistantId.toString())

    /**
     * The historical `getTools(options)` shape: no context at all. Kept as a named constant so
     * a "contextless" caller reads as a deliberate choice rather than a forgotten argument.
     */
    val contextless: ToolInvocationContext = ToolInvocationContext.EMPTY
}
