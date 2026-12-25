package me.rerere.myagent.service

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.ui.limitContext
import me.rerere.common.android.Logging
import me.rerere.myagent.AppScope
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import me.rerere.myagent.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.myagent.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.myagent.RouteActivity
import me.rerere.myagent.utils.cancelNotification
import me.rerere.myagent.utils.sendNotification
import me.rerere.myagent.R
import me.rerere.myagent.data.ai.AssistantResolver
import me.rerere.myagent.data.ai.AssistantContinuation
import me.rerere.myagent.data.ai.AutomationRecorder
import me.rerere.myagent.data.ai.tools.AppPlaybookFile
import me.rerere.myagent.data.ai.tools.AppPlaybookRules
import me.rerere.myagent.data.ai.GenerationChunk
import me.rerere.myagent.data.ai.GenerationExitReason
import me.rerere.myagent.data.ai.GenerationLoop
import me.rerere.myagent.data.ai.ModelRouter
import me.rerere.myagent.data.ai.ContextBudgetPlanner
import me.rerere.myagent.data.memory.TaskBoundary
import me.rerere.myagent.data.ai.ContextCompactionPlanner
import me.rerere.myagent.data.ai.ContextCompactionPresentation
import me.rerere.myagent.data.ai.CompactedMessageView
import me.rerere.myagent.data.ai.ContextCompactionView
import me.rerere.myagent.data.ai.ToolSurfaceResolver
import me.rerere.myagent.data.ai.TranslationHandler
import me.rerere.myagent.data.ai.mcp.McpManager
import me.rerere.myagent.data.ai.tools.TOOL_CATALOG_MAX_SUMMARY_CHARS
import me.rerere.myagent.data.ai.tools.ToolActivationState
import me.rerere.myagent.data.ai.tools.ToolCatalog
import me.rerere.myagent.data.ai.tools.ToolCatalogEntry
import me.rerere.myagent.data.ai.tools.ToolCatalogSource
import me.rerere.myagent.data.ai.tools.ToolSurfaceComposer
import me.rerere.myagent.data.ai.tools.PluginToolVisibility
import me.rerere.myagent.plugin.PluginKvScope
import me.rerere.myagent.plugin.pluginAdminTools
import me.rerere.myagent.data.ai.tools.ToolSurfaceMode
import me.rerere.myagent.data.ai.tools.buildToolCatalogTools
import me.rerere.myagent.data.ai.tools.ChatToolFactory
import me.rerere.myagent.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.myagent.data.ai.tools.LocalTools
import me.rerere.myagent.data.ai.tools.createSearchTools
import me.rerere.myagent.data.ai.tools.createSkillTools
import me.rerere.myagent.data.ai.tools.assistantPreferredSkillCategories
import me.rerere.myagent.data.ai.tools.CompactionToolResult
import me.rerere.myagent.data.ai.tools.buildCompactionTools
import me.rerere.myagent.data.ai.tools.createWorkspaceTools
import me.rerere.myagent.data.ai.tools.buildColdMemoryTools
import me.rerere.myagent.data.ai.tools.ColdMemoryDoc
import me.rerere.myagent.data.ai.tools.ColdMemoryRules
import me.rerere.myagent.data.ai.tools.ColdMemoryWriteResult
import me.rerere.myagent.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.myagent.data.preferences.isWorkspaceToolName
import me.rerere.myagent.data.files.FileFolders
import me.rerere.myagent.data.files.SkillManager
import me.rerere.myagent.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.myagent.data.ai.transformers.ContextBudgetReminderTransformer
import me.rerere.myagent.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.myagent.data.ai.transformers.OcrTransformer
import me.rerere.myagent.data.ai.transformers.PlaceholderTransformer
import me.rerere.myagent.data.ai.transformers.PromptInjectionTransformer
import me.rerere.myagent.data.ai.transformers.RegexOutputTransformer
import me.rerere.myagent.data.ai.transformers.TemplateTransformer
import me.rerere.myagent.data.ai.transformers.ThinkTagTransformer
import me.rerere.myagent.data.ai.transformers.TimeReminderTransformer
import me.rerere.myagent.data.ai.transformers.TrpgStateReminderTransformer
import me.rerere.myagent.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.myagent.data.event.AppEvent
import me.rerere.myagent.data.event.AppEventBus
import me.rerere.myagent.data.datastore.SettingsStore
import me.rerere.myagent.data.datastore.Settings
import me.rerere.myagent.data.datastore.AutoCompactionThresholdMode
import me.rerere.myagent.data.datastore.findModelById
import me.rerere.myagent.data.datastore.findProvider
import me.rerere.myagent.data.datastore.getContextCompactionTargetTokens
import me.rerere.myagent.data.datastore.getCurrentAssistant
import me.rerere.myagent.data.datastore.getCurrentChatModel
import me.rerere.myagent.data.datastore.getEffectiveContextLength
import me.rerere.myagent.data.datastore.resolveChatModel
import me.rerere.myagent.data.files.FilesManager
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.model.ConversationCompaction
import me.rerere.myagent.data.model.MessageNode
import me.rerere.myagent.data.model.AssistantAffectScope
import me.rerere.myagent.data.model.localFileUrls
import me.rerere.myagent.data.model.replaceRegexes
import me.rerere.myagent.data.model.toMessageNode
import me.rerere.myagent.data.repository.ConversationRepository
import me.rerere.myagent.data.repository.FolderRepository
import me.rerere.myagent.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.myagent.web.BadRequestException
import me.rerere.myagent.web.NotFoundException
import me.rerere.myagent.utils.applyPlaceholders
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import me.rerere.myagent.data.usage.UsageCallContext
import me.rerere.myagent.data.usage.UsagePurpose

private const val TAG = "ChatService"
private const val COMPACTION_REQUEST_TIMEOUT_MS = 3 * 60_000L
private const val COMPACTION_TOTAL_TIMEOUT_MS = 8 * 60_000L
private const val COMPACTION_MAX_REQUEST_OUTPUT_TOKENS = 16_384
private const val MAX_PARALLEL_COMPACTION_REQUESTS = 4
private const val MAX_FULL_CONTEXT_MAP_GROUPS = 8
/**
 * Cap the automatic-compaction raw tail at half of the trigger threshold (after reserving room
 * for the summary itself). Landing right at the trigger means the very next tool result crosses
 * it again, forcing a brand-new summary - a new request prefix and therefore a full cache miss -
 * on almost every turn. Leaving this much headroom lets several turns reuse the same cached
 * prefix before compaction has to fire again.
 */
private const val COMPACTION_TAIL_BUDGET_PERCENT = 50

/**
 * Raw messages a model-initiated `compact_context` call keeps verbatim. Matches the automatic
 * compaction path so a tool-driven compaction is no more aggressive than the background one.
 */
private const val COMPACTION_TOOL_KEEP_RECENT_MESSAGES = 32
private const val MIN_AUTOMATIC_TAIL_BUDGET_TOKENS = 512
/**
 * Streaming chunks can arrive once per token. Persisting every chunk rewrites all message nodes
 * and can throttle the provider, while persisting only at the end loses the visible response when
 * the user changes screens or the process is killed. Keep the durable snapshot reasonably fresh
 * without turning Room into the stream's bottleneck.
 */
private const val STREAMING_PERSIST_INTERVAL_MS = 500L

private fun Throwable.isContextLimitError(): Boolean {
    val markers = listOf(
        "context length",
        "context window",
        "maximum context",
        "max context",
        "context length exceeded",
        "maximum tokens",
        "prompt is too long",
        "prompt too long",
        "too many tokens",
        "token limit",
        "input is too long",
        "exceeds the model",
        "exceed.*context",
    )
    return generateSequence(this) { it.cause }
        .take(8)
        .any { cause ->
            val text = (cause.message.orEmpty() + " " + cause.toString())
                .lowercase()
                .replace('_', ' ')
            markers.any { marker ->
                if (marker.contains(".*")) Regex(marker).containsMatchIn(text) else marker in text
            }
        }
}

internal fun backgroundTextGenerationParams(
    model: Model,
    conversationId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = conversationId.toString(),
)

/**
 * Resolve the compression model's usable context ceiling. Shares one window with the reminder and
 * the automatic compaction trigger (see [Settings.getEffectiveContextLength]) so the compression
 * input budget is sized against the same number the rest of the pipeline reasons about.
 */
internal fun compactionContextLength(settings: Settings, model: Model): Int? =
    settings.getEffectiveContextLength(model)

/**
 * Resolve the model to compress against. `settings.compressModelId` defaults to (and is
 * user-selectable as) the "Auto" placeholder, a literal [Model] owned by the built-in
 * Falls through, in order: the configured model (unless its provider is disabled), the
 * current chat model (same guard), then the first model belonging to any enabled provider.
 * Returns null only when none of those is usable.
 */
internal fun resolveCompressionModel(settings: Settings): Model? {
    fun Model.takeIfUsable(): Model? {
        val provider = findProvider(settings.providers) ?: return null
        return if (provider.enabled) this else null
    }

    settings.findModelById(settings.compressModelId)?.takeIfUsable()?.let { return it }
    settings.getCurrentChatModel()?.takeIfUsable()?.let { return it }
    return settings.providers
        .filter { it.enabled }
        .flatMap { it.models }
        .firstNotNullOfOrNull { it.takeIfUsable() }
}

/**
 * The model a generation runs on: a routed fallback ([overrideModelId]) wins for that single
 * attempt, otherwise [Settings.resolveChatModel] - the same chain the chat page's top bar, model
 * chip and send guard read, so what they show is what gets called.
 */
internal fun resolveGenerationModel(
    settings: Settings,
    conversation: Conversation,
    overrideModelId: Uuid? = null,
    // 同桌/群聊：本轮发言者的模型。null 时退回会话助手（老行为）。
    speakerAssistantId: Uuid? = null,
): Model? =
    overrideModelId?.let { settings.findModelById(it) }
        ?: settings.resolveChatModel(conversation.chatModelId, speakerAssistantId ?: conversation.assistantId)

/**
 * 同桌/群聊：把**本轮真正产出的** assistant 消息记到 [authorId] 名下。
 *
 * [messageIdsBefore] 是生成开始前的全部消息 id 快照；不在其中的消息就是这一轮新写的
 * （新节点，或同一节点里的新版本）。只标这些，不能标「最后一条 assistant 消息」：
 * 一轮失败/被取消、什么也没产出时，最后一条是**上一位**发言者的回复，标错了会把轮转指针
 * 推到错误的人身上，历史也被改了作者。
 *
 * 工具循环里的中间 assistant 消息同样会中标，因为本轮新增的每一条都算这位说的。
 */
internal fun Conversation.markTurnAuthor(authorId: Uuid, messageIdsBefore: Set<Uuid>): Conversation {
    var changed = false
    val nodes = messageNodes.map { node ->
        var nodeChanged = false
        val messages = node.messages.map { message ->
            if (message.role != MessageRole.ASSISTANT ||
                message.id in messageIdsBefore ||
                message.authorAssistantId == authorId
            ) {
                message
            } else {
                nodeChanged = true
                message.copy(authorAssistantId = authorId)
            }
        }
        if (!nodeChanged) node else {
            changed = true
            node.copy(messages = messages)
        }
    }
    return if (changed) copy(messageNodes = nodes) else this
}

/** 生成开始前用于判定「本轮新增」的消息 id 集合。 */
internal fun Conversation.messageIdsSnapshot(): Set<Uuid> =
    messageNodes.flatMapTo(HashSet()) { node -> node.messages.map { it.id } }

/**
 * 编辑消息后「重算后续」的生成模式。
 *
 * 被保留的末尾消息是 assistant（用户手改过的那条）→ 这轮是**续写**：模型接着这条已定稿的
 * 回复往下写，产出必须是新的 assistant 消息（新节点），被改的正文一个字节都不能被合并覆盖。
 * 末尾是用户消息 → 普通新一轮（模型正常回答这位用户）。纯函数，便于单测锁住两种语义。
 */
internal fun continuationAfterEditedMessage(keptMessage: UIMessage?): AssistantContinuation =
    if (keptMessage?.role == MessageRole.ASSISTANT) AssistantContinuation.ContinueEditedAssistant
    else AssistantContinuation.None

/** Message for the compression failure thrown when [resolveCompressionModel] finds nothing
 *  usable, naming the setting so the resulting error card is actionable. */
internal fun compressionModelUnavailableMessage(): String =
    "No enabled provider is available for compression. Set a different model under " +
        "\"Compress Model\" in Settings."

/**
 * Locates the [UIMessagePart.Tool] with [toolCallId] anywhere in [conversation]'s message
 * nodes, across every message version in each node (not just the currently-selected
 * branch) - the same scope [ChatService.handleToolApproval] mutates. Returns null if no
 * such part exists.
 */
internal fun findToolCallPart(conversation: Conversation, toolCallId: String): UIMessagePart.Tool? =
    conversation.messageNodes.asSequence()
        .flatMap { it.messages.asSequence() }
        .flatMap { it.parts.asSequence() }
        .filterIsInstance<UIMessagePart.Tool>()
        .firstOrNull { it.toolCallId == toolCallId }

/**
 * Returns [conversation] with the [UIMessagePart.Tool] matching [toolCallId] replaced by
 * [transform]'s result, wherever it appears (see [findToolCallPart]). Returns [conversation]
 * unchanged if no matching part exists.
 */
internal fun replaceToolCallPart(
    conversation: Conversation,
    toolCallId: String,
    transform: (UIMessagePart.Tool) -> UIMessagePart.Tool,
): Conversation {
    var found = false
    val updatedNodes = conversation.messageNodes.map { node ->
        node.copy(
            messages = node.messages.map { msg ->
                msg.copy(
                    parts = msg.parts.map { part ->
                        if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) {
                            found = true
                            transform(part)
                        } else part
                    }
                )
            }
        )
    }
    return if (found) conversation.copy(messageNodes = updatedNodes) else conversation
}

/**
 * Result for a non-advancing automatic-compaction boundary (see
 * [ChatService.createAutomaticCompaction]): keep the existing compaction as a no-op rather
 * than aborting the turn, unless there is none to fall back to. Pure so the no-op-vs-throw
 * split is unit-testable without constructing a [ChatService].
 */
internal fun automaticCompactionNoOpResult(existingCompaction: ConversationCompaction?): ConversationCompaction =
    existingCompaction
        ?: throw IllegalStateException("No new messages available for automatic compaction")

/**
 * Records [compaction] via [onCreated] only when it is non-null, then returns it unchanged.
 * [ChatService.createAutomaticCompaction] returns null for a no-op boundary rather than the
 * pre-existing compaction (see its kdoc), specifically so its callers can tell a no-op apart
 * from a freshly created compaction when populating
 * [me.rerere.myagent.data.ai.CompactedMessageView.newlyCreatedAutoCompaction] -- recording a
 * no-op there would attach a "context compacted" tool card announcing a compaction that never
 * happened. Pure so the capture rule is unit-testable without constructing a [ChatService].
 */
internal fun recordAutoCompactionIfCreated(
    compaction: ConversationCompaction?,
    onCreated: (ConversationCompaction) -> Unit,
): ConversationCompaction? {
    compaction?.let(onCreated)
    return compaction
}

/**
 * A turn "stalled" when it ended without producing text the user can read: a hard failure
 * (any error, including retry exhaustion), or a success whose final assistant message carries
 * only reasoning/tool parts (or a blank text part) with no non-blank [UIMessagePart.Text].
 * Deliberate non-goal: detecting mid-sentence truncation of a turn that DID produce text -
 * there is no reliable signal for that, so it is treated as not stalled.
 */
internal fun isStalledTurn(succeeded: Boolean, lastMessage: UIMessage?): Boolean {
    if (!succeeded) return true
    if (lastMessage == null || lastMessage.role != MessageRole.ASSISTANT) return false
    return lastMessage.parts.filterIsInstance<UIMessagePart.Text>().none { it.text.isNotBlank() }
}

internal fun createForkConversation(
    source: Conversation,
    messageNodes: List<MessageNode>,
): Conversation = Conversation(
    id = Uuid.random(),
    assistantId = source.assistantId,
    messageNodes = messageNodes,
    customSystemPrompt = source.customSystemPrompt,
    modeInjectionIds = source.modeInjectionIds,
    lorebookIds = source.lorebookIds,
    workspaceCwd = source.workspaceCwd,
    folderId = source.folderId,
)

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
)

enum class ChatErrorSolution {
    CheckFastModelSettings,
}

private val inputTransformers by lazy {
    listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
    )
}

private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

/** Aux-generation kind tracked by [AuxJobRegistry]. */
internal enum class AuxJobKind { TITLE, SUGGESTION }

/**
 * Tracks the in-flight title/suggestion job per (conversation, kind) so a burst of aux
 * generations can't pile up against the same llama.cpp server slot and evict the main
 * conversation's cached prompt prefix. [launch] cancels-and-replaces any previous job
 * registered for the same key; [cancelAll] cancels every job for one conversation without
 * touching another conversation's. Jobs deregister themselves on completion (success,
 * failure, or cancellation) so the map never accumulates entries for finished work.
 * Extracted as a small dependency-free class so this is unit-testable without an Android
 * runtime or a constructed [ChatService].
 */
internal class AuxJobRegistry {
    private val jobs = ConcurrentHashMap<Pair<Uuid, AuxJobKind>, Job>()

    fun launch(
        scope: CoroutineScope,
        conversationId: Uuid,
        kind: AuxJobKind,
        block: suspend () -> Unit,
    ): Job {
        val key = conversationId to kind
        jobs[key]?.cancel()
        // LAZY-start + register-before-start (mirrors ConversationSession.setJob) so the
        // completion handler below can never fire before the job is in the map.
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        job.invokeOnCompletion { jobs.remove(key, job) }
        jobs[key] = job
        job.start()
        return job
    }

    fun cancelAll(conversationId: Uuid) {
        jobs.keys
            .filter { it.first == conversationId }
            .forEach { key -> jobs[key]?.cancel() }
    }

    /** True while a job is registered for this key. Test-observability hook for the
     *  deregister-on-completion guarantee [launch] documents. */
    internal fun isTracked(conversationId: Uuid, kind: AuxJobKind): Boolean =
        jobs.containsKey(conversationId to kind)
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val memoryEngine: me.rerere.myagent.data.memory.AssistantMemoryEngine,
    private val generationLoop: GenerationLoop,
    private val translationHandler: TranslationHandler,
    private val templateTransformer: TemplateTransformer,
    private val providerManager: ProviderManager,
    private val localTools: LocalTools,
    private val chatToolFactory: ChatToolFactory,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val toolApprovalPreferences: me.rerere.myagent.data.preferences.ToolApprovalPreferences,
    private val workspaceRepository: WorkspaceRepository,
    private val vmRepository: me.rerere.myagent.data.repository.VmRepository,
    private val folderRepository: FolderRepository,
    private val agentRunRepository: me.rerere.myagent.data.agentrun.AgentRunRepository,
    // The plugin kernel extends the surface at runtime from GenerationLoop, not from here, but
    // its tool count is part of the request this class sizes — see the AUTO threshold.
    private val pluginRegistry: me.rerere.myagent.plugin.PluginRegistry,
    private val json: kotlinx.serialization.json.Json,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository, vmRepository)

    /**
     * 技能笔记「升级为技能」的接缝：笔记工具只负责判定证据与生成 SKILL.md，
     * 真正落盘走 SkillManager（自带 .user-modified 标记与原子写）。
     */
    private val noteSkillPromoter: suspend (String, String) -> Result<String> = { name, content ->
        runCatching { skillManager.saveSkill(name, content) }
            .mapCatching { it ?: error("saveSkill returned null for '$name'") }
            .map { name }
    }

    // 统一会话管理
    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
    private val _sessionsVersion = MutableStateFlow(0L)

    // Title/suggestion aux-generation jobs, keyed per conversation - see AuxJobRegistry.
    private val auxJobs = AuxJobRegistry()

    // Model routing state: when the current model's generation fails after all
    // internal retries, this holds cooldown timers and picks the next candidate
    // from the user's favourites list. Pure in-memory — nothing persists.
    private val modelRouter = ModelRouter(
        nowMs = { android.os.SystemClock.elapsedRealtime() },
    )

    /**
     * Per-conversation mutex serialising state-mutating operations: handleToolApproval,
     * stopGeneration, the chunk-handling save path, and explicit DB writes. Without this
     * the audit reports identified multiple write races where a fresh approval mutation
     * gets clobbered by a concurrent write from a stale snapshot. Generation chunks
     * themselves are NOT held under this mutex — only the persist boundaries.
     */
    private val sessionMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private fun mutexFor(conversationId: Uuid): Mutex =
        sessionMutexes.getOrPut(conversationId) { Mutex() }

    private val compactionMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private fun compactionMutexFor(conversationId: Uuid): Mutex =
        compactionMutexes.getOrPut(conversationId) { Mutex() }

    /** Serialises full conversation rewrites, including periodic streaming snapshots. */
    private val persistenceMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private fun persistenceMutexFor(conversationId: Uuid): Mutex =
        persistenceMutexes.getOrPut(conversationId) { Mutex() }

    /**
     * T-03 / (1) - per-conversation activation state for the progressive tool catalog.
     *
     * Deliberately session-scoped and never persisted: which schemas the model opened is
     * discovery state, not user data, and losing it merely costs the model one extra
     * `tool_search` round-trip. [ToolActivationState] prunes names that leave the catalog on the
     * next turn, so a deleted server cannot leave a stale activation behind.
     */
    private val toolActivations = ConcurrentHashMap<Uuid, ToolActivationState>()

    private fun toolActivationFor(conversationId: Uuid): ToolActivationState =
        toolActivations.getOrPut(conversationId) { ToolActivationState() }

    /**
     * Builds the model-facing definition for one MCP tool. Extracted from the tool assembly block
     * so the direct surface and the catalog surface emit byte-identical definitions - if they
     * ever drift, a tool the model activates would behave differently from the same tool when
     * exposed directly.
     */
    private fun buildMcpTool(
        serverId: Uuid,
        serverName: String,
        tool: me.rerere.myagent.data.ai.mcp.McpTool,
    ): Tool {
        // Namespace MCP tools by a server-id slug so two enabled servers that each expose a tool
        // of the same name don't collide (which would 400 or mis-route to whichever server
        // registered last). Built by the same buildMcpToolName helper mcp_list_tools uses to
        // advertise this name to the model (#88), so the two can never drift. The execute lambda
        // below still calls callTool with the REAL tool.name, since the namespacing exists only
        // on the model-facing surface.
        val mcpToolName = me.rerere.myagent.data.ai.mcp.buildMcpToolName(serverId, serverName, tool.name)
        return Tool(
            name = mcpToolName,
            description = tool.description ?: "",
            parameters = { tool.inputSchema },
            // MCP servers' tool surfaces are opaque to us - we can't tell read from write or safe
            // from destructive - so every MCP call asks by default. `mcp__*` asks in Semi/Manual
            // regardless of the user's blacklist; Auto mode waives it (拍板 2026-10-16), and only
            // the named floor (mcp_add / mcp_update / …) still confirms every call. The HARDLINE
            // floor still applies via HardlineCommandGuard's `mcp__*` branch, which scans every
            // string arg for shell-content patterns (rm -rf /, mkfs, shutdown, encoded payloads).
            needsApproval = { true },
            execute = {
                mcpManager.callTool(serverId, tool.name, it.jsonObject)
            },
        )
    }

    /**
     * Catalog summary for one MCP tool. Kept short on purpose: the catalog exists to avoid
     * shipping full schemas, so a summary that grew to schema size would defeat it. The
     * `[untrusted]` marker matters - an MCP server's description is data we did not author, and
     * it is now the only thing the model sees before deciding to open the tool.
     */
    /**
     * Catalog entries for one local tool group.
     *
     * The schemas come from the SAME [LocalTools.getTools] call the direct surface uses, so a
     * tool activated out of the catalog is byte-identical to one that was never catalogued —
     * if these ever diverged, a tool would behave differently depending on how the model
     * reached it.
     *
     * Summaries are the tool's own first description line, prefixed with `[local]` so the model
     * can tell our own tools from an MCP server's when both appear in one `tool_search` result.
     */
    /**
     * Persists every sizable tool payload in [messages] into the CCR pool so the compaction
     * summary can point back at it.
     *
     * Compaction used to be irreversible: the summary replaced the raw output and nothing kept
     * the original. Now each summarized record carries `/tool_outputs/ccr-<handle>.txt`, which
     * only means something if the file is on disk — hence this pass. Content-addressed naming
     * makes it idempotent, so re-compacting the same conversation rewrites nothing.
     *
     * Best-effort by design: a disk problem must never fail a compaction that would otherwise
     * succeed. A record whose spill failed simply has no back-reference to offer — the planner
     * computes the tag from the text alone, so the pointer is still emitted; a later successful
     * spill (or a re-run) makes it resolvable.
     */
    private suspend fun spillRetainedToolOutputs(messages: List<UIMessage>) = withContext(Dispatchers.IO) {
        val poolDir = runCatching {
            File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
        }.getOrNull() ?: return@withContext

        val payloads = messages.flatMap { message ->
            message.parts.mapNotNull { part ->
                when (part) {
                    is UIMessagePart.Tool -> part.output
                        .filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n") { it.text }
                        .takeIf { it.length >= CCR_SPILL_MIN_CHARS }
                    is UIMessagePart.ToolResult -> part.content.toString()
                        .takeIf { it.length >= CCR_SPILL_MIN_CHARS }
                    else -> null
                }
            }
        }
        payloads.forEach { text ->
            runCatching {
                val handle = me.rerere.myagent.data.memory.ToolOutputPool.handleOf(text)
                val file = File(poolDir, "ccr-$handle.txt")
                if (!file.exists()) file.writeText(text)
            }.onFailure { Log.w(TAG, "spillRetainedToolOutputs: failed to spill a payload", it) }
        }
    }

    private companion object {
        /** Mirrors the planner's back-reference threshold: below this the pointer is noise. */
        const val CCR_SPILL_MIN_CHARS = 2_000
    }

    private fun localCatalogEntries(
        option: me.rerere.myagent.data.ai.tools.LocalToolOption,
        // 2026-11-07: 必须传真实 context。用 contextless 构建的 Tool 在执行时拿不到
        // callerAssistantId / callerConversationId，于是 subagent_dispatch 报
        // bad-parent-assistant-id、assistant_config 组报 no-assistant。而这两个恰恰
        // 只能经 catalog 激活进入工具面（不在 ALWAYS_DIRECT 里），所以之前必然全挂。
        context: me.rerere.myagent.data.ai.tools.ToolInvocationContext,
        // 逐工具黑名单与工作区必须跟直接面用同一份：目录条目也被 tool_open 注入并真的执行，
        // 少了 disabledToolNames 就等于「渐进目录模式下用户关掉的工具照旧能用」。
        assistant: Assistant,
    ): List<ToolCatalogEntry> = runCatching {
        localTools.getTools(
            options = listOf(option),
            invocationContext = context,
            disabledToolNames = assistant.disabledLocalTools,
            workspaceId = assistant.workspaceId?.toString(),
        ).map { tool ->
            val firstLine = tool.description
                .lineSequence()
                .firstOrNull { line -> line.isNotBlank() }
                .orEmpty()
                .trim()
            ToolCatalogEntry(
                name = tool.name,
                summary = "[local] " + (
                    firstLine.ifEmpty { "Local on-device tool." }
                        .take(TOOL_CATALOG_MAX_SUMMARY_CHARS)
                    ),
                source = ToolCatalogSource.LOCAL,
                tool = tool,
            )
        }
    }.getOrElse { t ->
        // 2026-11-07: 别静默吞。这个函数只在 progressive catalog 路径上被调用，
        // 吞掉异常会让某一组工具从 catalog 里凭空消失，模型和用户都看不到原因。
        android.util.Log.w("ChatService", "localCatalogEntries() failed; catalog entry skipped", t)
        emptyList()
    }

    private fun mcpCatalogSummary(tool: me.rerere.myagent.data.ai.mcp.McpTool): String {
        val firstLine = tool.description
            .orEmpty()
            .lineSequence()
            .firstOrNull { line -> line.isNotBlank() }
            .orEmpty()
            .trim()
        if (firstLine.isEmpty()) {
            return "[untrusted] External MCP tool with no description."
        }
        return "[untrusted] " + firstLine.take(TOOL_CATALOG_MAX_SUMMARY_CHARS)
    }

    /**
     * The catalogue half of a tool surface: `tool_search` / `tool_open` / `tool_close` plus the
     * schemas already activated in this conversation.
     *
     * One function rather than an inline block so the catalogue half of the surface has a name
     * and one owner; the turn assembly is already a deep `buildList`. (The rerun path,
     * [buildToolsForRerun], deliberately stays on the full direct list: it only *looks up* a
     * tool to re-execute and never sends schemas to a model, so a catalogued name there would
     * make "re-run this tool call" fail for tools the model had opened.)
     *
     * Both sources land in ONE catalog so the model has a single discovery surface:
     *  - MCP schemas are expensive by nature (one entry per remote tool, all opaque to us);
     *  - local groups outside [me.rerere.myagent.data.ai.tools.LocalToolGroupPolicy.ALWAYS_DIRECT]
     *    are searchable rather than serialized — a real device enabled 61 groups / 196 tools, and
     *    that fixed prefix was starving the conversation;
     *  - runtime plugin tools and the always-on plugin authoring tools are capabilities the model
     *    should be able to *find*, not a fixed schema tax on every request.
     *
     * [requiredNames] is the frozen allow-list of a narrowed sub-agent conversation, if any. Its
     * names may well live inside this catalog, so they are activated before the surface is
     * materialized — otherwise the allow-list would intersect an empty direct list and the child
     * would run tool-less.
     */
    private fun buildCatalogSurface(
        cataloguedGroups: List<me.rerere.myagent.data.ai.tools.LocalToolOption>,
        mcpTools: List<Triple<Uuid, String, me.rerere.myagent.data.ai.mcp.McpTool>>,
        pluginTools: List<Tool>,
        pluginAdminTools: List<Tool>,
        requiredNames: Collection<String>?,
        invocationContext: me.rerere.myagent.data.ai.tools.ToolInvocationContext,
        assistant: Assistant,
        conversationId: Uuid,
    ): CatalogSurface {
        val catalogEntries = buildList {
            addAll(
                cataloguedGroups.flatMap { option ->
                    localCatalogEntries(option, invocationContext, assistant)
                }
            )
            addAll(mcpTools.map { (serverId, serverName, tool) ->
                ToolCatalogEntry(
                    name = me.rerere.myagent.data.ai.mcp.buildMcpToolName(
                        serverId = serverId,
                        serverName = serverName,
                        toolName = tool.name,
                    ),
                    summary = mcpCatalogSummary(tool),
                    source = ToolCatalogSource.MCP,
                    tool = buildMcpTool(serverId, serverName, tool),
                )
            })
            // Plugin entries come last: the catalog's name dedupe keeps the first occurrence,
            // so a plugin can never shadow a built-in or an MCP name (same rule the registry
            // applies to its own surface).
            addAll(pluginTools.map { tool -> pluginCatalogEntry(tool, "[plugin]") })
            addAll(pluginAdminTools.map { tool -> pluginCatalogEntry(tool, "[plugin-admin]") })
        }
        // `side_review` / `web_fetch` / `web_extract` are added by LocalTools.getTools
        // unconditionally, so every catalogued group's localCatalogEntries(...) emits them
        // again. [ToolCatalog] collapses duplicate names to their first entry — the same rule
        // that keeps a plugin from shadowing a built-in — so the list is passed in precedence
        // order (local → MCP → plugin) and needs no dedupe here.
        val catalog = ToolCatalog(entries = catalogEntries)
        val activation = toolActivationFor(conversationId)
        // Drop names whose tool disappeared since the last turn so a stale activation can never
        // attempt to inject a schema that no longer exists (which would 400 the request).
        activation.retain(catalog.entries.mapTo(mutableSetOf()) { it.name })
        // A narrowed sub-agent names its capabilities, and those names usually live in the
        // catalog. Activate them before materializing so the frozen allow-list below keeps a
        // real schema for each instead of intersecting an empty direct list.
        if (!requiredNames.isNullOrEmpty()) {
            activation.activateRequired(catalog, requiredNames)
        }
        // Names actually materialized from the plugin half. The caller subtracts exactly these
        // from the host-tool pool: a plugin tool must not be callable by another plugin, while
        // a same-named built-in must stay callable (the catalog's first-wins dedupe already
        // made the built-in the entry, so only true plugin entries land in this set).
        val materializedPluginNames = activation.active()
            .filterTo(mutableSetOf()) { name -> catalog.entry(name)?.source == ToolCatalogSource.PLUGIN }
        return CatalogSurface(
            tools = buildList {
                addAll(buildToolCatalogTools(catalog = catalog, activation = activation))
                activation.active().forEach { activeName ->
                    catalog.entry(activeName)?.let { entry -> add(entry.tool) }
                }
            },
            pluginNames = materializedPluginNames,
        )
    }

    /**
     * A catalogued surface plus the plugin names it materialized.
     *
     * [pluginNames] is not "every plugin tool in the catalog" — it is the subset that actually
     * shipped a schema this turn. [ToolSurfaceComposer] subtracts exactly that subset from the
     * host-tool pool, so a same-named built-in stays callable through `ctx.tool(...)`.
     */
    private data class CatalogSurface(val tools: List<Tool>, val pluginNames: Set<String>)

    /** Runtime plugin tools plus the always-on authoring tools, for one turn. */
    private class PluginToolSurface(runtime: List<Tool>, admin: List<Tool>) {
        val runtime: List<Tool> = runtime
        val admin: List<Tool> = admin
        /** Every plugin tool this turn can offer; used for the AUTO threshold and direct mode. */
        val all: List<Tool> = runtime + admin
    }

    /**
     * Plugin tools belong to the surface assembly now, not to [GenerationLoop].
     *
     * They were appended after the caller's list because (a) they must stay out of the
     * host-tool pool (otherwise a plugin could call another plugin) and (b) a catalogued turn
     * had no way to describe them. Both are solved without a second assembly site:
     * [ToolSurfaceComposer] carries the built-in list as the host pool, and a catalogued turn
     * turns these tools into catalog entries.
     *
     * Two filters apply, in this order:
     *  - [PluginToolVisibility] keeps a mode-specific plugin (the `trpg_*` set) out of everyday
     *    conversations;
     *  - the assistant's per-tool deny list applies here too, so a disabled name is disabled for
     *    the model as well as for local tools.
     *
     * Failures are logged and degrade to "no plugin tools this turn": a broken plugin must never
     * take the whole turn down, and the authoring tools stay usable so the model can repair it.
     */
    private suspend fun pluginToolSurface(assistant: Assistant): PluginToolSurface {
        val runtime = runCatching {
            PluginToolVisibility
                .forAssistant(
                    pluginRegistry.tools(PluginKvScope.assistant(assistant.id)),
                    assistant,
                )
                .filterNot { it.name in assistant.disabledLocalTools }
        }.getOrElse { t ->
            Log.w(TAG, "plugin tools unavailable this turn; surface continues without them", t)
            emptyList()
        }
        val admin = runCatching {
            pluginAdminTools(registry = pluginRegistry, store = pluginRegistry.store, json = json)
        }.getOrElse { t ->
            Log.w(TAG, "plugin authoring tools unavailable this turn", t)
            emptyList()
        }
        return PluginToolSurface(runtime = runtime, admin = admin)
    }

    /**
     * Catalog entry for a plugin tool: provenance + the first meaningful line of its own
     * description, so `tool_search` hits read like every other source.
     */
    private fun pluginCatalogEntry(tool: Tool, label: String): ToolCatalogEntry = ToolCatalogEntry(
        name = tool.name,
        summary = pluginCatalogSummary(tool, label),
        source = ToolCatalogSource.PLUGIN,
        tool = tool,
    )

    private fun pluginCatalogSummary(tool: Tool, label: String): String {
        val firstLine = tool.description
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
            .trim()
        val body = firstLine.ifEmpty { "Runtime plugin tool." }
        // The registry already stamps "[plugin:<id>]" onto its own descriptions; only the
        // authoring tools (built here, not by the registry) need a label added.
        val prefix = if (body.startsWith("[plugin")) "" else "$label "
        return (prefix + body).take(TOOL_CATALOG_MAX_SUMMARY_CHARS)
    }


    /**
     * A monotonically increasing marker lets a flush tell whether a newer stream chunk arrived
     * while the Room transaction was in progress. Removing only the marker we observed avoids
     * dropping that newer dirty state.
     */
    private val streamingPersistenceSequence = AtomicLong(0L)
    private val pendingStreamingPersistence = ConcurrentHashMap<Uuid, Long>()
    private val lastStreamingPersistAt = ConcurrentHashMap<Uuid, Long>()

    // This starts before the chat coroutine is dispatched, so a user can background the app
    // immediately after pressing Send without racing the foreground-service promotion.
    private val foregroundWorkTracker = ForegroundWorkTracker(
        onFirstAcquire = { ChatGenerationForegroundService.start(context) },
        onLastRelease = { ChatGenerationForegroundService.stop(context) },
    )

    /**
     * P2-08 — a foreground-service claim for work that is not a chat generation.
     *
     * [me.rerere.myagent.subagent.SubAgentEngine] holds one claim for the whole life of a
     * sub-agent run, because a background dispatch can outlive the parent turn and spans gaps —
     * tool execution, a concurrency-slot wait, the parent-notification wait — where none of our
     * generations is in flight, so the service would otherwise stop and the process become
     * reclaimable mid-orchestration.
     *
     * The claim lands on the same [foregroundWorkTracker] the generations use, so the service
     * starts on the first claim and stops on the last: an orchestration ending cannot stop a
     * service a live generation still needs, and a tracker back at zero cannot leave the service
     * running with no active run (the P2-08 red line). The returned callback is idempotent; call
     * it from the `finally` that ends the owning work so a cancelled or failed run releases too.
     */
    fun retainForegroundForActiveRun(): () -> Unit = foregroundWorkTracker.acquire()

    /**
     * Per-conversation notification id / PendingIntent request-code allocator.
     *
     * conversationId.hashCode() (the previous scheme) can collide across different
     * conversationIds, which would let one conversation's live-update notification refresh
     * clobber another's, or let a stale PendingIntent's FLAG_UPDATE_CURRENT silently repoint
     * at the wrong conversation. This registry hands out a distinct, stable sequence number
     * per conversationId instead: stable so repeated calls keep landing on the same
     * notification/PendingIntent (update-in-place, no stacking), collision-free since two
     * different conversationIds can never share a slot.
     */
    private val conversationNotificationSequence = ConcurrentHashMap<Uuid, Int>()
    private val nextConversationNotificationSequence = AtomicInteger(0)

    private fun notificationSequenceFor(conversationId: Uuid): Int =
        conversationNotificationSequence.computeIfAbsent(conversationId) {
            nextConversationNotificationSequence.incrementAndGet()
        }

    /**
     * Hydrate the in-memory session for [conversationId] from disk if it's currently
     * blank. Used by entry points (callback handlers, approval handlers) that may be hit
     * after a process restart with an empty session map — without this they read an
     * empty Conversation, mutate it, and `saveConversation` then OVERWRITES the persisted
     * state with empty content (silent data loss). Idempotent and cheap when the session
     * is already populated.
     */
    suspend fun ensureHydrated(conversationId: Uuid) {
        val session = getOrCreateSession(conversationId)
        if (session.state.value.messageNodes.isEmpty()) {
            val fromDb = conversationRepo.getConversationById(conversationId) ?: return
            if (fromDb.messageNodes.isNotEmpty()) {
                session.state.value = fromDb
            }
        }
    }

    // Conversations we have already told that the selected model can't use tools. Kept so the
    // warning below fires once per conversation instead of on every turn — see its call site.
    private val toolUnavailableWarned = ConcurrentHashMap.newKeySet<Uuid>()

    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
    ) {
        if (error is CancellationException) return
        _errors.update { it + ChatError(title = title, error = error, conversationId = conversationId, solution = solution) }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    /**
     * A one-shot, UI-only note about how the last turn ended (step budget / wall clock / loop
     * guard). Deliberately NOT a [ChatError] (nothing failed) and deliberately NOT a synthetic
     * message: a message would be written into the conversation JSON and replayed to the model on
     * every later turn, turning a client-side fact into permanent context noise.
     */
    data class TurnNotice(
        val id: Uuid = Uuid.random(),
        val conversationId: Uuid,
        val text: String,
    )

    private val _turnNotices = MutableStateFlow<List<TurnNotice>>(emptyList())
    val turnNotices: StateFlow<List<TurnNotice>> = _turnNotices.asStateFlow()

    fun dismissTurnNotice(id: Uuid) {
        _turnNotices.update { list -> list.filter { it.id != id } }
    }

    // 生成完成流
    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    // 前台状态管理
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> _isForeground.value = true
            Lifecycle.Event.ON_STOP -> {
                _isForeground.value = false
                // A user leaving the app does not cancel AppScope generation. Flush the latest
                // in-memory stream state while the process is still alive so returning to the
                // conversation (or an imminent process kill) never falls behind the UI.
                appScope.launch(Dispatchers.IO) {
                    runCatching { flushStreamingPersistence() }
                        .onFailure { Log.w(TAG, "flushStreamingPersistence on stop failed", it) }
                }
            }
            else -> {}
        }
    }

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
    }

    fun cleanup() = runCatching {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        sessions.values.forEach { session -> closeEpisodeForSession(session.id, session) }
        sessions.values.forEach { it.cleanup() }
        sessions.clear()
        sessionMutexes.clear()
        compactionMutexes.clear()
        persistenceMutexes.clear()
        pendingStreamingPersistence.clear()
        lastStreamingPersistAt.clear()
    }.onFailure {
        // Don't let a teardown hiccup escape, but don't swallow it silently either —
        // a failure here can leave the lifecycle observer registered (slow leak).
        Log.w(TAG, "cleanup failed", it)
    }

    // ---- Session 管理 ----

    private fun getOrCreateSession(conversationId: Uuid): ConversationSession {
        return sessions.computeIfAbsent(conversationId) { id ->
            val settings = settingsStore.settingsFlow.value
            ConversationSession(
                id = id,
                initial = Conversation.ofId(
                    id = id,
                    assistantId = settings.getCurrentAssistant().id
                ),
                scope = appScope,
                onIdle = { removeSession(it) },
                onGenerationFinished = { id, cause ->
                    val session = sessions[id]
                    if (cause != null) session?.messageQueue?.pause()
                    if (session?.state?.value?.currentMessages?.any { message ->
                            message.parts.any { it is UIMessagePart.Tool && it.isPending }
                        } == true) {
                        session.messageQueue.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
                    }
                    appScope.launch { dispatchNextQueuedMessage(id) }
                },
            ).also {
                _sessionsVersion.value++
                Log.i(TAG, "createSession: $id (total: ${sessions.size + 1})")
            }
        }
    }

    // ---- 记忆引擎 v1（P1）：L2 切段生命周期 ----

    /** 会话兜底收段 + L4 目录更新（removeSession / cleanup 时调用）。 */
    private fun closeEpisodeForSession(conversationId: Uuid, session: ConversationSession) {
        runCatching {
            val settings = settingsStore.settingsFlow.value
            val conversation = session.state.value
            val assistant = AssistantResolver.forConversation(
                assistants = settings.assistants,
                conversationAssistantId = conversation.assistantId,
                currentAssistantId = settings.assistantId,
            ).assistant
            if (!assistant.enableMemory) return
            val messages = conversation.currentMessages
            val lastUser = messages.lastOrNull { it.role == MessageRole.USER }
            val lastAssistant = messages.lastOrNull { it.role == MessageRole.ASSISTANT }
            appScope.launch(Dispatchers.IO) {
                memoryEngine.writer(assistant).onConversationEnded(
                    scopeId = memoryEngine.scopeIdOf(assistant),
                    conversationId = conversationId.toString(),
                    userText = lastUser?.parts
                        ?.filterIsInstance<UIMessagePart.Text>()?.joinToString("\n") { it.text } ?: "",
                    replyText = lastAssistant?.parts
                        ?.filterIsInstance<UIMessagePart.Text>()?.joinToString("\n") { it.text } ?: "",
                    title = conversation.title,
                    nowMs = System.currentTimeMillis(),
                )
            }
        }.onFailure { Log.w(TAG, "closeEpisodeForSession failed: ${it.message}") }
    }

    private fun removeSession(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (session.isInUse) {
            Log.d(TAG, "removeSession: skipped $conversationId (still in use)")
            return
        }
        if (sessions.remove(conversationId, session)) {
            session.cleanup()
            // 记忆引擎 v1（P1）：会话出内存 = 兜底收段 + L4 目录更新。
            closeEpisodeForSession(conversationId, session)
            // Evict the per-conversation mutex so it doesn't accumulate forever.
            // dropSession() already removes it; removeSession() (idle eviction path)
            // was previously missing this cleanup, causing a slow leak on heavy-use
            // sessions where many conversations cycle in and out of memory.
            sessionMutexes.remove(conversationId)
            compactionMutexes.remove(conversationId)
            if (!pendingStreamingPersistence.containsKey(conversationId)) {
                persistenceMutexes.remove(conversationId)
                lastStreamingPersistAt.remove(conversationId)
            }
            _sessionsVersion.value++
            Log.i(TAG, "removeSession: $conversationId (remaining: ${sessions.size})")
        }
    }

    /**
     * Force-drop the in-memory session for [conversationId] regardless of refcount /
     * generation status. Used by /new in TelegramBotService to make sure a straggler
     * coroutine writing back to the session can't resurrect the conversation after the
     * user reset it. Safe to call when no session exists — no-op.
     */
    fun dropSession(conversationId: Uuid) {
        val session = sessions.remove(conversationId) ?: return
        closeEpisodeForSession(conversationId, session)
        session.cleanup()
        sessionMutexes.remove(conversationId)
        compactionMutexes.remove(conversationId)
        pendingStreamingPersistence.remove(conversationId)
        lastStreamingPersistAt.remove(conversationId)
        persistenceMutexes.remove(conversationId)
        _sessionsVersion.value++
        Log.i(TAG, "dropSession: $conversationId (remaining: ${sessions.size})")
    }

    // ---- 引用管理 ----

    fun addConversationReference(conversationId: Uuid) {
        getOrCreateSession(conversationId).acquire()
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessions[conversationId]?.release()
    }

    private fun launchWithConversationReference(
        conversationId: Uuid,
        block: suspend () -> Unit
    ): Job = appScope.launch {
        addConversationReference(conversationId)
        try {
            block()
        } finally {
            removeConversationReference(conversationId)
        }
    }

    /**
     * Like [launchWithConversationReference], but goes through [auxJobs] so launching this
     * [kind] for [conversationId] again cancels-and-replaces the previous one, and a new main
     * generation can cancel every aux job for that conversation via [AuxJobRegistry.cancelAll].
     */
    private fun launchAuxJob(
        conversationId: Uuid,
        kind: AuxJobKind,
        block: suspend () -> Unit,
    ): Job = auxJobs.launch(appScope, conversationId, kind) {
        addConversationReference(conversationId)
        try {
            block()
        } finally {
            removeConversationReference(conversationId)
        }
    }

    // ---- 对话状态访问 ----

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> {
        return getOrCreateSession(conversationId).state
    }

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> {
        val session = sessions[conversationId] ?: return flowOf(null)
        return session.generationJob
    }

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        return getOrCreateSession(conversationId).processingStatus
    }

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> {
        return _sessionsVersion.flatMapLatest {
            val currentSessions = sessions.values.toList()
            if (currentSessions.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(currentSessions.map { s ->
                    s.generationJob.map { job -> s.id to job }
                }) { pairs ->
                    pairs.filter { it.second != null }.toMap()
                }
            }
        }
    }

    private fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        block: suspend () -> Unit,
    ): Job {
        if (!keepAliveInBackground) return appScope.launch(start = CoroutineStart.LAZY) { block() }

        val releaseForegroundWork = foregroundWorkTracker.acquire()
        return appScope.launch(start = CoroutineStart.LAZY) {
            try {
                awaitForegroundWorkReady()
                block()
            } finally {
                releaseForegroundWork()
            }
        }
    }


    // ---- 初始化对话 ----

    suspend fun initializeConversation(conversationId: Uuid) {
        getOrCreateSession(conversationId) // 确保 session 存在
        val conversation = conversationRepo.getConversationById(conversationId)
        if (conversation != null) {
            updateConversation(conversationId, conversation)
            settingsStore.updateAssistant(conversation.assistantId)
        } else {
            // A send can race this asynchronous initialization for a brand-new conversation.
            // Once the session already contains a user message, never replace it with the
            // assistant preset that was computed from the stale empty snapshot.
            if (getConversationFlow(conversationId).value.messageNodes.isNotEmpty()) return
            // 新建对话, 并添加预设消息
            val currentSettings = settingsStore.settingsFlowRaw.first()
            val assistant = currentSettings.getCurrentAssistant()
            val newConversation = Conversation.ofId(
                id = conversationId,
                assistantId = assistant.id,
                newConversation = true
            ).updateCurrentMessages(assistant.presetMessages)
            updateConversation(conversationId, newConversation)
        }
    }

    // ---- 发送消息 ----

    fun getMessageQueueFlow(conversationId: Uuid): StateFlow<MessageQueueState> =
        getOrCreateSession(conversationId).messageQueue.state

    fun removeQueuedMessage(conversationId: Uuid, messageId: Uuid) {
        sessions[conversationId]?.messageQueue?.remove(messageId)?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessions[conversationId]?.messageQueue?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null
    ) {
        sessions[conversationId]?.messageQueue?.finishEdit(messageId, parts)
            ?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        val candidates = previous.parts.localFileUrls()
        if (candidates.isEmpty()) return
        appScope.launch {
            try {
                // 未打开的会话及未选中的分支也可能引用同一附件。
                val persistedReferences =
                    candidates.filter { conversationRepo.hasFileReference(it) }.toSet()
                // 数据库查询挂起期间队列可能已推进，删除前重新读取内存引用。
                val currentSessions = sessions.values.toList()
                val unusedFiles = unreferencedQueuedAttachmentUrls(
                    previous = previous,
                    conversations = currentSessions.map { it.state.value },
                    pendingMessages = currentSessions.flatMap {
                        it.messageQueue.state.value.messages + listOfNotNull(it.submittingMessage)
                    },
                ) - persistedReferences
                if (unusedFiles.isNotEmpty()) {
                    filesManager.deleteChatFiles(unusedFiles.map { it.toUri() })
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 无法确认引用时保留文件，避免误删。
                Log.w(TAG, "Failed to clean queued attachments", e)
            }
        }
    }

    fun resumeMessageQueue(conversationId: Uuid) {
        sessions[conversationId]?.messageQueue?.resume()
        dispatchNextQueuedMessage(conversationId)
    }

    fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, answer: Boolean = true) {
        if (content.isEmptyInputMessage()) return
        notifyConversationAnswered(conversationId)
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
            if (session.messageQueue.state.value.messages.isEmpty()) session.messageQueue.resume()
            session.messageQueue.enqueue(content, answer)
            dispatchNextQueuedMessage(conversationId)
        }
    }

    /**
     * 这个会话刚被答复：把停在 `awaiting_answer` 的自主运行收尾，并把 cron 的领域表
     * （`scheduled_job_runs`）同步成真实结果。
     *
     * 两条回答路径都必须走这里 —— [sendMessage]（自由回复）和
     * [handleToolApproval] 的 `answer` 分支（应用内提问卡片 / Telegram clarify 的回答）。
     * 只挂在 [sendMessage] 上时，卡片回答根本进不来：ledger 和领域行会永远停在「等你的回答」。
     *
     * 领域同步的理由：[scheduled_job_runs] 是 cron 的权威表。它停在 `awaiting_answer` 时，
     * 运行历史是错的、`runs_so_far` 不前进，而 `max_runs` 是按 `countSuccessful()` 判定的 ——
     * 于是这种任务会一直触发下去，永远到不了上限。
     *
     * 最佳努力、后台执行：ledger 与领域同步都不是用户消息的阻塞条件。
     */
    private fun notifyConversationAnswered(conversationId: Uuid) {
        appScope.launch {
            val closed = runCatching {
                agentRunRepository.resolveAwaitingAnswer(conversationId.toString())
            }.getOrDefault(emptyList())
            if (closed.isEmpty()) return@launch
            runCatching { CronAnswerSync.onConversationAnswered(conversationId, closed) }
                .onFailure { Log.w(TAG, "Answered-run cron sync failed for $conversationId", it) }
        }
    }

    /**
     * 生成中插话：把用户消息并入**当前回合**的下一次模型请求，而不是排到本轮结束之后。
     *
     * 与 [sendMessage] 的区别：生成中 [sendMessage] 会进入 MessageQueue，必须等整个
     * turn 结束才派发；插话由 GenerationLoop 在下一次模型请求前消费，模型能立刻看到
     * 新指令并调整方向。
     *
     * @return true 已暂存，将在下一个安全点并入；false 当前没有进行中的生成（空闲或
     * 正在等待工具审批），调用方应保留草稿并提示用户。
     */
    fun interjectMessage(conversationId: Uuid, content: List<UIMessagePart>): Boolean {
        if (content.isEmptyInputMessage()) return false
        val session = getOrCreateSession(conversationId)
        // 空闲或只剩待审批工具时没有可插话的回合：交给调用方提示，不静默吞掉输入。
        if (!session.isGenerating) return false
        // 同步入队：调用方拿到 true 时消息一定已经在队列里，不会出现
        // “返回成功但异步入队失败、草稿已清空”的窗口。
        val settings = settingsStore.settingsFlow.value
        val conversation = session.state.value
        val assistant = AssistantResolver.forConversation(
            assistants = settings.assistants,
            conversationAssistantId = conversation.assistantId,
            currentAssistantId = settings.assistantId,
        ).assistant
        val parts = try {
            preprocessUserInputParts(content, assistant)
        } catch (e: Exception) {
            // 预处理（正则替换等）失败：返回 false 让调用方保留草稿。
            Log.w(TAG, "interjectMessage preprocess failed", e)
            addError(
                error = e,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_send_message),
            )
            return false
        }
        ConversationSteers.push(
            conversationId = conversationId,
            message = UIMessage(role = MessageRole.USER, parts = parts),
        )
        return true
    }

    /** Enqueue immediately; the result belongs to this item even after edits or later turns. */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val session = getOrCreateSession(conversationId)
        val reply = CompletableDeferred<String?>()
        synchronized(session) {
            check(text.isNotBlank()) { context.getString(R.string.chat_page_voice_empty) }
            check(!session.messageQueue.state.value.paused || session.messageQueue.state.value.messages.isEmpty()) {
                context.getString(R.string.chat_page_voice_resume_queue)
            }
            check(session.state.value.currentMessages.none { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }) { context.getString(R.string.chat_page_voice_tools_before_resume) }
            if (session.messageQueue.state.value.messages.isEmpty()) session.messageQueue.resume()
            session.messageQueue.enqueue(listOf(UIMessagePart.Text(text)), reply = reply)
            dispatchNextQueuedMessage(conversationId)
        }
        return reply
    }

    private fun dispatchNextQueuedMessage(conversationId: Uuid): Job? {
        val session = sessions[conversationId] ?: return null
        synchronized(session) {
            // A pending tool approval is still part of the current turn.
            if (session.getJob() != null || session.state.value.currentMessages.any { message ->
                    message.parts.any { it is UIMessagePart.Tool && it.isPending }
                }) return null
            val next = session.messageQueue.takeNext() ?: return null
            session.submittingMessage = next
            return sendQueuedMessage(session, next)
        }
    }

    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage): Job {
        val conversationId = session.id
        val content = queued.parts
        val answer = queued.answer
        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = answer,
        ) {
            try {
                finishInterruptedPendingTools(conversationId)

                // The chat screen can be recreated before its asynchronous initialization
                // finishes. Load the durable conversation before taking the snapshot used for
                // the new user message, otherwise that message can be appended to an empty
                // in-memory session and visually replace the recovered history.
                ensureHydrated(conversationId)
                val currentConversation = session.state.value
                // Resolve the assistant from the conversation's own assistantId, not the
                // global current-assistant pointer — otherwise switching assistants mid-
                // generation makes one conversation preprocess input with another's config.
                val settings = settingsStore.settingsFlow.first()
                val assistant = AssistantResolver.forConversation(
                    assistants = settings.assistants,
                    conversationAssistantId = currentConversation.assistantId,
                    currentAssistantId = settings.assistantId,
                ).assistant
                val processedContent = preprocessUserInputParts(content, assistant)

                // 记忆引擎 v1（P1）：L2 切段与累积。闲置>2h / 换话题 / 超24回合时收上一段；
                // 文件 IO 小且低频，丢到 IO 线程不阻塞发送。
                if (assistant.enableMemory) {
                    appScope.launch(Dispatchers.IO) {
                        memoryEngine.writer(assistant).onUserTurn(
                            scopeId = memoryEngine.scopeIdOf(assistant),
                            conversationId = conversationId.toString(),
                            userText = processedContent
                                .filterIsInstance<UIMessagePart.Text>()
                                .joinToString("\n") { it.text },
                            title = currentConversation.title,
                            nowMs = System.currentTimeMillis(),
                        )
                    }
                }

                // 添加消息到列表
                val withUser = currentConversation.copy(
                    messageNodes = currentConversation.messageNodes + UIMessage(
                        role = MessageRole.USER,
                        parts = processedContent,
                    ).toMessageNode(),
                )
                saveConversation(conversationId, withUser)
                session.submittingMessage = null

                // Phase 16 — fast-path router. If the assistant has it enabled and the user's
                // message matches a deterministic intent, run the matching tool and inject the
                // result as a synthetic assistant message — skipping the LLM entirely.
                // Conservative: any match failure (tool throws, no result) falls back to the
                // normal LLM path. Headless conversations and non-text messages are skipped.
                val routedHandled = if (answer)
                    tryFastPathRoute(conversationId, processedContent, withUser, assistant)
                else false

                // 开始补全 — only if router didn't handle the turn
                if (answer && !routedHandled) {
                    handleMessageComplete(conversationId)
                }

                queued.reply?.completeWith(runCatching {
                    val messages = session.state.value.currentMessages
                    check(!session.messageQueue.state.value.paused) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check(messages.none { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    val previousIds = currentConversation.currentMessages.map { it.id }.toSet()
                    messages.filter { it.id !in previousIds && it.role == MessageRole.ASSISTANT }
                        .joinToString("\n") { it.toText() }
                })
                // Voice owns playback, including when its observer has already left the page.
                // The ordinary autoplay collector must not read a late voice reply again.
                if (queued.reply == null) _generationDoneFlow.emit(conversationId)
            } catch (e: OutOfMemoryError) {
                // 内存溢出是 Error 不是 Exception，下面的 catch (Exception) 接不住：
                // 不处理的话队列不会暂停、界面也没有任何提示，这条消息就这么丢了。
                queued.reply?.completeExceptionally(e)
                e.printStackTrace()
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
                Logging.log(TAG, "sendQueuedMessage: OutOfMemoryError: ${e.message}")
                Log.e(TAG, "sendQueuedMessage: OutOfMemoryError", e)
            } catch (e: Exception) {
                queued.reply?.completeExceptionally(e)
                e.printStackTrace()
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) queued.reply?.completeExceptionally(cause)
            synchronized(session) {
                if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
            }
        }
        // A fresh main generation makes any in-flight title/suggestion request for this
        // conversation redundant, and letting it keep running alongside the new request just
        // adds a second concurrent connection to the same server (see AuxJobRegistry kdoc).
        auxJobs.cancelAll(conversationId)
        session.setJob(job)
        return job
    }

    /**
     * Phase 16 — fast-path router entry. Returns `true` if the router successfully handled
     * the turn (synthesised an assistant message and stored it) so the caller knows to skip
     * the normal LLM dispatch. Returns `false` to fall through.
     */
    private suspend fun tryFastPathRoute(
        conversationId: Uuid,
        userParts: List<UIMessagePart>,
        afterUserSave: me.rerere.myagent.data.model.Conversation,
        assistant: Assistant,
    ): Boolean {
        // Headless paths (cron / sub-agent / external-automation / workflow) must always go
        // through the LLM — the fast-path is a per-user-turn optimisation, not a system-flow.
        if (me.rerere.myagent.data.ai.tools.HeadlessConversations.isHeadless(conversationId)) return false

        // assistant is resolved from the conversation's own assistantId by the caller — do NOT
        // re-read the global getCurrentAssistant() here or a mid-turn assistant switch makes the
        // router read fastPathRouterEnabled / localTools off the wrong assistant.
        if (!assistant.fastPathRouterEnabled) return false

        val userText = userParts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }.trim()
        if (userText.isBlank()) return false

        val match = me.rerere.myagent.skills.FastPathRouter.route(userText) ?: return false

        // Tool list construction is non-trivial on assistants with many enabled categories
        // (allocates a fresh List<Tool> each call). Defer until AFTER a router match so the
        // common no-match path stays at a single regex scan + an early return.
        // Fast-path is gated on !isHeadless above; pass the caller context so any tools the
        // router fires inherit the right assistant id (workflows / sub-agents / etc).
        me.rerere.myagent.subagent.SubAgentDispatchProfileRules
            .setLiveDispatchProfile(settingsStore.settingsFlow.first().subAgentDispatchProfile)
        val tools = ToolSurfaceResolver.resolve(
            localTools = localTools,
            assistant = assistant,
            context = ToolSurfaceResolver.fastPathContext(assistant, conversationId),
        )
        val tool = tools.firstOrNull { it.name == match.toolName } ?: run {
            android.util.Log.d("FastPathRouter", "matched intent=${match.intent} but tool=${match.toolName} not registered for assistant; falling through")
            return false
        }

        // Defence-in-depth — even though v1's intent set is read-only, run HARDLINE here so
        // that adding a side-effecting intent later (e.g. "set brightness 50%") can't bypass
        // the floor by routing around the LLM-tool-call path that normally enforces it.
        val hardlineReason = me.rerere.myagent.data.ai.tools.HardlineCommandGuard
            .checkTool(match.toolName, match.args.toString())
        if (hardlineReason != null) {
            android.util.Log.w("FastPathRouter", "hardline-blocked intent=${match.intent} tool=${match.toolName}: $hardlineReason; falling through to LLM")
            return false
        }

        val rendered: String = try {
            val out = tool.execute(match.args)
            val rawText = out.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            val parsed = runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(rawText).jsonObject
            }.getOrNull()
            val formatted = if (match.format != null && parsed != null) {
                runCatching { match.format.invoke(parsed) }
                    .onFailure { Log.w("FastPathRouter", "formatter for intent=${match.intent} threw; falling back to raw text", it) }
                    .getOrNull()
            } else null
            // Fall back to raw text if formatter throws or produces nothing.
            formatted?.takeIf { it.isNotBlank() } ?: rawText
        } catch (t: Throwable) {
            android.util.Log.w("FastPathRouter", "tool ${match.toolName} threw, falling back to LLM", t)
            me.rerere.myagent.skills.FastPathRouterLog.record(
                me.rerere.myagent.skills.FastPathRouterLog.Entry(
                    whenMs = System.currentTimeMillis(),
                    intent = match.intent,
                    toolName = match.toolName,
                    userText = userText.take(120),
                    resultPreview = "tool threw: ${t.message?.take(80)}",
                    skippedLlm = false,
                )
            )
            return false
        }

        // Inject synthetic assistant message into the conversation.
        val withAssistant = afterUserSave.copy(
            messageNodes = afterUserSave.messageNodes + UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(rendered)),
            ).toMessageNode(),
        )
        saveConversation(conversationId, withAssistant)
        me.rerere.myagent.skills.FastPathRouterLog.record(
            me.rerere.myagent.skills.FastPathRouterLog.Entry(
                whenMs = System.currentTimeMillis(),
                intent = match.intent,
                toolName = match.toolName,
                userText = userText.take(120),
                resultPreview = rendered.take(200),
                skippedLlm = true,
            )
        )
        return true
    }

    private fun preprocessUserInputParts(
        parts: List<UIMessagePart>,
        assistant: Assistant,
    ): List<UIMessagePart> {
        return parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    part.copy(
                        text = part.text.replaceRegexes(
                            assistant = assistant,
                            scope = AssistantAffectScope.USER,
                            visual = false
                        )
                    )
                }

                else -> part
            }
        }
    }

    // ---- 重新生成消息 ----

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true
    ) = synchronized(getOrCreateSession(conversationId)) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val releaseForegroundWork = foregroundWorkTracker.acquire()
        val job = appScope.launch {
            try {
                awaitForegroundWorkReady()
                previousJob?.join()
                val conversation = session.state.value

                // Locate the message's node up front. indexOf returns -1 when the node is no
                // longer in the conversation (e.g. it was edited or removed between the tap and
                // here). Both branches index off this: the USER branch would subList(0, 0) and
                // silently wipe the conversation, and the regenerate branch builds `0..<-1`,
                // whose endInclusive is -2, which handleMessageComplete turns into
                // subList(0, -1) and crashes ("fromIndex(0) > toIndex(-1)"). Bail on not-found.
                val node = conversation.getMessageNodeByMessage(message)
                val indexAt = conversation.messageNodes.indexOf(node)
                if (indexAt < 0) {
                    Log.w(TAG, "regenerateAtMessage: node for message ${message.id} not in conversation; skipping")
                    return@launch
                }
                if (message.role == MessageRole.USER) {
                    // 如果是用户消息，则截止到当前消息
                    val newConversation = conversation.copy(
                        messageNodes = conversation.messageNodes.subList(0, indexAt + 1)
                    )
                    clearCompactionIfPrefixChanged(
                        conversationId,
                        before = conversation.messageNodes,
                        after = newConversation.messageNodes,
                        reason = "regenerate from user message",
                    )
                    saveConversation(conversationId, newConversation)
                    handleMessageComplete(conversationId)
                } else {
                    if (regenerateAssistantMsg) {
                        clearCompactionIfPrefixChanged(
                            conversationId,
                            before = conversation.messageNodes,
                            after = conversation.messageNodes.take(indexAt),
                            reason = "regenerate assistant message",
                        )
                        handleMessageComplete(conversationId, messageRange = 0..<indexAt)
                    } else {
                        saveConversation(conversationId, conversation)
                    }
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            } finally {
                releaseForegroundWork()
            }
        }

        // Same reasoning as sendQueuedMessage: a regenerate is a fresh main generation, so
        // drop any in-flight title/suggestion request for this conversation instead of
        // racing it against the regenerate.
        auxJobs.cancelAll(conversationId)
        session.setJob(job)
    }

    /**
     * Re-run every turn AFTER the edited message, keeping the edit itself.
     *
     * [regenerateAtMessage] on an ASSISTANT message re-runs that message, which would overwrite
     * the text the user just hand-edited. This keeps the edit and drops only what came after it —
     * the "I corrected the model's earlier answer, now redo the rest" case. Dropping the tail is
     * destructive, so callers must confirm first; nothing here asks on its own.
     */
    fun regenerateAfterMessage(
        conversationId: Uuid,
        messageId: Uuid,
    ) = synchronized(getOrCreateSession(conversationId)) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val releaseForegroundWork = foregroundWorkTracker.acquire()
        val job = appScope.launch {
            try {
                awaitForegroundWorkReady()
                previousJob?.join()
                val conversation = session.state.value

                // Same not-found guard as regenerateAtMessage: a node that vanished between the
                // dialog and here must not turn into subList(0, 0) and wipe the conversation.
                val indexAt = conversation.messageNodes.indexOfFirst { node ->
                    node.messages.any { it.id == messageId }
                }
                if (indexAt < 0) {
                    Log.w(TAG, "regenerateAfterMessage: message $messageId not in conversation; skipping")
                    return@launch
                }

                val keptNodes = conversation.messageNodes.subList(0, indexAt + 1)
                // 末尾那条是用户刚改过的 assistant 回复时，这轮是「接着它往下写」：产出必须是
                // 新的一条 assistant 消息，并且不能用「网络中断了请续写」那句话（见
                // GenerationLoop.AssistantContinuation）。用户消息结尾时仍是普通新一轮。
                val keptNode = keptNodes.last()
                val continuation = continuationAfterEditedMessage(
                    keptNode.messages.getOrNull(keptNode.selectIndex)
                )
                // Everything after the edit is about to be regenerated from a history that no
                // longer contains it, so a compaction that summarised the dropped tail must go.
                clearCompactionIfPrefixChanged(
                    conversationId,
                    before = conversation.messageNodes,
                    after = keptNodes,
                    reason = "regenerate after edited message",
                )
                saveConversation(conversationId, conversation.copy(messageNodes = keptNodes))
                handleMessageComplete(
                    conversationId = conversationId,
                    messageRange = 0..indexAt,
                    continueEditedAssistant = continuation == AssistantContinuation.ContinueEditedAssistant,
                )
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            } finally {
                releaseForegroundWork()
            }
        }

        auxJobs.cancelAll(conversationId)
        session.setJob(job)
    }

    // ---- 处理工具调用审批 ----

    /** Scope of an "approve" decision. Once = this single tool call only. ChatScope =
     *  every future call of the same tool name in this conversation (until /new). There is no
     *  persistent "always" scope any more — the blacklist (Settings → Tool approvals) is where
     *  a tool stops asking for good. */
    enum class ApprovalScope { Once, ChatScope }

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        scope: ApprovalScope = ApprovalScope.Once,
        toolName: String? = null,
        /** Fingerprint of the args the user is approving; null asks this method to look it up. */
        argsFingerprint: String? = null,
    ) {
        val session = getOrCreateSession(conversationId)
        val convMutex = mutexFor(conversationId)

        // 回答 ask_user 卡片等价于「被问到的那一轮已经继续了」：关掉 ledger 的 awaiting_answer，
        // 并把 cron 领域行同步成真实结果。应用内卡片和 Telegram 的回答都走这个方法，不经过
        // sendMessage —— 只挂在 sendMessage 上会让这条主路径永远停在「等你的回答」。
        if (answer != null) notifyConversationAnswered(conversationId)

        // Snapshot the prior generation job BEFORE the appScope.launch below replaces it
        // via setJob. session.setJob runs synchronously after launch returns; the launched
        // body is dispatched and runs LATER (Dispatchers.Main posts to the looper). So
        // calling session.getJob() inside the body would return THIS very job — and
        // cancelAndJoin would self-cancel the resume coroutine: saveConversation's first
        // suspend then throws CancellationException, the tool stays Pending, and the
        // generation never resumes. The YOLO toggle masked this because auto-approval
        // skips the Pending → handleToolApproval path entirely.
        val priorGenerationJob = session.getJob()

        // Commit the "allow for this chat" grant on a NonCancellable scope BEFORE the
        // cancellable mutation block: a rapid second tap would otherwise cancel the first job
        // and silently drop the in-memory grant while the user believes they granted it.
        // The grant is keyed by the approved call's fingerprint, so an unrelated later call
        // of the same tool does not inherit it. When the in-memory session has not been
        // hydrated yet (post-restart resume), fall back to the name-level grant — the same
        // semantics this code had before fingerprints existed.
        if (approved && toolName != null && scope == ApprovalScope.ChatScope) {
            val fingerprint = argsFingerprint ?: runCatching {
                findToolCallPart(session.state.value, toolCallId)
                    ?.let { part ->
                        me.rerere.myagent.data.ai.tools.ToolApprovalScope
                            .fingerprint(part.toolName, part.inputAsJson())
                    }
            }.getOrNull().orEmpty()
            appScope.launch(NonCancellable) {
                runCatching {
                    me.rerere.myagent.data.ai.tools
                        .ToolApprovalAllowList.grantForChat(conversationId, toolName, fingerprint)
                }.onFailure { Log.w(TAG, "approval grant write failed", it) }
            }
        }

        val releaseForegroundWork = foregroundWorkTracker.acquire()
        val job = appScope.launch {
            try {
                awaitForegroundWorkReady()
                convMutex.withLock {
                    // Hydrate from disk if the in-memory session is empty (post-restart
                    // path). Without this, the snapshot read below sees an empty
                    // Conversation and the saveConversation downstream OVERWRITES the
                    // persisted Pending tool with empty content — silent data loss.
                    ensureHydrated(conversationId)

                    afterPreviousGeneration(priorGenerationJob) {
                        val conversation = session.state.value
                        // Ignore double taps and stale approvals for completed or inactive tools.
                        if (conversation.currentMessages.none { message ->
                                message.getTools().any { it.toolCallId == toolCallId && it.isPending }
                            }) return@afterPreviousGeneration
                        val newApprovalState = when {
                            answer != null -> ToolApprovalState.Answered(answer)
                            approved -> ToolApprovalState.Approved
                            else -> ToolApprovalState.Denied(reason)
                        }

                        // Update the tool approval state on the SPECIFIC tool that was
                        // approved (already confirmed Pending above).
                        val updatedNodes = conversation.messageNodes.map { node ->
                            node.copy(
                                messages = node.messages.map { msg ->
                                    msg.copy(
                                        parts = msg.parts.map { part ->
                                            if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) {
                                                part.copy(approvalState = newApprovalState)
                                            } else part
                                        }
                                    )
                                }
                            )
                        }
                        val updatedConversation = conversation.copy(messageNodes = updatedNodes)
                        saveConversation(conversationId, updatedConversation)
                    }
                }
                // Outside the mutex: kick off the resume generation if no tools remain pending.
                // (handleMessageComplete is a long-running flow collect; holding the mutex
                // through generation would block every subsequent state mutation for the turn.)
                val pendingNow = session.state.value.messageNodes.any { node ->
                    node.currentMessage.parts.any { part ->
                        part is UIMessagePart.Tool && part.isPending
                    }
                }
                if (!pendingNow) {
                    handleMessageComplete(conversationId)
                }
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
            } finally {
                releaseForegroundWork()
            }
        }

        session.setJob(job, cancelPrevious = false)
    }

    /** Outcome of [rerunTool]. [Failure.message] is a short, non-localized diagnostic
     *  meant to be interpolated into a localized wrapper string in the UI, matching
     *  DirectModeActionRunner.StepResult.Failed's error strings. */
    sealed class RerunToolResult {
        data object Success : RerunToolResult()
        data class Failure(val message: String) : RerunToolResult()
    }

    /**
     * Re-executes the already-executed [UIMessagePart.Tool] identified by [toolCallId] in
     * [conversationId] and replaces its output in place. Modeled on the two existing
     * outside-the-generation-loop precedents: tryFastPathRoute's tool lookup + execute
     * above, and DirectModeActionRunner's guard + 60s timeout wrapping.
     *
     * Refuses while a generation job is active for the conversation so this can't race the
     * normal loop's own read-modify-write of the same message (same class of race
     * handleToolApproval's priorGenerationJob comment documents).
     *
     * Runs on [appScope] rather than the caller's coroutine - like sendMessage,
     * handleToolApproval, and regenerateAtMessage - so the up-to-60s tool.execute() and the
     * persist step below survive the caller (the sheet's button scope) being cancelled by a
     * dismiss/navigate-away instead of losing the result silently.
     */
    suspend fun rerunTool(conversationId: Uuid, toolCallId: String): RerunToolResult =
        appScope.async { rerunToolInternal(conversationId, toolCallId) }.await()

    private suspend fun rerunToolInternal(conversationId: Uuid, toolCallId: String): RerunToolResult {
        val session = getOrCreateSession(conversationId)
        if (session.isGenerating) {
            return RerunToolResult.Failure("a generation is already running for this conversation")
        }
        // Pin the session for the rest of this function. handleToolApproval keeps its
        // session alive across its own async work by setting the generation job
        // (isGenerating implies isInUse); rerunTool must NOT do that - setting a job would
        // flip `loading`/`isGenerating` for the whole conversation just because a tool is
        // being re-run, hiding regenerate buttons and other rerun buttons for no reason.
        // acquire()/release() pins the same way addConversationReference does (refCount),
        // without touching isGenerating. Without this, the 5s idle-eviction timer
        // (ConversationSession.IDLE_TIMEOUT_MS) can remove the session out from under the
        // up-to-60s tool.execute() below the moment the user navigates away (that drops
        // ChatVM's reference), and the write-back at the end would silently land in a
        // freshly-recreated blank session instead. The fallback below still covers the
        // remaining edge case where the session is gone anyway (e.g. dropSession(), which
        // explicitly ignores refcount).
        session.acquire()
        try {
            // Only the fast lookup/validation below runs under the mutex - matching the
            // class doc's "persist boundaries only" contract. tool.execute() (up to 60s)
            // below runs UNLOCKED so a concurrent handleToolApproval/stopGeneration on this
            // conversation doesn't block on this rerun.
            val (toolPart, tool) = mutexFor(conversationId).withLock {
                // Re-resolve the session under the lock instead of trusting `session`
                // pinned above: dropSession() (e.g. /new) removes it from the map
                // regardless of refcount, so a racing caller could have dropped it and
                // had a fresh session recreated for the same conversationId while we
                // waited for this lock. Checking/reading through the stale object would
                // miss a generation that started on the replacement session.
                val liveSession = getOrCreateSession(conversationId)
                if (liveSession.isGenerating) {
                    return RerunToolResult.Failure("a generation is already running for this conversation")
                }

                ensureHydrated(conversationId)
                val conversation = liveSession.state.value
                val toolPart = findToolCallPart(conversation, toolCallId)
                    ?: return RerunToolResult.Failure("tool call not found")
                if (!toolPart.isExecuted) {
                    return RerunToolResult.Failure("tool has not completed its first run yet")
                }

                val hardlineReason = me.rerere.myagent.data.ai.tools.HardlineCommandGuard
                    .checkTool(toolPart.toolName, toolPart.input)
                if (hardlineReason != null) {
                    return RerunToolResult.Failure("blocked: $hardlineReason")
                }

                val settings = settingsStore.settingsFlow.first()
                val assistant = AssistantResolver.forConversation(settings, conversation.assistantId).assistant
                val model = resolveGenerationModel(settings, conversation)
                    ?: return RerunToolResult.Failure("no chat model selected")

                val tools = buildToolsForRerun(assistant, conversationId, conversation, model, settings)
                val tool = tools.firstOrNull { it.name == toolPart.toolName }
                    ?: return RerunToolResult.Failure("tool '${toolPart.toolName}' is not available")

                toolPart to tool
            }

            val startedAt = System.currentTimeMillis()
            val output = try {
                withTimeoutOrNull(60_000L) { tool.execute(toolPart.inputAsJson()) }
                    ?: return RerunToolResult.Failure("timed out after 60s")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "rerunTool: tool=${toolPart.toolName} threw", t)
                return RerunToolResult.Failure("${t::class.simpleName}: ${t.message.orEmpty()}".take(500))
            }

            // Apply against the LATEST state, not the pre-execute snapshot captured above -
            // sendMessage/handleToolApproval etc. can mutate the conversation during the
            // up-to-60s tool.execute() call. updateConversationState's atomic
            // StateFlow.update re-applies replaceToolCallPart against whatever is current
            // at write time, so a concurrent write in the meantime isn't silently reverted
            // the way overwriting with this function's stale `conversation` snapshot would.
            var applied = false
            val toolReplacer: (UIMessagePart.Tool) -> UIMessagePart.Tool = {
                applied = true
                it.copy(output = output, executionStartedAt = startedAt)
            }
            val sessionStillTracked = mutexFor(conversationId).withLock {
                if (!sessions.containsKey(conversationId)) return@withLock false
                updateConversationState(conversationId) { current ->
                    replaceToolCallPart(current, toolCallId, toolReplacer)
                }
                true
            }
            if (sessionStillTracked) {
                if (!applied) {
                    return RerunToolResult.Failure("tool call not found")
                }
                // Re-resolve the session rather than reading through `session` pinned at
                // the top of this function: updateConversationState() above applied the
                // update to whatever session is CURRENTLY in the map, which can be a
                // different object than `session` if dropSession() replaced it
                // mid-execute. Saving the old object's state here would silently revert
                // the update just made.
                saveConversation(conversationId, getOrCreateSession(conversationId).state.value)
            } else {
                // The session is gone despite the pin above (e.g. an explicit
                // dropSession() elsewhere ignores refcount). updateConversationState
                // would silently recreate a blank one and drop this result into it, so
                // instead apply straight to the repository-loaded conversation and
                // persist it there - mirrors renameConversation's sync-memory-then-persist
                // rule - so a completed re-run is never discarded.
                val stored = conversationRepo.getConversationById(conversationId)
                    ?: return RerunToolResult.Failure("conversation no longer exists")
                val updated = replaceToolCallPart(stored, toolCallId, toolReplacer)
                if (!applied) {
                    return RerunToolResult.Failure("tool call not found")
                }
                saveConversation(conversationId, updated)
            }
            return RerunToolResult.Success
        } finally {
            session.release()
        }
    }

    /**
     * Builds the tool list available to [assistant] in [conversationId]/[conversation] for
     * [rerunTool], outside the generation loop. Mirrors the components handleMessageComplete's
     * inline tool assembly uses (local tools, workspace tools, skill tools, namespaced MCP
     * tools) rather than duplicating that list literal. Unlike that inline assembly, an
     * MCP server with an invalid name is simply skipped here (no addError/abort - a rerun
     * targeting such a tool just reports "not available" like any other missing tool, since
     * this path never sends tool schemas to a model).
     */
    private suspend fun buildToolsForRerun(
        assistant: Assistant,
        conversationId: Uuid,
        conversation: Conversation,
        model: Model,
        settings: Settings,
    ): List<Tool> = buildList {
        // P2-04 — a sub-agent run may carry its OWN tool surface ([SubAgentSurface]). For every
        // other conversation this is the `assistant` argument itself, so the list built below is
        // exactly what it was before.
        val surfaceAssistant = me.rerere.myagent.subagent.SubAgentSurface
            .assistantFor(conversationId) ?: assistant
        if (surfaceAssistant.enableWebSearch) {
            addAll(createSearchTools(settings))
        }
        // T-04 / (4) + T-09 / (8) - the rebuild path (regenerate) must offer the SAME tool
        // surface as the first pass, otherwise the subagent_dispatch definition would
        // silently lose its `include_recent_turns` / `tools` parameters on a re-run.
        me.rerere.myagent.subagent.SubAgentDispatchProfileRules
            .setLiveDispatchProfile(settingsStore.settingsFlow.first().subAgentDispatchProfile)
        addAll(
            ToolSurfaceResolver.resolve(
                localTools = localTools,
                assistant = surfaceAssistant,
                context = ToolSurfaceResolver.chatContext(
                    assistant = surfaceAssistant,
                    conversationId = conversationId,
                    model = model,
                    isHeadless = me.rerere.myagent.data.ai.tools.HeadlessConversations.isHeadless(conversationId),
                    appPlaybook = coldMemoryPlaybookReader(surfaceAssistant),
                ),
            )
        )
        addAll(createWorkspaceToolsIfReady(surfaceAssistant.workspaceId?.toString(), conversation.workspaceCwd))
        // T-06 / (7) - cold memory (Markdown knowledge base). Same on both build paths so a
        // regenerate sees the surface the first pass had. Off unless enabled AND configured.
        addAll(createColdMemoryToolsIfConfigured(surfaceAssistant))
        // 记忆引擎 v1（P2）：四层记忆检索三工具（与 ChatToolFactory.createTools 同一 surface）。
        memoryEngine.setEmbeddingConfig(settings.embeddingModelFile, settings.embeddingEnabled)
        addAll(memoryEngine.toolsFor(surfaceAssistant, noteSkillPromoter))
        // Plugin tools are real capabilities, and a re-run must be able to re-execute one even
        // when the original turn was catalogued. This list is only searched by name (it never
        // reaches a model), so shipping them here costs nothing; the freeze below still narrows
        // a sub-agent to its allow-list.
        addAll(pluginToolSurface(surfaceAssistant).all)
        // Progressive skill surface: every skill is callable, no enable set. The assistant's
        // tags only decide which categories are pinned into the per-turn index.
        addAll(
            createSkillTools(
                allSkills = skillManager.listSkills(),
                skillManager = skillManager,
                preferredCategories = assistantPreferredSkillCategories(
                    surfaceAssistant,
                    settings.assistantTags,
                ),
                skillWriter = { name, path, content -> skillManager.writeSkillFile(name, path, content) },
                categoryWriter = { name, category -> skillManager.setSkillCategory(name, category) },
            )
        )
        // P2-04 — an inherited child (surfaceAssistant === assistant) keeps the global
        // current-assistant MCP resolution it has always used; only an explicitly surfaced child
        // resolves MCP against its own assistant.
        val mcpTools = if (surfaceAssistant === assistant) {
            mcpManager.getAllAvailableTools()
        } else {
            mcpManager.getAllAvailableTools(surfaceAssistant)
        }
        mcpTools.forEach { (serverId, serverName, mcpTool) ->
            val mcpToolName = me.rerere.myagent.data.ai.mcp.buildMcpToolName(serverId, serverName, mcpTool.name)
            add(
                Tool(
                    name = mcpToolName,
                    description = mcpTool.description ?: "",
                    parameters = { mcpTool.inputSchema },
                    // mcp__* is on the non-waivable approval floor; see buildMcpTool above.
                    needsApproval = { true },
                    execute = { mcpManager.callTool(serverId, mcpTool.name, it.jsonObject) },
                )
            )
        }
        // T-09 / (8) - a sub-agent conversation sees its frozen, headless-safe surface; every
        // other conversation gets this exact list back by reference (apply is an identity when
        // the conversation was never frozen).
    }.let { me.rerere.myagent.subagent.SubAgentSurface.apply(conversationId, it) }

    // ---- 处理消息补全 ----

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null,
        allowContextRetry: Boolean = true,
        // Model routing: when non-null, use this model instead of the
        // conversation/assistant/settings default. Set during a routed
        // fallback after the original model failed.
        overrideModelId: Uuid? = null,
        // Model routing: the set of model ids already tried (original +
        // previously-routed). Prevents infinite routing loops.
        routeAttempts: Set<Uuid> = emptySet(),
        // Model routing: when true, append a synthetic user instruction so the
        // (routed) model continues from the partial assistant text left by the
        // failed generation, instead of starting over.
        continuationFromPartial: Boolean = false,
        // 用户手改了上一条 assistant 回复、要求「重算后续」：请求要接着这条已定稿的回复往下写，
        // 产出的内容必须是**新** assistant 消息（新节点）。与 continuationFromPartial 分开，
        // 因为两者对模型的说法和落点都不同（见 GenerationLoop.AssistantContinuation）。
        continueEditedAssistant: Boolean = false,
    ) {
        // A generation is one "turn" for read_window_tree's snapshot: within it a re-read can be
        // answered with "unchanged" or a delta, but a diff never spans two turns — so a model
        // coming back to a screen (possibly after a compaction) always gets the whole tree.
        me.rerere.myagent.data.ai.tools.local.TreeSnapshotCache.clear()
        val settings = settingsStore.settingsFlow.first()
        // Resolve the assistant from this conversation's own assistantId — the global
        // current-assistant pointer can have moved if the user switched assistants while
        // this generation was queued (multi-assistant crosstalk). Everything downstream
        // (model, memories, tools, sender name) keys off this resolved assistant.
        val initialConversation = getConversationFlow(conversationId).value
        // 同桌/群聊：生成开始前的消息 id 快照。只有不在其中的 assistant 消息才是这一轮新写的，
        // finally 里的作者标记只认这些（见 markTurnAuthor）。
        val messageIdsBeforeTurn = initialConversation.messageIdsSnapshot()
        // 同桌/群聊：先按「@指定 → 轮转」选出本轮发言者，再回落原来的会话助手。
        // participantIds 为空时 participants 只有一个元素，speakerFor 直接返回它，行为不变。
        val groupMembers = GroupChatCoordinator.participants(initialConversation, settings.assistants)
        val assistant = GroupChatCoordinator.speakerFor(
            conversation = initialConversation,
            assistants = settings.assistants,
            prompt = initialConversation.currentMessages
                .lastOrNull { it.role == MessageRole.USER }
                ?.toText(),
        ) ?: AssistantResolver.forConversation(
            assistants = settings.assistants,
            conversationAssistantId = initialConversation.assistantId,
            currentAssistantId = settings.assistantId,
        ).assistant
        // 同桌说明按轮计算，不进任何全局 registry（Telegram 的自定义 addendum 仍归它自己）。
        val groupAddendum = GroupChatCoordinator.addendum(assistant, groupMembers)
        val model = resolveGenerationModel(settings, initialConversation, overrideModelId, assistant.id)
            ?: throw IllegalStateException(
                "No chat model selected. Pick one in Settings → Default models, or send /model in Telegram."
            )
        // Defence against an upstream-Settings bug where disabling all providers can leave
        // the assistant's chatModelId pointing at a model whose provider has enabled=false:
        // the model lookup walks every provider regardless of state, so without this gate
        // inference fires (and bills) against the "disabled" provider's API key. Surface
        // the disabled state clearly instead of silently spending tokens.
        val resolvedProvider = model.findProvider(settings.providers)
        if (resolvedProvider == null) {
            throw IllegalStateException(
                "Selected model '${model.displayName.ifBlank { model.modelId }}' has no matching provider. " +
                    "Pick a different model in Settings or with /model."
            )
        }
        if (!resolvedProvider.enabled) {
            throw IllegalStateException(
                "Provider '${resolvedProvider.name}' is disabled — refusing to send. " +
                    "Re-enable it in Settings → Providers, or pick a different model with /model."
            )
        }

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }
        val useExternalWebSearch = shouldUseExternalWebSearch(assistant, model)

        // Set by GenerationChunk.TurnEnded when the tool loop stopped on a budget (steps / wall
        // clock / loop guard). Surfaced after the turn as a dismissible notice, never as a
        // message and never as a ChatError.
        var turnExitReason: GenerationExitReason? = null

        val generationResult = runCatching {
            // reset suggestions
            updateConversation(conversationId, initialConversation.copy(chatSuggestions = emptyList()))

            // Tools the assistant has enabled that this model will never see. The gate lives in
            // the provider (the `tools` array is only emitted for a model marked as supporting
            // them), so the request goes out with no tools at all and the model has to improvise —
            // which is how you end up with raw tool-call markup in the chat bubble and nothing
            // pointing at the model setting three screens away. The old condition only looked at
            // MCP servers and external web search, so an assistant whose tools are all on-device
            // got no warning at all.
            //
            // Deliberately once per conversation: Assistant.localTools defaults to time_info, so
            // nearly every assistant has something to advertise, and an unguarded warning would
            // fire on every single turn.
            if (!model.abilities.contains(ModelAbility.TOOL)) {
                val advertisesTools = useExternalWebSearch ||
                    mcpManager.getAllAvailableTools().isNotEmpty() ||
                    assistant.localTools.isNotEmpty()
                if (advertisesTools && toolUnavailableWarned.add(conversationId)) {
                    addError(
                        IllegalStateException(context.getString(R.string.tools_warning)),
                        conversationId,
                        title = context.getString(R.string.error_title_tool_unavailable)
                    )
                }
            }

            // check invalid messages
            checkInvalidMessages(conversationId)
            val conversation = getConversationFlow(conversationId).value

            try {
                chatToolFactory.validateMcpServerNames()
            } catch (error: InvalidMcpServerNamesException) {
                sessions[conversationId]?.messageQueue?.pause()
                addError(
                    error = IllegalStateException(
                        context.getString(
                            R.string.error_mcp_invalid_server_name,
                            error.names.joinToString(", "),
                        )
                    ),
                    conversationId = conversationId,
                )
                return
            }

            // start generating
            val session = getOrCreateSession(conversationId)
            var compactedMessageView = if (messageRange == null) {
                prepareMessagesForGeneration(
                    conversation = conversation,
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    processingStatus = session.processingStatus,
                )
            } else {
                // Regenerating an assistant message: request the compacted view clipped to this
                // range so the request matches what a normal turn would have sent, instead of
                // the full raw history (RC1). loadCompactedMessageView resolves and, if stale,
                // clears the stored compaction exactly as the normal path does - reused here
                // rather than duplicated.
                ContextCompactionView.buildForRange(
                    conversation = conversation,
                    compaction = loadCompactedMessageView(conversation).compaction,
                    endExclusive = messageRange.endInclusive + 1,
                )
            }
            val messagesForGeneration = if (messageRange != null) {
                compactedMessageView?.messages
                    ?: conversation.currentMessages.subList(
                        messageRange.start,
                        messageRange.endInclusive + 1,
                    )
            } else {
                compactedMessageView!!.messages
            }
            // 记忆引擎 v1（P4）：任务边界静默折叠判定。仅当最后一条消息是新任务、
            // 上一答复已收尾、折叠前上下文够大时，把边界前消息折成三层摘要随请求注入。
            // 折叠是 request-only：不落盘、不写 compaction 条目、界面完全不动。
            val contextDigest = if (assistant.enableMemory && messageRange == null) {
                runCatching {
                    val msgs = messagesForGeneration
                    val lastMsg = msgs.lastOrNull()
                    val newText = lastMsg?.parts
                        ?.filterIsInstance<UIMessagePart.Text>()
                        ?.joinToString("\n") { it.text } ?: ""
                    // 续跑轮数：自最后一次「新任务提示词」以来的连续短回复数（含当前这条）。
                    // 超过 CONTINUATION_FOLD_MAX_ROUNDS 后，折叠不再要求新任务提示词——
                    // 见 TaskBoundary 里那段说明（79 轮跑团从不折叠的实测）。
                    val continuationRounds = msgs.asReversed()
                        .asSequence()
                        .filter { it.role == MessageRole.USER && !it.isSynthetic }
                        .map { u ->
                            u.parts.filterIsInstance<UIMessagePart.Text>()
                                .joinToString("\n") { it.text }
                        }
                        .takeWhile { !TaskBoundary.looksLikeNewTask(it) }
                        .count()
                    val foldEligible = TaskBoundary.looksLikeNewTask(newText) ||
                        continuationRounds >= TaskBoundary.CONTINUATION_FOLD_MAX_ROUNDS
                    if (lastMsg?.role == MessageRole.USER && foldEligible) {
                        val priorUsers = msgs.mapNotNull { m ->
                            if (m.role == MessageRole.USER && !m.isSynthetic) {
                                m.parts.filterIsInstance<UIMessagePart.Text>()
                                    .joinToString("\n") { it.text }.takeIf { it.isNotBlank() }
                            } else null
                        }
                        val lastReply = msgs.lastOrNull { it.role == MessageRole.ASSISTANT }
                            ?.parts?.filterIsInstance<UIMessagePart.Text>()
                            ?.joinToString("\n") { it.text } ?: ""
                        val estimate = ContextBudgetPlanner.plan(
                            messages = msgs,
                            contextLength = model.contextLength ?: 16_000,
                            thresholdPercent = 100,
                        ).estimatedInputTokens
                        val fold = TaskBoundary.shouldFold(
                            priorUserPrompts = priorUsers,
                            lastReply = lastReply,
                            newTaskPrompt = newText,
                            priorTokensEstimate = estimate,
                            continuationRounds = continuationRounds,
                        )
                        if (fold.shouldFold) {
                            // 折叠范围：除最后一条新任务消息外的全部
                            Log.i(TAG, "task boundary fold: ${fold.reason}, digest injected (request-only)")
                            TaskBoundary.buildDigest(
                                priorUserPrompts = priorUsers,
                                lastReply = lastReply,
                                conversationId = conversationId.toString(),
                            )
                        } else ""
                    } else ""
                }.getOrElse { "" }
            } else ""
            // 2026-11-07: 工具面重建器。generateText 每步调用一次，让 tool_open 的激活
            // 在同一条消息内立即生效（旧行为要等下一条用户消息，因为工具面只在
            // handleMessageComplete 构建一次）。每步重算会多花一点 CPU，换来的是
            // 「激活即可用」，不再需要一轮对话的空转。
            // One pass produces both halves of the turn's tools: the model-facing surface and
            // the host-tool pool (`ctx.tool(...)`). They differ only by plugin tools, and that
            // difference is the constraint that keeps plugin→plugin recursion impossible.
            val buildToolSurface: suspend () -> ToolSurfaceComposer.Surface = {
                // Synchronise the live dispatch profile before tool resolution so
                // subagent_dispatch is registered when the profile != NEVER.
                // generateText was the missing third call site (fast-path and
                // buildToolsForRerun already do this).
                me.rerere.myagent.subagent.SubAgentDispatchProfileRules
                    .setLiveDispatchProfile(settings.subAgentDispatchProfile)
                // P2-04 — the child's own tool surface when this conversation is a sub-agent run
                // that has one; otherwise this is the resolved assistant itself.
                val surfaceAssistant = me.rerere.myagent.subagent.SubAgentSurface
                    .assistantFor(conversationId) ?: assistant
                // A narrowed sub-agent's allow-list. When the turn is catalogued those names
                // usually live inside the catalog, so buildCatalogSurface activates them.
                val frozenRequested = me.rerere.myagent.subagent.SubAgentSurface
                    .frozenFor(conversationId)?.requested
                // Plugin tools are part of this assembly (they used to be appended by
                // GenerationLoop, which made them invisible to tool_search). They must stay out
                // of the host-tool pool — that is why the built-in list is carried separately —
                // and their real count belongs in the AUTO threshold, or a 20-tool local surface
                // plus a dozen plugin schemas would stay "direct" while 32 schemas ship per turn.
                val pluginSurface = pluginToolSurface(surfaceAssistant)
                // The caller context tells context-aware tools (subagent_dispatch recursion
                // guard, workflow_create authoring-id) who is calling. isHeadless is read from
                // HeadlessConversations — true iff this is a cron / sub-agent / workflow /
                // external-automation flow.
                //
                // 2026-11-07: 提到变量，catalog 条目构建也要用同一个真实 context（见 localCatalogEntries）。
                val surfaceContext = ToolSurfaceResolver.chatContext(
                    assistant = surfaceAssistant,
                    conversationId = conversationId,
                    model = model,
                    isHeadless = me.rerere.myagent.data.ai.tools.HeadlessConversations
                        .isHeadless(conversationId),
                    appPlaybook = coldMemoryPlaybookReader(surfaceAssistant),
                )
                // P2-04 — an inherited child (surfaceAssistant === assistant) keeps the global
                // current-assistant MCP resolution; an explicitly surfaced child resolves MCP
                // against its own assistant.
                //
                // Resolved BEFORE the local surface because the AUTO threshold counts both
                // sources: a small local surface plus fifty MCP tools still needs the catalogue.
                val allMcpTools = run {
                    val raw = if (surfaceAssistant === assistant) {
                        mcpManager.getAllAvailableTools()
                    } else {
                        mcpManager.getAllAvailableTools(surfaceAssistant)
                    }
                    // Upstream name validation: a server name that isn't pure English+digits
                    // would produce an invalid `mcp__<name>__tool` surface, so surface it as an
                    // error rather than emit a tool the model can't address.
                    // 2026-11-07: 原实现在 buildList 的 inline lambda 里用 `return` 中止整条消息；
                    // 提取成 suspend lambda 后不允许非局部返回，改为跳过 MCP 工具继续构建本地工具
                    // ——一个 MCP 配置错误不该让整个对话失败。
                    val invalidNames = raw
                        .map { it.second }
                        .distinct()
                        .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
                    if (invalidNames.isNotEmpty()) {
                        addError(
                            error = IllegalStateException(
                                context.getString(
                                    R.string.error_mcp_invalid_server_name,
                                    invalidNames.joinToString(", ")
                                )
                            ),
                            conversationId = conversationId,
                        )
                        emptyList()
                    } else {
                        raw
                    }
                }
                // Tool surface decision (direct vs catalogue) lives in
                // ToolSurfaceResolver.resolveSmart; only the always-direct groups keep a schema,
                // and the rest are folded into the catalog further down alongside the MCP and
                // plugin entries, so every source shares one search/open surface instead of
                // three different mental models.
                //
                // The count is the REAL per-request schema cost: local + MCP + every plugin tool
                // (runtime and authoring). Counting only the local half under-reported exactly
                // the installations that need a catalog.
                val localSurface = ToolSurfaceResolver.resolveSmart(
                    localTools = localTools,
                    assistant = surfaceAssistant,
                    context = surfaceContext,
                    extraToolCount = allMcpTools.size + pluginSurface.all.size,
                )
                // Filled by the catalogue branch below; null on a direct surface.
                var catalogSurface: CatalogSurface? = null
                val builtinTools: List<Tool> = buildList {
                    if (useExternalWebSearch) {
                        addAll(createSearchTools(settings))
                    }
                    addAll(localSurface.tools)
                    addAll(createWorkspaceToolsIfReady(surfaceAssistant.workspaceId?.toString(), conversation.workspaceCwd))
                    // T-06 / (7) - cold memory, mirroring the regenerate path above.
                    addAll(createColdMemoryToolsIfConfigured(surfaceAssistant))
                    // 记忆引擎 v1（P2）：四层记忆检索三工具（regenerate 路径同一 surface）。
                    memoryEngine.setEmbeddingConfig(settings.embeddingModelFile, settings.embeddingEnabled)
        addAll(memoryEngine.toolsFor(surfaceAssistant, noteSkillPromoter))
                    // Progressive skill surface — same assembly as the rebuild path above.
                    addAll(
                        createSkillTools(
                            allSkills = skillManager.listSkills(),
                            skillManager = skillManager,
                            preferredCategories = assistantPreferredSkillCategories(
                                surfaceAssistant,
                                settings.assistantTags,
                            ),
                            skillWriter = { name, path, content ->
                                skillManager.writeSkillFile(name, path, content)
                            },
                            categoryWriter = { name, category ->
                                skillManager.setSkillCategory(name, category)
                            },
                        )
                    )
                    if (surfaceAssistant.enableCompactContextTool) {
                        // T-02 / ② - model-initiated compaction. Reuses the manual compress
                        // pipeline end-to-end (see compactConversationFromTool) instead of
                        // re-implementing summarisation. Default OFF: when the flag is unset
                        // the tool list is byte-for-byte what it was before this change.
                        addAll(
                            buildCompactionTools(
                                onCompact = { instructions ->
                                    compactConversationFromTool(
                                        conversationId = conversationId,
                                        conversation = getConversationFlow(conversationId).value,
                                        settings = settings,
                                        model = model,
                                        instructions = instructions,
                                    )
                                },
                            )
                        )
                    }
                    if (localSurface.useCatalog) {
                        // T-03 / (1) - progressive tool exposure. One catalog covers all three
                        // sources (local groups, MCP, plugin), so the model has a single
                        // discovery surface and one activation set to reason about.
                        val built = buildCatalogSurface(
                            cataloguedGroups = localSurface.cataloguedGroups,
                            mcpTools = allMcpTools,
                            pluginTools = pluginSurface.runtime,
                            pluginAdminTools = pluginSurface.admin,
                            requiredNames = frozenRequested,
                            invocationContext = surfaceContext,
                            assistant = surfaceAssistant,
                            conversationId = conversationId,
                        )
                        catalogSurface = built
                        addAll(built.tools)
                    } else {
                        allMcpTools.forEach { (serverId, serverName, tool) ->
                            add(buildMcpTool(serverId, serverName, tool))
                        }
                    }
                }
                // Plugin tools join BEFORE the freeze filter, so a narrowed sub-agent obeys its
                // allow-list exactly like any built-in tool. A catalogued turn contributed only
                // the ACTIVE plugin schemas above, and the host pool must lose exactly those —
                // that is the whole contract, owned by ToolSurfaceComposer.
                ToolSurfaceComposer.compose(
                    builtinTools = builtinTools,
                    pluginRuntime = pluginSurface.runtime,
                    pluginAdmin = pluginSurface.admin,
                    useCatalog = localSurface.useCatalog,
                    cataloguedPluginNames = catalogSurface?.pluginNames ?: emptySet(),
                    freeze = { me.rerere.myagent.subagent.SubAgentSurface.apply(conversationId, it) },
                )
            }

            // Assembled once up front so the host-tool pool the loop installs for
            // `ctx.tool(...)` matches the first request's built-in surface exactly; every later
            // step rebuilds the model surface through refreshTools.
            val initialToolSurface = buildToolSurface()

            generationLoop.generateText(
                settings = settings,
                model = model,
                processingStatus = session.processingStatus,
                // Per-conversation tool-step cap: a sub-agent run registers its `max_trips`
                // here for exactly its own lifetime (see ConversationToolStepLimits); every
                // other conversation falls through to the global default, read live so a
                // settings change applies to the next turn.
                maxSteps = me.rerere.myagent.data.ai.limits.ConversationToolStepLimits
                    .get(conversation.id)
                    ?: me.rerere.myagent.data.ai.limits.ToolRuntimeLimits.maxToolSteps,
                // Read once per call so the surface that wrote the addendum (Telegram bot,
                // anything else) gets its runtime context into the system prompt without
                // having to plumb a parameter all the way through sendMessage. Returns null
                // for in-app conversations that didn't register one.
                systemAddendum = listOfNotNull(
                    me.rerere.myagent.data.ai.tools.ConversationSystemAddendum.get(conversationId),
                    groupAddendum,
                ).joinToString("\n\n").ifBlank { null },
                isToolAutoApproved = { toolName, toolArgs ->
                    // The decision itself is pure — see ToolApprovalPolicy (unit-tested). Here
                    // we only supply the async inputs: the persisted blacklist + mode (one
                    // DataStore read), whether this conversation is headless, and any in-memory
                    // "allow for this chat" grant. The mode decides the posture: Auto approves
                    // everything but the named floor (relayed mcp__* tools are waived in Auto);
                    // Semi consults the blacklist; Manual asks on every call. The HARDLINE
                    // command floor still blocks rm -rf / et al because GenerationLoop checks
                    // it before this.
                    val snapshot = toolApprovalPreferences.snapshot()
                    // A per-chat grant is bound to the exact call (tool + canonical args), so
                    // approving one write paints only that write, not every later use of the
                    // same tool in this conversation.
                    val callFingerprint = me.rerere.myagent.data.ai.tools.ToolApprovalScope
                        .fingerprint(toolName, toolArgs)
                    me.rerere.myagent.data.ai.tools.ToolApprovalPolicy.shouldAutoApprove(
                        toolName = toolName,
                        blacklist = snapshot.blacklist,
                        mode = snapshot.mode,
                        headless = me.rerere.myagent.data.ai.tools.HeadlessConversations
                            .shouldAutoApprove(conversationId),
                        allowedForChat = me.rerere.myagent.data.ai.tools.ToolApprovalAllowList
                            .isAllowedForChat(conversationId, toolName, callFingerprint),
                    )
                },
                recoveryNoteDelivery = agentRunRepository.recoveryNoteDelivery(),
                onAfterToolExecution = { generatedMessages ->
                    if (messageRange != null || !settings.enableAutoCompaction) {
                        null
                    } else {
                        val actualPromptTokens = generatedMessages.lastOrNull()?.usage
                            ?.promptTokens
                            ?.takeIf { it > 0 }
                        // The provider reports usage before tool execution. Estimate only the
                        // execution result appended afterwards so the threshold reflects the
                        // next request without turning automatic compaction into a preflight
                        // estimate of an otherwise unverified conversation.
                        val nextRequestTokens = ContextBudgetPlanner
                            .estimateInputTokens(generatedMessages)
                        val triggerTokens = automaticCompactionTriggerTokens(settings, model)
                        if (actualPromptTokens == null ||
                            triggerTokens == null ||
                            nextRequestTokens < triggerTokens
                        ) {
                            null
                        } else {
                            Log.i(
                                TAG,
                                "Actual prompt usage reached compaction threshold after tool execution: " +
                                    "$actualPromptTokens reported, $nextRequestTokens including tool results " +
                                    ">= $triggerTokens",
                            )
                            val compacted = prepareMessagesForGeneration(
                                conversation = getConversationFlow(conversationId).value,
                                settings = settings,
                                assistant = assistant,
                                model = model,
                                processingStatus = session.processingStatus,
                                force = true,
                            )
                            compacted.newlyCreatedAutoCompaction?.let { compaction ->
                                generatedMessages.lastOrNull()
                                    ?.takeIf { it.role == MessageRole.ASSISTANT }
                                    ?.let { sourceMessage ->
                                        attachAutomaticCompactionPresentation(
                                            conversationId = conversationId,
                                            messageId = sourceMessage.id,
                                            compaction = compaction,
                                        )
                                    }
                            }
                            compactedMessageView = compacted
                            compacted.messages
                        }
                    }
                },
                onBeforeModelRequest = {
                    awaitForegroundWorkReady()
                },
                // 插话：生成期间由 ChatInput 直接投递到 ConversationSteers。
                // hasPendingSteer 在每收到一个 chunk 时检查，用于提前结束当前 step；
                // drainSteerMessages 只在真正要发起下一次模型请求前调用（见 GenerationLoop），
                // 避免在工具恢复路径上把待执行的工具挤掉。
                hasPendingSteer = { ConversationSteers.pendingCount(conversationId) > 0 },
                drainSteerMessages = { ConversationSteers.drain(conversationId) },
                messages = messagesForGeneration,
                assistant = assistant,
                conversationId = conversationId,
                conversationSystemPrompt = conversation.customSystemPrompt,
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                workspaceCwd = conversation.workspaceCwd,
                memoryPrompt = if (assistant.enableMemory) {
                    // 混合模式：L1 摘要 + 最近 3 条行为（更早的行为交给 behavior_recall 工具）。
                    buildString {
                        append(memoryEngine.injectL1Prompt(assistant))
                        val recent = memoryEngine.injectBehaviorsPrompt(assistant)
                        if (recent.isNotBlank()) {
                            if (isNotEmpty()) appendLine()
                            append(recent)
                        }
                    }
                } else "",
                inputTransformers = buildList {
                    addAll(inputTransformers)
                    add(templateTransformer)
                    add(workspaceReminderTransformer)
                    // 跑团状态快照：只在助手开启 trpgStateInjection 且 trpg 插件写过状态时注入；
                    // 位置在预算提醒之前 —— 预算是最后一道闸门，必须看到最终请求的形状。
                    add(TrpgStateReminderTransformer(context.filesDir.resolve("plugins")))
                    // 放在最后: 估算的是已注入模板 / workspace 引导之后的最终请求上下文
                    add(ContextBudgetReminderTransformer)
                },
                outputTransformers = outputTransformers,
                tools = initialToolSurface.tools,
                hostTools = initialToolSurface.hostTools,
                refreshTools = { buildToolSurface().tools },
                continuation = when {
                    continueEditedAssistant -> AssistantContinuation.ContinueEditedAssistant
                    continuationFromPartial -> AssistantContinuation.ResumeInterrupted
                    else -> AssistantContinuation.None
                },
            ).onCompletion { completionCause ->
                // 本轮结束时仍有未消费的插话（通常是最后一个 chunk 之后才到）：
                // 正常结束就转成普通排队消息，onGenerationFinished 会自动派发，不丢输入；
                // 被取消（用户停止 / 任务被替换）则丢弃，与 stopGeneration 的语义一致。
                if (completionCause == null) {
                    ConversationSteers.drain(conversationId).forEach { leftover ->
                        getOrCreateSession(conversationId).messageQueue.enqueue(leftover.parts)
                    }
                } else {
                    ConversationSteers.clear(conversationId)
                }
                // 取消 Live Update 通知
                cancelLiveUpdateNotification(conversationId)

                // 可能被取消了，或者意外结束，兜底更新
                val updatedConversation = getConversationFlow(conversationId).value.copy(
                    messageNodes = getConversationFlow(conversationId).value.messageNodes.map { node ->
                        node.copy(messages = node.messages.map { it.finishReasoning() })
                    },
                    updateAt = Instant.now()
                )
                updateConversation(conversationId, updatedConversation)
                // The stream may end because it is waiting for approval, because the user
                // stopped it, or because transport failed. All three cases must leave the latest
                // partial assistant message and tool calls on disk.
                markStreamingPersistence(conversationId)
                // onCompletion also runs for cancellation. Keep this final write alive after a
                // user presses Stop so a cancelled job cannot discard its last partial chunk.
                withContext(NonCancellable) {
                    persistStreamingStateNow(conversationId, updateSearchIndex = true)
                }

                // A Pending tool is an intentional pause, not a completed response. Surface the
                // approval request when the UI is backgrounded so the foreground-service chip
                // disappearing is not mistaken for the turn finishing. Transport failures and
                // cancellation are reported by their existing error paths and must not emit a
                // misleading completion notification here.
                if (
                    completionCause == null &&
                    !isForeground.value &&
                    settings.displaySetting.enableNotificationOnMessageGeneration
                ) {
                    val pendingTool = updatedConversation.currentMessages
                        .asReversed()
                        .asSequence()
                        .flatMap { it.parts.asReversed().asSequence() }
                        .filterIsInstance<UIMessagePart.Tool>()
                        .firstOrNull { it.isPending }
                    if (pendingTool != null) {
                        sendToolApprovalRequiredNotification(
                            conversationId = conversationId,
                            senderName = senderName,
                            pendingTool = pendingTool,
                        )
                    } else {
                        sendGenerationDoneNotification(conversationId, senderName)
                    }
                }
            }.collect { chunk ->
                when (chunk) {
                    is GenerationChunk.TurnEnded -> {
                        turnExitReason = chunk.reason
                    }

                    is GenerationChunk.Messages -> {
                        val currentConversation = getConversationFlow(conversationId).value
                        val updatedConversation = if (compactedMessageView?.compaction != null) {
                            ContextCompactionView.mergeGeneratedMessages(
                                conversation = currentConversation,
                                view = compactedMessageView,
                                generatedMessages = chunk.messages,
                            )
                        } else {
                            currentConversation.updateCurrentMessages(chunk.messages)
                        }
                        updateConversation(conversationId, updatedConversation, checkFiles = false)
                        markStreamingPersistence(conversationId)
                        persistStreamingStateIfDue(conversationId)

                        // Persist immediately when a tool transitions to "execution
                        // started but no output yet" — this writes the executionStartedAt
                        // breadcrumb to disk so a process kill mid-execute leaves a clear
                        // signal for the next replay (see GenerationLoop.kt's replay
                        // safety pass: Approved + executionStartedAt + empty → Denied
                        // interrupted_unknown_outcome). Without this, the marker stays in
                        // memory only and replay can't distinguish "freshly approved,
                        // never tried" from "interrupted mid-execute" → silent re-run.
                        val needsImmediatePersist = chunk.messages.lastOrNull()?.parts?.any { p ->
                            p is UIMessagePart.Tool &&
                                p.executionStartedAt != null &&
                                p.output.isEmpty() &&
                                p.approvalState is ToolApprovalState.Approved
                        } ?: false
                        if (needsImmediatePersist) {
                            persistStreamingStateNow(conversationId)
                        }

                        // 如果应用不在前台，发送 Live Update 通知
                        if (!isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration && settings.displaySetting.enableLiveUpdateNotification) {
                            sendLiveUpdateNotification(conversationId, chunk.messages, senderName)
                        }
                    }
                }
            }
        }

        val generationFailure = generationResult.exceptionOrNull()
        // A budget stop is not a failure (nothing threw), but it must not stay silent either:
        // the model never got to say "I'm not done". Published as a dismissible, UI-only notice
        // keyed to this conversation — no message, no error card, no request-context pollution.
        if (generationFailure == null) {
            turnExitReason?.let { reason ->
                val text = when (reason) {
                    GenerationExitReason.STEP_BUDGET_EXHAUSTED -> context.getString(
                        R.string.chat_turn_step_budget_exhausted,
                        me.rerere.myagent.data.ai.limits.ToolRuntimeLimits.maxToolSteps,
                    )
                    GenerationExitReason.WALL_CLOCK_EXHAUSTED ->
                        context.getString(R.string.chat_turn_wall_clock_exhausted)
                    GenerationExitReason.LOOP_GUARD_TRIPPED ->
                        context.getString(R.string.chat_turn_loop_guard_tripped)
                }
                // One notice per conversation: a turn that keeps hitting its budget must not
                // stack banners the user has to dismiss one by one.
                _turnNotices.update { list ->
                    list.filterNot { it.conversationId == conversationId } +
                        TurnNotice(conversationId = conversationId, text = text)
                }
            }
        }
        // Screen-automation experience memory: whatever the agent just did to an app is written
        // to that app's cold-memory playbook here, by the host — the model never has to remember
        // to do it. Best-effort and no-op unless cold memory is configured.
        flushAutomationPlaybook(assistant)
        val lastMessage = getConversationFlow(conversationId).value.currentMessages.lastOrNull()
        // A tool round normally ends with an ASSISTANT message containing executed
        // tool calls. That message is still a valid point for a context-limit retry:
        // compact the conversation and retry after the tool results have been stored.
        val canRetryAfterContextLimit =
            lastMessage?.role != MessageRole.ASSISTANT ||
                lastMessage.getTools().any { it.isExecuted }
        if (
            allowContextRetry &&
            messageRange == null &&
            settings.enableAutoCompaction &&
            generationFailure != null &&
            generationFailure.isContextLimitError() &&
            canRetryAfterContextLimit
        ) {
            // Some providers omit context_length metadata or reject requests because their
            // system/tool schema overhead is larger than the local estimate. Force one
            // compaction pass and retry the same user turn once before surfacing the provider
            // error. The partial-output guard above prevents duplicating an already-streamed
            // assistant response.
            val session = getOrCreateSession(conversationId)
            val forcedView = runCatching {
                prepareMessagesForGeneration(
                    conversation = getConversationFlow(conversationId).value,
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    processingStatus = session.processingStatus,
                    force = true,
                    compactEntireContext = true,
                )
            }.onFailure {
                Log.w(TAG, "Context-limit retry compaction failed", it)
            }.getOrNull()
            if (forcedView?.compaction != null) {
                forcedView.newlyCreatedAutoCompaction?.let { compaction ->
                    getConversationFlow(conversationId).value.currentMessages
                        .lastOrNull { it.role == MessageRole.ASSISTANT }
                        ?.let { sourceMessage ->
                            attachAutomaticCompactionPresentation(
                                conversationId = conversationId,
                                messageId = sourceMessage.id,
                                compaction = compaction,
                            )
                        }
                }
                handleMessageComplete(
                    conversationId = conversationId,
                    messageRange = null,
                    allowContextRetry = false,
                )
                return
            }
        }

        // Retry status is transient. Clear it before surfacing the final result so a failed
        // stream does not leave the conversation stuck on “retrying” after the error card appears.
        getOrCreateSession(conversationId).processingStatus.value = null

        // Model routing: if the generation failed (not a cancellation, and
        // context-limit retry already had its chance above), try to route to
        // the next usable model in the user's favourites list. The original
        // model enters a 5-minute cooldown; it is silently restored on the
        // next user turn because routing only overrides this single attempt.
        if (
            messageRange == null &&
            generationFailure != null &&
            generationFailure !is CancellationException
        ) {
            val routeExclude = routeAttempts + model.id
            val routedModel = modelRouter.nextRouteCandidate(
                favorites = settings.favoriteModels,
                findModel = { id -> settings.findModelById(id) },
                isUsable = { m -> m.findProvider(settings.providers)?.enabled == true },
                exclude = routeExclude,
            )
            if (routedModel != null) {
                modelRouter.putCooldown(model.id)
                Log.i(
                    TAG,
                    "handleMessageComplete: routing from '${model.displayName}' to " +
                        "'${routedModel.displayName}' (tried ${routeExclude.size} model(s))",
                )
                // If the failed generation left a partial assistant reply, ask
                // the new model to continue from it instead of starting over.
                val lastMsg = getConversationFlow(conversationId).value.currentMessages.lastOrNull()
                val needsContinuation = lastMsg != null &&
                    lastMsg.role == MessageRole.ASSISTANT &&
                    lastMsg.parts.none { it is UIMessagePart.ToolCall } &&
                    lastMsg.parts.any { it is UIMessagePart.Text && it.text.isNotBlank() }
                getOrCreateSession(conversationId).processingStatus.value =
                    context.getString(
                        R.string.chat_page_model_routing,
                        routedModel.displayName.ifBlank { routedModel.modelId },
                    )
                handleMessageComplete(
                    conversationId = conversationId,
                    messageRange = null,
                    allowContextRetry = false,
                    overrideModelId = routedModel.id,
                    routeAttempts = routeExclude,
                    continuationFromPartial = needsContinuation,
                )
                return
            }
        }

        try {
            generationResult.onFailure {
                if (it is CancellationException) throw it
                sessions[conversationId]?.messageQueue?.pause()

                // 取消 Live Update 通知
                cancelLiveUpdateNotification(conversationId)

                // Persist the in-memory snapshot so the Auto/Pending → Denied transitions
                // GenerationLoop did inside its try/catch (the "generation_failed" recovery
                // path) survive a process restart. Without this, the failure path only
                // updates memory and the persisted DB row keeps the stale Pending state
                // forever — replay would re-run the loop against unrecoverable shape.
                runCatching {
                    // A failed turn is always "stalled" (see isStalledTurn) - surface the continue
                    // chip via the same chatSuggestions field generateSuggestion writes, so
                    // ChatSuggestionsRow shows it even when enableSuggestion is off.
                    val final = getConversationFlow(conversationId).value.copy(
                        chatSuggestions = listOf(context.getString(R.string.chat_suggestion_continue))
                    )
                    saveConversation(conversationId, final)
                }.onFailure { saveErr ->
                    Log.w(TAG, "handleMessageComplete: failure-path save failed", saveErr)
                }

                it.printStackTrace()
                addError(it, conversationId, title = context.getString(R.string.error_title_generation))
                Logging.log(TAG, "handleMessageComplete: $it")
                Logging.log(TAG, it.stackTraceToString())
            }.onSuccess {
                val finalConversation = getConversationFlow(conversationId).value

                if (isStalledTurn(succeeded = true, lastMessage = finalConversation.currentMessages.lastOrNull())) {
                    // A stalled success (reasoning/tool-only turn) needs a way forward, not topic
                    // suggestions - set the continue chip directly and skip generateSuggestion.
                    saveConversation(
                        conversationId,
                        finalConversation.copy(
                            chatSuggestions = listOf(context.getString(R.string.chat_suggestion_continue))
                        )
                    )
                } else {
                    saveConversation(conversationId, finalConversation)
                    launchAuxJob(conversationId, AuxJobKind.SUGGESTION) {
                        generateSuggestion(conversationId, finalConversation)
                    }
                }

                launchAuxJob(conversationId, AuxJobKind.TITLE) {
                    generateTitle(conversationId, finalConversation)
                }
            }
        } finally {
            // 同桌/群聊：作者标记必须**最后**落库，而且只能标本轮真正写出来的消息。
            // 放在 finally 里是因为被取消（用户按停止）同样要走这条：走上面的成功/失败保存
            // 会漏掉它，重启后最后一条 assistant 消息没有作者，轮转就会退回第一位/重复同一人。
            // NonCancellable 是必需的：取消已经把协程置为 cancelled，Room 写入会立刻抛
            // CancellationException，那样这条标记永远进不了库。
            if (groupMembers.size > 1) {
                withContext(NonCancellable) {
                    runCatching {
                        persistTurnAuthorStamp(conversationId, assistant.id, messageIdsBeforeTurn)
                    }.onFailure { Log.w(TAG, "Group chat: author stamp failed", it) }
                }
            }
        }
    }

    /**
     * 同桌/群聊：把本轮产出的 assistant 消息记到 [authorId] 名下并立即落库（见
     * [markTurnAuthor]）。持久化是这次修复的重点：作者只存在内存里时，取消/进程死亡会把
     * 轮转顺序丢掉，下一位发言者就会算错。
     */
    private suspend fun persistTurnAuthorStamp(
        conversationId: Uuid,
        authorId: Uuid,
        messageIdsBefore: Set<Uuid>,
    ) {
        val stamped = getConversationFlow(conversationId).value.markTurnAuthor(authorId, messageIdsBefore)
        // saveConversation takes the per-conversation persistence mutex, so this write is
        // ordered after any in-flight streaming snapshot instead of racing it, and it syncs the
        // in-memory state so the UI shows the author immediately.
        saveConversation(conversationId, stamped)
    }

    private suspend fun createWorkspaceToolsIfReady(workspaceId: String?, cwd: String? = null): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        return createWorkspaceTools(workspaceId, workspaceRepository, cwd)
    }

    /**
     * T-06 / (7) - cold memory (Markdown knowledge base). Built only when the assistant turned
     * the feature on AND bound a workspace AND picked a directory inside it; otherwise this
     * returns an empty list and the tool surface is byte-for-byte what it was before T-06.
     *
     * The directory is read through WorkspaceRepository, NOT through the workspace shell tools:
     * cold memory is plain file IO, so it keeps working even when the workspace rootfs was
     * never installed (the `workspace_*` family deliberately requires a READY rootfs).
     */
    private suspend fun createColdMemoryToolsIfConfigured(assistant: Assistant): List<Tool> {
        if (!assistant.coldMemoryEnabled) return emptyList()
        val workspaceId = assistant.workspaceId?.toString() ?: return emptyList()
        val dir = ColdMemoryRules.normalizeDir(assistant.coldMemoryDir) ?: return emptyList()
        if (workspaceRepository.getById(workspaceId) == null) return emptyList()

        fun childPath(name: String): String = if (dir.isEmpty()) name else "$dir/$name"

        suspend fun readFile(path: String): String? = try {
            workspaceRepository.readText(workspaceId, path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "coldMemory: cannot read '$path': ${e.message}")
            null
        }

        return buildColdMemoryTools(
            dirLabel = if (dir.isEmpty()) {
                ColdMemoryRules.WORKSPACE_PREFIX
            } else {
                "${ColdMemoryRules.WORKSPACE_PREFIX}/$dir"
            },
            listDocs = {
                try {
                    workspaceRepository.listFiles(workspaceId, WorkspaceStorageArea.FILES, dir)
                        .filter { !it.isDirectory }
                        .map { ColdMemoryDoc(it.name, it.sizeBytes) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The directory may not exist yet (cold memory is usable the moment a path
                    // is picked; the first write creates it). Report an empty knowledge base
                    // rather than failing the whole memory_index call.
                    Log.d(TAG, "coldMemory: cannot list '$dir': ${e.message}")
                    emptyList()
                }
            },
            readDoc = { name -> readFile(childPath(name)) },
            writeDoc = { name, content, append ->
                val path = childPath(name)
                val text = if (append) {
                    readFile(path).orEmpty() + content
                } else {
                    content
                }
                workspaceRepository.writeText(workspaceId, path, text, overwrite = true)
                ColdMemoryWriteResult(
                    fileName = name,
                    mode = if (append) "append" else "overwrite",
                    totalChars = text.length,
                )
            },
        )
    }

    /**
     * Screen-automation experience memory — the READ half of the per-app playbook.
     *
     * Returns a reader for one app's cold-memory playbook document (`app-<package>.md`), or `null`
     * when cold memory is off / unconfigured, in which case the screen tools add nothing. It
     * resolves the directory exactly like [createColdMemoryToolsIfConfigured], so a playbook is
     * always read from the same place the agent's `memory_write` persists it.
     */
    private suspend fun coldMemoryPlaybookReader(assistant: Assistant): (suspend (String) -> String?)? {
        if (!assistant.coldMemoryEnabled) return null
        val workspaceId = assistant.workspaceId?.toString() ?: return null
        val dir = ColdMemoryRules.normalizeDir(assistant.coldMemoryDir) ?: return null
        if (workspaceRepository.getById(workspaceId) == null) return null

        fun childPath(name: String): String = if (dir.isEmpty()) name else "$dir/$name"

        return { fileName ->
            try {
                workspaceRepository.readText(workspaceId, childPath(fileName))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A missing (or unreadable) playbook is simply "no note yet".
                Log.d(TAG, "appPlaybook: cannot read '$fileName': ${e.message}")
                null
            }
        }
    }

    /**
     * Screen-automation experience memory — the WRITE half, and the **host** does it.
     *
     * The screen tools fed [AutomationRecorder] with what actually happened this turn (how the
     * app was entered, which selectors resolved, which missed). Here that is merged into the
     * app's cold-memory playbook, so recall works even on a model running without deep thinking
     * that never remembers to write anything itself. The observations live in a delimited block
     * ([AppPlaybookFile]), so prose the agent adds through `memory_write` is preserved untouched.
     *
     * Best-effort: failures are logged and swallowed, and it is a no-op unless cold memory is
     * configured. Observation state is drained first, so a retried turn cannot double-write.
     */
    private suspend fun flushAutomationPlaybook(assistant: Assistant) {
        val snapshots = AutomationRecorder.drain()
        if (snapshots.isEmpty()) return
        if (!assistant.coldMemoryEnabled) return
        val workspaceId = assistant.workspaceId?.toString() ?: return
        val dir = ColdMemoryRules.normalizeDir(assistant.coldMemoryDir) ?: return
        if (workspaceRepository.getById(workspaceId) == null) return

        for (snapshot in snapshots) {
            val fileName = AppPlaybookRules.fileNameFor(snapshot.packageName) ?: continue
            val path = if (dir.isEmpty()) fileName else "$dir/$fileName"
            runCatching {
                val existing = runCatching { workspaceRepository.readText(workspaceId, path) }
                    .getOrNull()
                    .orEmpty()
                val (prose, oldLines) = AppPlaybookFile.split(existing)
                workspaceRepository.writeText(
                    workspaceId,
                    path,
                    AppPlaybookFile.render(prose, AppPlaybookFile.mergeLines(oldLines, snapshot.lines)),
                    overwrite = true,
                )
            }.onFailure { e ->
                Log.d(TAG, "flushAutomationPlaybook($fileName) failed: ${e.message}")
            }
        }
    }

    // ---- 检查无效消息 ----

    private suspend fun checkInvalidMessages(conversationId: Uuid) {
        val conversation = getConversationFlow(conversationId).value
        var messagesNodes = conversation.messageNodes

        // Close unresolved Auto/Pending tools left by a killed process, but keep the assistant
        // message itself. Removing the whole node here made the recovered tool call disappear as
        // soon as the user sent a follow-up message, and the next request then appeared to have
        // no trace of the interrupted turn. Approved/Denied/Answered tools remain resumable and
        // are handled by GenerationLoop's normal replay path.
        messagesNodes = messagesNodes.map { node ->
            val currentMessage = node.currentMessage
            val hasUnresumableTool = currentMessage.getTools().any {
                !it.isExecuted && !it.approvalState.canResumeToolExecution()
            }
            if (!hasUnresumableTool) {
                node
            } else {
                val repairedMessage = currentMessage.finishPendingTools(::cancelToolByRecovery)
                node.copy(
                    messages = node.messages.map { message ->
                        if (message.id == currentMessage.id) repairedMessage else message
                    }
                )
            }
        }

        // 更新index
        messagesNodes = messagesNodes.map { node ->
            if (node.messages.isNotEmpty() && node.selectIndex !in node.messages.indices) {
                node.copy(selectIndex = 0)
            } else {
                node
            }
        }

        // 移除无效消息
        messagesNodes = messagesNodes.filter { it.messages.isNotEmpty() }

        if (messagesNodes != conversation.messageNodes) {
            clearCompactionIfPrefixChanged(
                conversationId,
                before = conversation.messageNodes,
                after = messagesNodes,
                reason = "invalid message repair",
            )
            // Persist the repair before the model request starts. If the process is killed again
            // during the continuation, the historical tool call remains visible and replayable.
            saveConversation(conversationId, conversation.copy(messageNodes = messagesNodes))
        }
    }

    private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}"""
                )
            )
        )
    }

    private fun cancelToolByRecovery(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    """{"status":"interrupted","error":"The previous generation ended before this tool completed. No tool execution was resumed automatically."}"""
                )
            ),
            approvalState = ToolApprovalState.Denied(
                "Previous generation interrupted before tool execution completed"
            )
        )
    }

    private suspend fun finishInterruptedPendingTools(conversationId: Uuid) {
        val currentConversation = getConversationFlow(conversationId).value
        val lastNode = currentConversation.messageNodes.lastOrNull() ?: return
        val lastMessage = lastNode.currentMessage
        val updatedMessage = lastMessage.finishPendingTools(::cancelToolByUser)
        if (updatedMessage == lastMessage) {
            return
        }

        // The newest user send can interrupt only the latest generation. Keep every older
        // node byte-for-byte intact so historical pending/failed tool records are not
        // rewritten as if the user cancelled them now.
        val updatedConversation = currentConversation.copy(
            messageNodes = currentConversation.messageNodes.dropLast(1) + lastNode.copy(
                messages = lastNode.messages.map { message ->
                    if (message.id == lastMessage.id) updatedMessage else message
                }
            )
        )
        saveConversation(conversationId, updatedConversation)
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return@withContext

        val fallback = titleFallbackFrom(conversation.currentMessages)

        suspend fun applyTitle(title: String?) {
            if (title.isNullOrBlank()) return
            // 生成完，conversation可能不是最新了，因此需要重新获取
            conversationRepo.getConversationById(conversation.id)?.let {
                if (shouldWriteTitle(force, it.title)) {
                    saveConversation(conversationId, it.copy(title = title))
                }
            }
        }

        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val model = settings.findModelById(settings.fastModelId)
                ?: run { applyTitle(fallback); return@runCatching }
            val provider = model.findProvider(settings.providers)
                ?: run { applyTitle(fallback); return@runCatching }
            // Same defence as handleLlmTurn: don't burn tokens on a disabled provider.
            if (!provider.enabled) {
                applyTitle(fallback)
                return@runCatching
            }

            val providerHandler = providerManager.getProviderByType(provider)
            val result = withContext(UsageCallContext(purpose = UsagePurpose.TITLE, conversationId = conversation.id.toString())) { providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText(maxLength = 500) })
                    ),
                ),
                params = backgroundTextGenerationParams(model, conversationId, settings.fastModelReasoningLevel),
            ) }

            applyTitle(result.message.toText().trim().ifBlank { fallback })
        }.onFailure {
            // Title generation is auxiliary — a failure here doesn't block the chat
            // and surfaces visibly as a blank conversation title in the list. Don't
            // push it onto the user-facing error stream: when the title model 429s,
            // the next message sees title.isBlank()==true, tries again, 429s again,
            // and the user gets a popup per message until they switch models. Match
            // the generateSuggestion pattern (log only) to keep the surface quiet.
            Log.w(TAG, "generateTitle failed", it)
            runCatching { applyTitle(fallback) }
                .onFailure { e -> Log.w(TAG, "generateTitle fallback apply failed", e) }
        }
    }

    // ---- 生成建议 ----

    suspend fun generateSuggestion(
        conversationId: Uuid,
        conversation: Conversation,
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            if (!settings.enableSuggestion) return@runCatching
            val model = settings.findModelById(settings.fastModelId)
                ?: return@runCatching
            val provider = model.findProvider(settings.providers) ?: return@runCatching
            // Same defence as handleLlmTurn: don't burn tokens on a disabled provider.
            if (!provider.enabled) return@runCatching

            sessions[conversationId]?.let { session ->
                updateConversation(
                    conversationId,
                    session.state.value.copy(chatSuggestions = emptyList())
                )
            }

            val providerHandler = providerManager.getProviderByType(provider)
            val result = withContext(UsageCallContext(purpose = UsagePurpose.SUGGESTION, conversationId = conversationId.toString())) { providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        settings.suggestionPrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(8).joinToString("\n\n") { it.summaryAsText(maxLength = 500) }),
                    )
                ),
                params = backgroundTextGenerationParams(model, conversationId, settings.fastModelReasoningLevel),
            ) }
            val suggestions =
                result.message.toText().split("\n").map { it.trim() }
                    .filter { it.isNotBlank() }

            val latestConversation = conversationRepo.getConversationById(conversationId)
                ?: sessions[conversationId]?.state?.value
                ?: conversation
            saveConversation(
                conversationId,
                latestConversation.copy(
                    chatSuggestions = suggestions.take(
                        10
                    )
                )
            )
        }.onFailure {
            // Suggestion generation is auxiliary — log only, don't push onto the
            // user-facing error stream (mirrors the generateTitle failure handling).
            Log.w(TAG, "generateSuggestion failed", it)
        }
    }

    // ---- 压缩对话历史 ----

    private suspend fun prepareMessagesForGeneration(
        conversation: Conversation,
        settings: Settings,
        assistant: Assistant,
        model: Model,
        processingStatus: MutableStateFlow<String?>,
        force: Boolean = false,
        compactEntireContext: Boolean = false,
    ): CompactedMessageView {
        var view = loadCompactedMessageView(conversation)
        if (!settings.enableAutoCompaction) {
            return if (view.compaction?.isAuto == true) {
                ContextCompactionView.build(conversation, null)
            } else {
                view
            }
        }

        // Automatic compaction is deliberately driven by provider-reported usage after a
        // tool result, or by an actual context-limit error. Do not estimate the history here
        // and compact before the model has had a chance to execute its tools.
        if (!force) return view

        Log.i(
            TAG,
            "Auto compaction starting for ${conversation.id}: " +
                "provider usage reached the configured threshold or context limit, " +
                "modelContext=${model.contextLength}",
        )
        processingStatus.value = context.getString(R.string.chat_page_compressing)
        try {
            var newlyCreatedAutoCompaction: ConversationCompaction? = null
            val compaction = compactionMutexFor(conversation.id).withLock {
                val latestConversation = getConversationFlow(conversation.id).value
                view = loadCompactedMessageView(latestConversation)
                // A previous compaction may already cover every raw message. This can
                // happen when the provider reports another boundary before a new message
                // is appended. There is no further source material to summarize, so keep
                // the existing summary and continue with the compacted request view.
                if (
                    view.compaction != null &&
                    view.rawTailStartIndex >= latestConversation.messageNodes.size
                ) {
                    Log.i(TAG, "Auto compaction skipped: no new raw messages after existing summary")
                    view.compaction
                } else {
                    val targetTokens = settings.getContextCompactionTargetTokens(
                        compactionContextLength(settings, model),
                    )
                    val triggerTokens = automaticCompactionTriggerTokens(settings, model)
                    // Choose the tail boundary so the post-compaction request already lands
                    // comfortably below the trigger, instead of accepting a tail that sits right
                    // at it and re-summarizing on the next turn (see COMPACTION_TAIL_BUDGET_PERCENT).
                    val maxTailTokens = triggerTokens?.let {
                        (it * COMPACTION_TAIL_BUDGET_PERCENT / 100 - targetTokens)
                            .coerceAtLeast(MIN_AUTOMATIC_TAIL_BUDGET_TOKENS)
                    }
                    val firstCompaction = recordAutoCompactionIfCreated(
                        createAutomaticCompaction(
                            conversation = latestConversation,
                            currentView = view,
                            settings = settings,
                            targetTokens = targetTokens,
                            // A provider-reported context overflow means the local estimate
                            // missed provider overhead (often a very large tool result or
                            // schema). Drop the raw tail for this recovery pass so the
                            // continuation cannot immediately submit the same oversized request
                            // again. The deterministic tool ledger and the prose summary
                            // preserve the completed execution history, while the original
                            // messages remain stored in the conversation.
                            keepRecentToolCalls = if (compactEntireContext) {
                                0
                            } else {
                                settings.autoCompactionKeepRecentToolCalls
                            },
                            maxTailTokens = maxTailTokens,
                        ),
                    ) { newlyCreatedAutoCompaction = it }
                    val firstView = firstCompaction?.let {
                        ContextCompactionView.build(latestConversation, it)
                    } ?: view
                    if (
                        triggerTokens != null &&
                        firstView.rawTailStartIndex < latestConversation.messageNodes.size &&
                        ContextBudgetPlanner.estimateContextTokens(firstView.messages) >= triggerTokens
                    ) {
                        Log.i(
                            TAG,
                            "Automatic compaction tail still exceeds threshold; compacting the full active context",
                        )
                        recordAutoCompactionIfCreated(
                            createAutomaticCompaction(
                                conversation = latestConversation,
                                currentView = firstView,
                                settings = settings,
                                targetTokens = targetTokens,
                                keepRecentToolCalls = 0,
                            ),
                        ) { newlyCreatedAutoCompaction = it } ?: firstView.compaction
                    } else {
                        firstCompaction ?: view.compaction
                    }
                }
            }
            val latestConversation = getConversationFlow(conversation.id).value
            return ContextCompactionView.build(latestConversation, compaction).copy(
                newlyCreatedAutoCompaction = newlyCreatedAutoCompaction,
            )
        } finally {
            processingStatus.value = null
        }
    }

    private suspend fun loadCompactedMessageView(conversation: Conversation): CompactedMessageView {
        val compaction = conversationRepo.getCompaction(conversation.id)
            ?: return CompactedMessageView(
                messages = conversation.currentMessages,
                compaction = null,
                rawTailStartIndex = 0,
            )
        val view = ContextCompactionView.build(conversation, compaction)
        if (view.compaction == null) {
            Log.w(
                TAG,
                "Compaction for ${conversation.id} no longer resolves " +
                    "(sourceEnd=${compaction.sourceEndNodeId}, tailStart=${compaction.tailStartNodeId}, " +
                    "nodes=${conversation.messageNodes.size}); clearing",
            )
            conversationRepo.clearCompaction(conversation.id)
        }
        return view
    }

    /**
     * Drops the stored compaction only when [after] no longer carries the compacted prefix
     * that [before] had. Mutations confined to the raw tail keep the compaction.
     */
    private suspend fun clearCompactionIfPrefixChanged(
        conversationId: Uuid,
        before: List<MessageNode>,
        after: List<MessageNode>,
        reason: String,
    ) {
        val compaction = conversationRepo.getCompaction(conversationId) ?: return
        if (ContextCompactionView.compactedPrefixUnchanged(compaction, before, after)) return
        Log.i(TAG, "Clearing compaction for $conversationId: compacted prefix changed ($reason)")
        conversationRepo.clearCompaction(conversationId)
    }

    /**
     * Returns the freshly created compaction, or `null` when the tail boundary did not
     * advance (a no-op -- see the check below). `null` lets callers tell a no-op apart from a
     * real compaction, which matters for [CompactedMessageView.newlyCreatedAutoCompaction]:
     * that field must stay unset for a no-op, or the UI attaches a "context compacted" card
     * for a compaction that never happened.
     */
    private suspend fun createAutomaticCompaction(
        conversation: Conversation,
        currentView: CompactedMessageView,
        settings: Settings,
        targetTokens: Int,
        keepRecentToolCalls: Int,
        maxTailTokens: Int? = null,
    ): ConversationCompaction? {
        if (conversation.messageNodes.size < 2) {
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        }

        val rawTailStartIndex = ContextCompactionPlanner.automaticTailStartIndex(
            messages = conversation.currentMessages,
            rawTailStartIndex = currentView.rawTailStartIndex,
            keepRecentToolCalls = keepRecentToolCalls,
            maxTailTokens = maxTailTokens,
        )

        // A subsequent compaction may legitimately consume the final raw tail message,
        // leaving the persisted summary as the only request-context prefix. The summary
        // entity uses a null tailStartNodeId to represent this boundary at messageNodes.size.
        if (rawTailStartIndex !in 1..conversation.messageNodes.size) {
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        }
        // The boundary can fail to advance even after the skip-guard one level up in
        // handleAutomaticCompaction (e.g. a provider-reported boundary racing a tool result
        // that has not been appended yet). That is a no-op, not a failure: keep the existing
        // compaction unchanged instead of aborting the whole turn with an exception that
        // propagates out of onAfterToolExecution. automaticCompactionNoOpResult still throws
        // when there is no existing compaction to fall back to -- unreachable in practice (it
        // would require rawTailStartIndex == 0 in a conversation that already passed the
        // messageNodes.size < 2 guard above), but the return type demands a decision. Return
        // null rather than that existing compaction: the caller cannot otherwise tell this
        // no-op apart from a freshly created compaction (see the kdoc above).
        if (rawTailStartIndex <= currentView.rawTailStartIndex) {
            Log.i(
                TAG,
                "Automatic compaction no-op for ${conversation.id}: rawTailStartIndex=$rawTailStartIndex " +
                    "did not advance past currentView.rawTailStartIndex=${currentView.rawTailStartIndex}",
            )
            automaticCompactionNoOpResult(currentView.compaction)
            return null
        }

        val messagesToCompress = buildList {
            currentView.compaction?.let { add(ContextCompactionView.summaryMessage(it)) }
            addAll(
                conversation.currentMessages.subList(
                    currentView.rawTailStartIndex,
                    rawTailStartIndex,
                )
            )
        }
        return generateAndStoreCompaction(
            conversation = conversation,
            settings = settings,
            messagesToCompress = messagesToCompress,
            rawTailStartIndex = rawTailStartIndex,
            additionalPrompt = "",
            targetTokens = targetTokens.coerceAtLeast(1),
            isAuto = true,
        )
    }

    /**
     * The token count at which automatic compaction fires. Both branches read the same window as
     * the reminder transformer (see [Settings.getEffectiveContextLength]); in PERCENT mode a window
     * nobody published now falls back to the registry entry instead of silently disabling
     * compaction, which is what `model.contextLength == null` used to do.
     */
    private fun automaticCompactionTriggerTokens(settings: Settings, model: Model): Int? =
        when (settings.autoCompactionThresholdMode) {
            AutoCompactionThresholdMode.PERCENT -> settings.getEffectiveContextLength(model)
                ?.takeIf { it > 0 }
                ?.let { length ->
                    (length.toLong() * settings.autoCompactionThresholdPercent
                        .coerceIn(5, 95) / 100L)
                        .coerceAtLeast(1L)
                        .toInt()
                }
            AutoCompactionThresholdMode.TOKENS ->
                (settings.autoCompactionThresholdTokensK
                    .coerceAtLeast(1)
                    .toLong() * 1_000L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
        }

    /**
     * Keep the persisted compaction summary request-only, but show the user the automatic
     * compression as an executed tool on the assistant message that triggered it.
     */
    private fun attachAutomaticCompactionPresentation(
        conversationId: Uuid,
        messageId: Uuid,
        compaction: ConversationCompaction,
    ) {
        updateConversationState(conversationId) { current ->
            ContextCompactionPresentation.attachToMessage(
                conversation = current,
                messageId = messageId,
                tool = ContextCompactionPresentation.createTool(compaction),
            )
        }
    }

    suspend fun compressConversation(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32
    ): Result<Unit> {
        val releaseForegroundWork = foregroundWorkTracker.acquire()
        return runCatching {
            awaitForegroundWorkReady()
            compactionMutexFor(conversationId).withLock {
                val latestConversation = getConversationFlow(conversationId).value
                    .takeIf { it.messageNodes.isNotEmpty() }
                    ?: conversation
                val allMessages = latestConversation.currentMessages
                if (allMessages.isEmpty()) {
                    throw IllegalStateException(
                        context.getString(R.string.chat_page_compress_not_enough_messages)
                    )
                }

                val currentView = loadCompactedMessageView(latestConversation)
                // The retained-message setting is an upper bound. If a short conversation has
                // fewer nodes than the requested tail but still overflowed because of a huge tool
                // result, compact every node instead of rejecting the manual operation.
                val requestedTailStart = if (keepRecentMessages in 1 until allMessages.size) {
                    allMessages.size - keepRecentMessages
                } else {
                    allMessages.size
                }
                // Existing compactions already cover the raw prefix. Advance their boundary only;
                // regenerating from all raw history is both needlessly expensive and can overflow
                // the compression model before it gets a chance to summarize anything.
                val rawTailStartIndex = maxOf(
                    currentView.rawTailStartIndex,
                    requestedTailStart,
                )
                val messagesToCompress = buildList {
                    currentView.compaction?.let { add(ContextCompactionView.summaryMessage(it)) }
                    addAll(
                        allMessages.subList(
                            currentView.rawTailStartIndex,
                            rawTailStartIndex,
                        )
                    )
                }

                generateAndStoreCompaction(
                    conversation = latestConversation,
                    settings = settingsStore.settingsFlow.first(),
                    messagesToCompress = messagesToCompress,
                    rawTailStartIndex = rawTailStartIndex,
                    additionalPrompt = additionalPrompt,
                    targetTokens = targetTokens.coerceAtLeast(1),
                    isAuto = false,
                )
                Unit
            }
        }.also {
            releaseForegroundWork()
        }
    }

    private suspend fun awaitForegroundWorkReady() {
        // Reassert the service for every model round. This is cheap when it is already running,
        // and recovers when an OEM reclaimed it between a tool result and the next request.
        ChatGenerationForegroundService.start(context)
        if (!ChatGenerationForegroundService.awaitReady()) {
            // Keep the operation usable on devices that reject FGS promotion, while making the
            // degraded path explicit in logs. Normal interactive sends wait only until the
            // service confirms startForeground() and wake-lock acquisition.
            Log.w(TAG, "Chat foreground service was not ready before work started")
        }
    }

    /**
     * Manual compression can outlive the chat screen. Keep it on [AppScope] so removing the
     * activity from recents does not cancel an in-progress multi-pass compression request.
     */
    fun compressConversationAsync(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32,
    ): Deferred<Result<Unit>> = appScope.async {
        compressConversation(
            conversationId = conversationId,
            conversation = conversation,
            additionalPrompt = additionalPrompt,
            targetTokens = targetTokens,
            keepRecentMessages = keepRecentMessages,
        ).onFailure {
            addError(
                it,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_compress_conversation),
            )
        }
    }

    /**
     * T-02 / ② — model-initiated compaction, driven by the optional `compact_context` tool.
     *
     * A deliberately thin wrapper over [compressConversation] so the summarisation logic keeps
     * living in exactly one place ([generateAndStoreCompaction] → `ContextCompactionPlanner`).
     * Nothing here re-implements, re-prompts or post-processes the summary.
     *
     * Failure model: this runs inside a tool call, so expected failures (no compression model
     * configured, empty conversation) come back as `compacted = false` with a readable note
     * rather than as an exception — the model should learn why nothing happened and can decide
     * to continue. Only genuinely unexpected errors propagate; GenerationLoop turns those into a
     * `tool_failed` envelope. Cancellation is always rethrown so "user pressed stop" is not
     * mistaken for a compact failure.
     */
    private suspend fun compactConversationFromTool(
        conversationId: Uuid,
        conversation: Conversation,
        settings: Settings,
        model: Model,
        instructions: String?,
    ): CompactionToolResult {
        val targetTokens = settings.getContextCompactionTargetTokens(
            compactionContextLength(settings, model),
        )
        val viewBefore = loadCompactedMessageView(conversation)
        val tokensBefore = ContextBudgetPlanner.estimateContextTokens(viewBefore.messages)

        val result = compressConversation(
            conversationId = conversationId,
            conversation = conversation,
            additionalPrompt = instructions.orEmpty(),
            targetTokens = targetTokens,
            keepRecentMessages = COMPACTION_TOOL_KEEP_RECENT_MESSAGES,
        )
        result.exceptionOrNull()?.let { error ->
            if (error is kotlinx.coroutines.CancellationException) throw error
            Log.w(TAG, "compact_context: failed for $conversationId: ${error.message}")
            return CompactionToolResult(
                compacted = false,
                tokensBefore = tokensBefore,
                tokensAfter = tokensBefore,
                summaryChars = 0,
                note = "Compaction did not run (${error.message ?: error::class.simpleName}). " +
                    "The context is unchanged.",
            )
        }

        val latest = getConversationFlow(conversationId).value
        val tokensAfter = ContextBudgetPlanner.estimateContextTokens(
            loadCompactedMessageView(latest).messages,
        )
        val summaryChars = conversationRepo.getCompaction(conversationId)?.summary?.length ?: 0
        Log.i(
            TAG,
            "compact_context: $conversationId ${tokensBefore} -> ${tokensAfter} estimated tokens, " +
                "summary ${summaryChars} chars",
        )
        return CompactionToolResult(
            compacted = true,
            tokensBefore = tokensBefore,
            tokensAfter = tokensAfter,
            summaryChars = summaryChars,
            // Say this explicitly: the in-flight turn already holds its own copy of the
            // pre-compaction messages, so a model that immediately re-reads the "history"
            // would see the short version while this turn still sends the long one.
            note = "Compaction stored. It applies from the NEXT turn; this turn still carries the " +
                "raw history. Original messages remain stored and are not deleted.",
        )
    }

    private suspend fun generateAndStoreCompaction(
        conversation: Conversation,
        settings: Settings,
        messagesToCompress: List<UIMessage>,
        rawTailStartIndex: Int,
        additionalPrompt: String,
        targetTokens: Int,
        isAuto: Boolean,
    ): ConversationCompaction = withTimeout(COMPACTION_TOTAL_TIMEOUT_MS) {
        require(messagesToCompress.isNotEmpty()) { "No messages selected for compression" }
        require(rawTailStartIndex in 1..conversation.messageNodes.size) {
            "Invalid compaction boundary"
        }

        val model = resolveCompressionModel(settings)
            ?: throw IllegalStateException(compressionModelUnavailableMessage())
        val provider = model.findProvider(settings.providers)
            ?: throw IllegalStateException("Provider not found")
        // Same defence as handleLlmTurn — refuse to compress against a disabled provider.
        // resolveCompressionModel already skips disabled providers, so this only guards against
        // a provider being disabled between resolution and this point.
        if (!provider.enabled) {
            throw IllegalStateException(
                "Provider '${provider.name}' is disabled — cannot compress. " +
                    "Re-enable it in Settings → Providers, or set a different compression model."
            )
        }

        val providerHandler = providerManager.getProviderByType(provider)
        // In token-threshold mode the user has supplied an explicit request-size ceiling for
        // this model family. Prefer it over missing/stale provider metadata. In percent mode we
        // still use the model's advertised context, falling back to the planner's conservative
        // default when a provider does not publish one.
        val compressionContextLength = compactionContextLength(settings, model)
        val hasExplicitCompressionContext = settings.autoCompactionThresholdMode ==
            AutoCompactionThresholdMode.TOKENS
        val inputBudgetTokens = ContextCompactionPlanner.inputBudgetTokens(
            contextLength = compressionContextLength,
            targetTokens = targetTokens,
            allowFullContext = hasExplicitCompressionContext,
        )
        val mapInputBudgetTokens = ContextCompactionPlanner.mapInputBudgetTokens(
            inputBudgetTokens = inputBudgetTokens,
            allowLargeContext = hasExplicitCompressionContext,
        )
        val rawContextRetentionReport = ContextCompactionPlanner.rawContextRetentionReport(
            conversation.currentMessages.drop(rawTailStartIndex)
        )
        // Reserve roughly one third of the configured target for a deterministic ledger of
        // completed tool results. This remains in the request even if the model's prose summary
        // ignores a tool record.
        // Spill every retained tool payload that is large enough to be summarized away, BEFORE
        // the digest is built. The digest embeds a /tool_outputs/ccr-<handle>.txt pointer per
        // record; those pointers are only honest if the files exist. Doing this here (rather
        // than inside the planner) keeps the planner pure and keeps the write off the request
        // path when compaction is not running.
        spillRetainedToolOutputs(messagesToCompress)
        val toolDigest = ContextCompactionPlanner.mandatoryToolExecutionDigest(
            messages = messagesToCompress,
            maxTokens = (targetTokens / 3).coerceAtLeast(1),
        )
        // The deterministic tool digest is appended after the model response. It does not
        // consume the model's output budget, so keep the configured prose target intact.
        val modelSummaryTargetTokens = targetTokens.coerceAtLeast(1)

        suspend fun compressSources(
            sources: List<String>,
            requestedTargetTokens: Int,
        ): String {
            val contentToCompress = sources.joinToString("\n\n")
            val prompt = buildString {
                // Put this before the editable prompt and the source material so it remains a
                // top-level instruction even when a user wrote a minimal custom template.
                append(ContextCompactionPlanner.requiredToolRetentionInstructions())
                if (rawContextRetentionReport.isNotBlank()) {
                    appendLine()
                    appendLine()
                    appendLine(
                        "SCOPE NOTE: This request summarizes only a prefix of the conversation. " +
                            "Completed tool calls remain verbatim after the generated summary. " +
                            "Do not claim that the whole conversation has no tool calls."
                    )
                }
                appendLine()
                appendLine()
                append(
                    settings.compressPrompt.applyPlaceholders(
                        "content" to contentToCompress,
                        "target_tokens" to requestedTargetTokens.toString(),
                        "additional_context" to if (additionalPrompt.isNotBlank()) {
                            "Additional instructions from user: $additionalPrompt"
                        } else "",
                        "locale" to Locale.getDefault().displayName
                    )
                )
            }

            val result = withTimeout(COMPACTION_REQUEST_TIMEOUT_MS) {
                withContext(UsageCallContext(purpose = UsagePurpose.COMPACTION, conversationId = conversation.id.toString())) { providerHandler.generateText(
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt)),
                    params = backgroundTextGenerationParams(model, conversation.id).copy(
                        maxTokens = requestedTargetTokens,
                    ),
                ) }
            }

            return result.message.toText().trim()
                .takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Failed to generate compressed summary")
        }

        // Ordinary compression is a map pass over a small number of large groups. The full
        // source is used whenever it fits within a reasonable request count. Providers that omit
        // context metadata can otherwise turn one large tool result into dozens of tiny serial
        // requests, so switch to the bounded per-tool preview only for that pathological plan.
        val fullSources = messagesToCompress.map(ContextCompactionPlanner::sourceText)
        val fullSourceGroups = ContextCompactionPlanner.partitionSources(
            sources = fullSources,
            maxInputTokens = mapInputBudgetTokens,
        )
        var sourceGroups = fullSourceGroups
        var usingMapPreviews = false
        if (fullSourceGroups.size > MAX_FULL_CONTEXT_MAP_GROUPS) {
            val previewSources = messagesToCompress.map(ContextCompactionPlanner::mapSourceText)
            val previewGroups = ContextCompactionPlanner.partitionSources(
                sources = previewSources,
                maxInputTokens = mapInputBudgetTokens,
            )
            if (previewGroups.size < fullSourceGroups.size) {
                sourceGroups = previewGroups
                usingMapPreviews = true
            }
        }
        check(sourceGroups.isNotEmpty()) { "No usable messages selected for compression" }
        Log.i(
            TAG,
            "Compaction plan: model=${model.modelId}, contextLimit=" +
                "${compressionContextLength ?: "default"}, inputBudget=$mapInputBudgetTokens, " +
                "fullGroups=${fullSourceGroups.size}, selectedGroups=${sourceGroups.size}, " +
                "parallelism=$MAX_PARALLEL_COMPACTION_REQUESTS, mapPreviews=$usingMapPreviews",
        )

        suspend fun compressGroups(
            groups: List<List<String>>,
            requestedTargetTokens: Int,
        ): List<String> = groups
            .chunked(MAX_PARALLEL_COMPACTION_REQUESTS)
            .flatMap { batch ->
                coroutineScope {
                    batch.map { group ->
                        async(Dispatchers.IO) {
                            compressSources(group, requestedTargetTokens)
                        }
                    }.awaitAll()
                }
            }

        var reductionPasses = 0
        var finalSummary: String? = null
        while (finalSummary == null) {
            val passTargetTokens = if (sourceGroups.size == 1) {
                modelSummaryTargetTokens.coerceAtMost(COMPACTION_MAX_REQUEST_OUTPUT_TOKENS)
            } else {
                ContextCompactionPlanner.mapOutputTargetTokens(
                    finalTargetTokens = ContextCompactionPlanner.intermediateTargetTokens(
                        finalTargetTokens = modelSummaryTargetTokens,
                        inputBudgetTokens = mapInputBudgetTokens,
                    ),
                    groupCount = sourceGroups.size,
                    maxPerRequestTokens = COMPACTION_MAX_REQUEST_OUTPUT_TOKENS,
                )
            }
            Log.i(
                TAG,
                "Compaction pass ${reductionPasses + 1}: groups=${sourceGroups.size}, " +
                    "targetTokens=$passTargetTokens",
            )
            val summaries = compressGroups(sourceGroups, passTargetTokens)
            val combinedSummary = summaries.joinToString("\n\n")
            if (
                summaries.size == 1 ||
                ContextCompactionPlanner.estimateTokens(combinedSummary) <= mapInputBudgetTokens
            ) {
                // Preserve group order. For the common two-group case this is the final result,
                // so no extra reduce request is needed.
                finalSummary = combinedSummary
                continue
            }

            sourceGroups = ContextCompactionPlanner.partitionSources(
                sources = summaries,
                maxInputTokens = mapInputBudgetTokens,
            )
            reductionPasses++
            check(reductionPasses <= 12) {
                "Compression model did not reduce the conversation enough to merge its summaries"
            }
        }

        val expectedBoundary = conversation.messageNodes
            .take(rawTailStartIndex)
            .map { node -> node.id to node.currentMessage.id }
        val latestBoundary = getConversationFlow(conversation.id).value.messageNodes
            .take(rawTailStartIndex)
            .map { node -> node.id to node.currentMessage.id }
        check(expectedBoundary == latestBoundary) {
            "Conversation changed while context was being compressed"
        }

        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = listOfNotNull(
                finalSummary,
                toolDigest.takeIf { it.isNotBlank() },
                rawContextRetentionReport.takeIf { it.isNotBlank() },
            )
                .joinToString("\n\n"),
            tailStartNodeId = conversation.messageNodes.getOrNull(rawTailStartIndex)?.id,
            sourceEndNodeId = conversation.messageNodes[rawTailStartIndex - 1].id,
            summaryModelId = model.id,
            isAuto = isAuto,
            sourceTokenEstimate = ContextBudgetPlanner.estimateInputTokens(messagesToCompress),
            createdAt = Instant.now(),
        )
        conversationRepo.upsertCompaction(compaction)
        compaction
    }

    // ---- 通知 ----

    private fun sendGenerationDoneNotification(conversationId: Uuid, senderName: String) {
        // 先取消 Live Update 通知
        cancelLiveUpdateNotification(conversationId)

        val conversation = getConversationFlow(conversationId).value
        context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = 1
        ) {
            title = senderName
            content = conversation.currentMessages.lastOrNull()?.toText()?.take(50)?.trim() ?: ""
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = getPendingIntent(context, conversationId)
        }
    }

    private fun sendToolApprovalRequiredNotification(
        conversationId: Uuid,
        senderName: String,
        pendingTool: UIMessagePart.Tool,
    ) {
        val toolName = pendingTool.toolName
            .removePrefix("mcp__")
            .substringAfter("__", missingDelimiterValue = pendingTool.toolName.removePrefix("mcp__"))
        context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = 1,
        ) {
            title = senderName
            content = "${context.getString(R.string.setting_mcp_page_needs_approval)}: $toolName"
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = getPendingIntent(context, conversationId)
        }
    }

    private fun getLiveUpdateNotificationId(conversationId: Uuid): Int {
        // +10000 keeps this space clear of the other fixed notification ids this app uses
        // (generation-done = 1; WebServerService FGS = 2001; MediaPlaybackService FGS = 7001;
        // TelegramBotService FGS = 0xA1B2 = 41394): the sequence would need >31,394 concurrently
        // tracked conversations to reach the nearest of those, which never happens in practice.
        return notificationSequenceFor(conversationId) + 10000
    }

    private fun sendLiveUpdateNotification(
        conversationId: Uuid,
        messages: List<UIMessage>,
        senderName: String
    ) {
        val lastMessage = messages.lastOrNull() ?: return
        val parts = lastMessage.parts

        // 确定当前状态
        val (chipText, statusText, contentText) = determineNotificationContent(parts)

        context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = getLiveUpdateNotificationId(conversationId)
        ) {
            title = senderName
            content = contentText
            subText = statusText
            ongoing = true
            onlyAlertOnce = true
            category = NotificationCompat.CATEGORY_PROGRESS
            useBigTextStyle = true
            contentIntent = getPendingIntent(context, conversationId)
            requestPromotedOngoing = true
            shortCriticalText = chipText
        }
    }

    private fun determineNotificationContent(parts: List<UIMessagePart>): Triple<String, String, String> {
        // 检查最近的 part 来确定状态
        val lastReasoning = parts.filterIsInstance<UIMessagePart.Reasoning>().lastOrNull()
        val lastTool = parts.filterIsInstance<UIMessagePart.Tool>().lastOrNull()
        val lastText = parts.filterIsInstance<UIMessagePart.Text>().lastOrNull()

        return when {
            // 正在执行工具
            lastTool != null && !lastTool.isExecuted -> {
                // MCP tools are exposed as `mcp__<serverSlug>_<serverName>__<toolName>`; strip
                // both the prefix and the server segment so the notification shows the bare tool
                // name. Non-MCP tool names (no `mcp__` prefix) fall through unchanged via the
                // missingDelimiterValue, instead of being truncated at an embedded `__`.
                val toolName = lastTool.toolName
                    .removePrefix("mcp__")
                    .substringAfter("__", missingDelimiterValue = lastTool.toolName.removePrefix("mcp__"))
                Triple(
                    context.getString(R.string.notification_live_update_chip_tool),
                    context.getString(R.string.notification_live_update_tool, toolName),
                    lastTool.input.take(100)
                )
            }
            // 正在思考（Reasoning 未结束）
            lastReasoning != null && lastReasoning.finishedAt == null -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_thinking),
                    context.getString(R.string.notification_live_update_thinking),
                    lastReasoning.reasoning.takeLast(200)
                )
            }
            // 正在写回复
            lastText != null -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_writing),
                    context.getString(R.string.notification_live_update_writing),
                    lastText.text.takeLast(200)
                )
            }
            // 默认状态
            else -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_writing),
                    context.getString(R.string.notification_live_update_title),
                    ""
                )
            }
        }
    }

    private fun cancelLiveUpdateNotification(conversationId: Uuid) {
        context.cancelNotification(getLiveUpdateNotificationId(conversationId))
    }

    private fun getPendingIntent(context: Context, conversationId: Uuid): PendingIntent {
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", conversationId.toString())
        }
        return PendingIntent.getActivity(
            context,
            // +1_000_000 keeps this request-code space clear of NotificationTool.kt's own
            // per-conversation sequence (also small ints starting at 1): both target the same
            // RouteActivity with no action/data/categories set, so those intents are
            // Intent.filterEquals-equal aside from extras, meaning the request code is the only
            // thing that tells two PendingIntents apart. Sharing a small-int range would risk a
            // notification-tool PendingIntent for one conversation overwriting a chat
            // PendingIntent for a different one via FLAG_UPDATE_CURRENT.
            notificationSequenceFor(conversationId) + 1_000_000,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    // ---- 对话状态更新 ----

    private fun updateConversation(
        conversationId: Uuid,
        conversation: Conversation,
        checkFiles: Boolean = true,
    ) {
        if (conversation.id != conversationId) return
        val session = getOrCreateSession(conversationId)
        // 流式热路径（每个 token 一次）跳过附件扫描：chunk 只追加/更新当前消息，
        // 不会移除附件，而 checkFilesDelete 要遍历全部消息的 parts 才能算出差集。
        // 用户编辑、删除、收藏走 updateConversationState，那里的扫描原样保留。
        if (checkFiles) checkFilesDelete(conversation, session.state.value)
        session.state.value = conversation
    }

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        // Atomic compare-and-set via StateFlow.update so two concurrent writers can't
        // race on read-modify-write (each reading the SAME pre-state and overwriting
        // each other). Also routes through checkFilesDelete so attached files keep
        // being garbage-collected when removed from the conversation.
        val session = getOrCreateSession(conversationId)
        session.state.update { current ->
            val next = update(current)
            if (next.id != conversationId) current
            else {
                checkFilesDelete(next, current)
                next
            }
        }
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     *
     * 若该会话当前有活跃 session（正在查看或后台生成），先同步内存态再落库：
     * 否则仅改数据库 folder_id，而内存里那份 Conversation 仍是旧 folderId，
     * 后续任意 saveConversation(id, state.value) 会用整对象把 folder_id 覆盖回旧值，导致移动丢失。
     * 先改内存可确保这段窗口内的整对象保存也带上新 folderId。
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        if (sessions.containsKey(conversationId)) {
            updateConversationState(conversationId) { it.copy(folderId = folderId) }
        }
        conversationRepo.updateConversationFolderId(conversationId, folderId)
    }

    /**
     * 批量移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     * 与 [moveConversationToFolder] 相同：先同步活跃 session 内存态，再批量落库，
     * 避免后续整对象保存把 folder_id 覆盖回旧值。
     */
    suspend fun moveConversationsToFolder(conversationIds: Collection<Uuid>, folderId: Uuid?) {
        val ids = conversationIds.distinct()
        if (ids.isEmpty()) return
        ids.forEach { conversationId ->
            if (sessions.containsKey(conversationId)) {
                updateConversationState(conversationId) { it.copy(folderId = folderId) }
            }
        }
        conversationRepo.updateConversationsFolderId(ids, folderId)
    }

    /**
     * 批量把会话移到另一个助手。
     *
     * 文件夹是按助手划分的，换助手后旧文件夹在新助手下不可见，所以一并清空 folderId
     * （与单条移动一致）。活跃 session 先同步内存态，避免整对象保存把 assistantId 写回去。
     * 同时清掉「本对话允许」的工具授权：新助手能用到的工具面可能完全不同。
     */
    suspend fun moveConversationsToAssistant(conversationIds: Collection<Uuid>, targetAssistantId: Uuid) {
        val ids = conversationIds.distinct()
        if (ids.isEmpty()) return
        ids.forEach { conversationId ->
            if (sessions.containsKey(conversationId)) {
                updateConversationState(conversationId) {
                    it.copy(assistantId = targetAssistantId, folderId = null)
                }
            }
        }
        ids.forEach { conversationId ->
            val full = conversationRepo.getConversationById(conversationId) ?: return@forEach
            me.rerere.myagent.data.ai.tools.ToolApprovalAllowList.clearChat(conversationId)
            conversationRepo.updateConversation(
                full.copy(assistantId = targetAssistantId, folderId = null)
            )
        }
    }

    /**
     * 已删除会话的墓碑。进程内有效：阻止生成收尾、生命周期刷盘把刚删掉的会话又 insert 回来。
     * 进程重启后 session 本来就是空的，不需要持久化。
     */
    private val deletedConversationIds = ConcurrentHashMap.newKeySet<Uuid>()

    /**
     * 批量删除会话。先记墓碑并停掉生成，再丢掉内存 session，最后在持久化锁里删库，
     * 避免进行中的 save 把行写回来。文件和搜索索引走 [ConversationRepository.deleteConversation]。
     */
    suspend fun deleteConversations(conversationIds: Collection<Uuid>) {
        val ids = conversationIds.distinct()
        if (ids.isEmpty()) return
        deletedConversationIds.addAll(ids)
        ids.forEach { id ->
            if (sessions[id]?.isGenerating == true) {
                runCatching { stopGeneration(id) }
                    .onFailure { Log.w(TAG, "stop before batch delete failed for $id", it) }
            }
            dropSession(id)
        }
        ids.forEach { id ->
            persistenceMutexFor(id).withLock {
                val conversation = conversationRepo.getConversationById(id) ?: return@withLock
                conversationRepo.deleteConversation(conversation)
            }
        }
    }

    /**
     * 重命名会话。若该会话当前有活跃 session，先同步内存态再落库：
     * 否则仅改数据库标题，内存里那份 Conversation 仍是旧标题，
     * 后续任意 saveConversation(id, state.value) 会用整对象把标题覆盖回旧值，导致重命名丢失。
     */
    suspend fun renameConversation(conversationId: Uuid, title: String) {
        if (sessions.containsKey(conversationId)) {
            updateConversationState(conversationId) { it.copy(title = title) }
        }
        conversationRepo.renameConversation(conversationId, title)
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessions.values.any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     *
     * 先把内存中归属该文件夹的活跃 session folderId 置空，再删库：
     * 否则 clearFolder 只改了数据库，而活跃 session 内存态仍指向该文件夹，
     * 后续整对象保存会写回一个已被删除的 folder_id，导致会话在列表中悬空。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        sessions.values
            .filter { it.state.value.folderId == folderId }
            .forEach { updateConversationState(it.id) { c -> c.copy(folderId = null) } }
        folderRepository.deleteFolder(folderId)
    }

    private fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation) {
        val session = sessions[newConversation.id]
        val queuedFiles = (session?.messageQueue?.state?.value?.messages.orEmpty() +
                listOfNotNull(session?.submittingMessage))
            .flatMap { it.parts }.localFileUrls().map { it.toUri() }
        val newFiles = newConversation.files + queuedFiles
        val oldFiles = oldConversation.files
        val deletedFiles = oldFiles.filter { file ->
            newFiles.none { it == file }
        }
        if (deletedFiles.isNotEmpty()) {
            filesManager.deleteChatFiles(deletedFiles)
            Log.w(TAG, "checkFilesDelete: $deletedFiles")
        }
    }

    private fun markStreamingPersistence(conversationId: Uuid) {
        pendingStreamingPersistence[conversationId] = streamingPersistenceSequence.incrementAndGet()
    }

    /** Persist a stream snapshot at most twice per second while keeping the collector ordered. */
    private suspend fun persistStreamingStateIfDue(conversationId: Uuid) {
        val now = SystemClock.elapsedRealtime()
        val last = lastStreamingPersistAt[conversationId]
        if (last == null || now - last >= STREAMING_PERSIST_INTERVAL_MS) {
            persistStreamingStateNow(conversationId)
        }
    }

    /**
     * Persist the newest in-memory state. The snapshot is read while the persistence mutex is
     * held, so a user edit/approval racing with a stream flush cannot be overwritten by an older
     * chunk. A failed write leaves the dirty marker in place for the next chunk or lifecycle flush.
     */
    private suspend fun persistStreamingStateNow(
        conversationId: Uuid,
        updateSearchIndex: Boolean = false,
    ) {
        val observedMarker = pendingStreamingPersistence[conversationId] ?: return
        val persisted = runCatching {
            persistenceMutexFor(conversationId).withLock {
                persistConversationSnapshot(
                    conversationId = conversationId,
                    conversation = getConversationFlow(conversationId).value,
                    updateSearchIndex = updateSearchIndex,
                    streamingSnapshot = true,
                )
            }
        }.onFailure {
            Log.w(TAG, "persistStreamingStateNow failed for $conversationId", it)
        }.getOrDefault(false)

        if (persisted) {
            lastStreamingPersistAt[conversationId] = SystemClock.elapsedRealtime()
            // Keep a marker that arrived while the transaction was running.
            pendingStreamingPersistence.remove(conversationId, observedMarker)
        }
    }

    private suspend fun flushStreamingPersistence() {
        val ids = buildSet {
            addAll(pendingStreamingPersistence.keys)
            sessions.values
                .filter { it.isGenerating }
                .mapTo(this) { it.id }
        }
        ids.forEach { persistStreamingStateNow(it) }
    }

    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) {
        persistenceMutexFor(conversationId).withLock {
            val updatedConversation = conversation.copy()
            if (!persistConversationSnapshot(conversationId, updatedConversation)) return@withLock
            updateConversation(conversationId, updatedConversation)
        }
    }

    /** Room write shared by explicit saves and stream snapshots. Caller holds the persistence mutex. */
    private suspend fun persistConversationSnapshot(
        conversationId: Uuid,
        conversation: Conversation,
        updateSearchIndex: Boolean = true,
        /** True for the 500 ms token-streaming flush: see [ConversationRepository.updateConversationStreaming]. */
        streamingSnapshot: Boolean = false,
    ): Boolean {
        if (conversation.id in deletedConversationIds) return false
        val exists = conversationRepo.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) {
            return false // 新会话且为空时不保存
        }
        // Refuse to overwrite a non-empty stored row with an empty in-memory snapshot.
        // This is the silent-data-loss guard: handleToolApproval / stopGeneration / etc.
        // could be called against an unhydrated session (post-restart), build an empty
        // updatedConversation, and call saveConversation. Without this guard we'd wipe
        // the Pending tool the user was trying to approve.
        if (exists && conversation.messageNodes.isEmpty()) {
            val storedHasContent = runCatching {
                conversationRepo.getConversationById(conversation.id)?.messageNodes?.isNotEmpty() == true
            }.getOrDefault(false)
            if (storedHasContent) {
                Log.w(TAG, "saveConversation: refusing to overwrite non-empty $conversationId with empty snapshot — likely an unhydrated session")
                return false
            }
        }

        if (!exists) {
            conversationRepo.insertConversation(
                conversation = conversation,
                updateSearchIndex = updateSearchIndex,
            )
        } else if (streamingSnapshot) {
            conversationRepo.updateConversationStreaming(conversation)
        } else {
            conversationRepo.updateConversation(
                conversation = conversation,
                updateSearchIndex = updateSearchIndex,
            )
        }

        // 删除消息或切换分支也可能解除工具审批阻塞，保存成功后重新检查队列。
        // 调度器仍会检查当前生成任务、待审批工具、暂停状态及编辑占位。
        dispatchNextQueuedMessage(conversationId)
        return true
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            try {
                val settings = settingsStore.settingsFlow.first()

                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()

                if (messageText.isBlank()) return@launch

                // Set loading state for translation
                val loadingText = context.getString(R.string.translating)
                updateTranslationField(conversationId, message.id, loadingText)

                translationHandler.translateText(
                    settings = settings,
                    sourceText = messageText,
                    targetLanguage = targetLanguage
                ) { translatedText ->
                    // Update translation field in real-time
                    updateTranslationField(conversationId, message.id, translatedText)
                }.collect { /* Final translation already handled in onStreamUpdate */ }

                // Save the conversation after translation is complete
                saveConversation(conversationId, getConversationFlow(conversationId).value)
            } catch (e: Exception) {
                // Clear translation field on error
                clearTranslationField(conversationId, message.id)
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    private fun updateTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        translationText: String
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = translationText)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return

        val currentConversation = getConversationFlow(conversationId).value
        val settings = settingsStore.settingsFlow.first()
        val assistant = AssistantResolver.forConversation(
            assistants = settings.assistants,
            conversationAssistantId = currentConversation.assistantId,
            currentAssistantId = settings.assistantId,
        ).assistant
        val processedParts = preprocessUserInputParts(parts, assistant)
        var edited = false

        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (!node.messages.any { it.id == messageId }) {
                return@map node
            }
            edited = true

            node.copy(
                messages = node.messages + UIMessage(
                    role = node.role,
                    parts = processedParts,
                ),
                selectIndex = node.messages.size
            )
        }

        if (!edited) return

        clearCompactionIfPrefixChanged(
            conversationId,
            before = currentConversation.messageNodes,
            after = updatedNodes,
            reason = "edit message",
        )
        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            throw NotFoundException("Message not found")
        }

        val copiedNodes = currentConversation.messageNodes
            .subList(0, targetNodeIndex + 1)
            .map { node ->
                node.copy(
                    id = Uuid.random(),
                    messages = node.messages.map { message ->
                        message.copy(
                            parts = message.parts.map { part ->
                                part.copyWithForkedFileUrl()
                            }
                        )
                    }
                )
            }

        val forkConversation = createForkConversation(currentConversation, copiedNodes)

        saveConversation(forkConversation.id, forkConversation)
        return forkConversation
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
            ?: throw NotFoundException("Message node not found")

        if (selectIndex !in targetNode.messages.indices) {
            throw BadRequestException("Invalid selectIndex")
        }

        if (targetNode.selectIndex == selectIndex) {
            return
        }

        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.id == nodeId) {
                node.copy(selectIndex = selectIndex)
            } else {
                node
            }
        }

        clearCompactionIfPrefixChanged(
            conversationId,
            before = currentConversation.messageNodes,
            after = updatedNodes,
            reason = "select branch",
        )
        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedConversation = buildConversationAfterMessageDelete(currentConversation, messageId)

        if (updatedConversation == null) {
            if (failIfMissing) {
                throw NotFoundException("Message not found")
            }
            return
        }

        clearCompactionIfPrefixChanged(
            conversationId,
            before = currentConversation.messageNodes,
            after = updatedConversation.messageNodes,
            reason = "delete message",
        )
        saveConversation(conversationId, updatedConversation)
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    private fun buildConversationAfterMessageDelete(
        conversation: Conversation,
        messageId: Uuid,
    ): Conversation? {
        val targetNodeIndex = conversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            return null
        }

        val updatedNodes = conversation.messageNodes.mapIndexedNotNull { index, node ->
            if (index != targetNodeIndex) {
                return@mapIndexedNotNull node
            }

            val nextMessages = node.messages.filterNot { it.id == messageId }
            if (nextMessages.isEmpty()) {
                return@mapIndexedNotNull null
            }

            val nextSelectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex)
            node.copy(
                messages = nextMessages,
                selectIndex = nextSelectIndex,
            )
        }

        return conversation.copy(messageNodes = updatedNodes)
    }

    private fun UIMessagePart.copyWithForkedFileUrl(): UIMessagePart {
        fun copyLocalFileIfNeeded(url: String): String {
            if (!url.startsWith("file:")) return url
            val copied = filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()
            return copied?.toString() ?: url
        }

        return when (this) {
            is UIMessagePart.Image -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Document -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Video -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Audio -> copy(url = copyLocalFileIfNeeded(url))
            else -> this
        }
    }

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = null)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    // 停止当前会话生成任务（不清理会话缓存）
    suspend fun stopGeneration(conversationId: Uuid) {
        // 用户主动停止：未消费的插话一并丢弃，避免下一轮突然冒出来。
        ConversationSteers.clear(conversationId)
        // Cancel BEFORE the mutex so the cancelled coroutines can drain their own writes
        // (which may try to acquire the same mutex via their save path). Also pause the
        // message queue so nothing auto-dispatches into the conversation we're stopping.
        val session = getOrCreateSession(conversationId)
        val jobs = synchronized(session) {
            session.messageQueue.pause()
            session.cancelJobs()
        }
        // Bounded drain. join() without a timeout was the last way a wedged tool could make
        // "stop" look dead: the user's tap cancelled the job, but the UI thread of the stop
        // path then waited for a blocking socket read to return. Cancellation checkpoints and
        // cancellable HTTP calls now make the normal path finish in milliseconds; this timeout
        // is the last line of defence, and reaching it is a bug worth a log line.
        val drainDeadlineMs = 10_000L
        jobs.forEach { job ->
            if (withTimeoutOrNull(drainDeadlineMs) { job.join() } == null) {
                Log.w(TAG, "stopGeneration: job did not drain within ${drainDeadlineMs}ms; continuing with cancel bookkeeping")
            }
        }

        val convMutex = mutexFor(conversationId)
        convMutex.withLock {
            // Hydrate from disk so we mark Pending tools cancelled even when the user
            // hits /stop after a process restart (sessions map is empty post-restart;
            // the old code returned early on the !sessions[id]?.getJob() check, leaving
            // the persisted Pending tool stranded forever).
            ensureHydrated(conversationId)

            val currentConversation = getConversationFlow(conversationId).value
            // Walk EVERY node, not just the last — Pending tools can appear on a non-last
            // node after branching / regenerate. finishPendingTools is now scoped to
            // tools that are NOT already in a terminal state, so a hardline-blocked
            // Denied tool keeps its original reason rather than being relabeled as
            // "cancelled by user".
            var changed = false
            val updatedNodes = currentConversation.messageNodes.map { node ->
                node.copy(
                    messages = node.messages.map { msg ->
                        val updated = msg.finishPendingTools(::cancelToolByUser)
                        if (updated !== msg) changed = true
                        updated
                    }
                )
            }
            if (!changed) return@withLock

            val updatedConversation = currentConversation.copy(messageNodes = updatedNodes)
            saveConversation(conversationId, updatedConversation)
        }
    }
}
