package me.rerere.myagent.ui.pages.chat

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowDownDouble
import me.rerere.hugeicons.stroke.ArrowUpDouble
import me.rerere.hugeicons.stroke.CursorPointer01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.myagent.data.usage.TurnFooter
import androidx.compose.animation.AnimatedContent
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceAtLeast
import androidx.compose.ui.zIndex
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.R
import me.rerere.myagent.data.datastore.Settings
import me.rerere.myagent.data.ai.AssistantResolver
import me.rerere.myagent.data.model.AssistantAffectScope
import me.rerere.myagent.data.model.AssistantBackgroundMode
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.model.MessageNode
import me.rerere.myagent.data.model.replaceRegexes
import me.rerere.myagent.plugin.PluginRegistry
import me.rerere.myagent.plugin.PluginSlot
import me.rerere.myagent.plugin.PluginSlotWhere
import me.rerere.myagent.service.ChatError
import me.rerere.myagent.service.GroupChatCoordinator
import me.rerere.myagent.ui.components.message.ChatMessage
import me.rerere.myagent.ui.components.richtext.MarkdownParseCache
import me.rerere.myagent.ui.components.richtext.prewarmMarkdownHtml
import me.rerere.myagent.ui.components.plugin.PluginSlots
import me.rerere.myagent.ui.components.ui.bounceOverscroll
import me.rerere.myagent.ui.components.ui.ErrorCardsDisplay
import me.rerere.myagent.ui.components.ui.TurnNoticesDisplay
import me.rerere.myagent.ui.components.ui.ListSelectableItem
import me.rerere.myagent.ui.components.ui.ChatLoadingIndicator
import me.rerere.myagent.ui.components.ui.Tooltip
import me.rerere.myagent.ui.hooks.ImeLazyListAutoScroller
import me.rerere.myagent.ui.theme.ChatFontProvider
import me.rerere.myagent.ui.theme.LocalDarkMode
import me.rerere.myagent.utils.plus
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private const val TAG = "ChatList"
private const val LoadingIndicatorKey = "LoadingIndicator"
private const val ScrollBottomKey = "ScrollBottomKey"

/** 预热窗口：视口上下各这么多条参与后台解析。 */
private const val MARKDOWN_PREWARM_RADIUS = 8

/** 滚动停下多久后才预热：拖拽中不抢 CPU。 */
private const val MARKDOWN_PREWARM_DEBOUNCE_MS = 220L

/** 预热专用单线程，避免和主线程/后台解析互相抢核。 */
private val prewarmDispatcher = Dispatchers.Default.limitedParallelism(1)

@Composable
fun ChatList(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    loading: Boolean,
    processingStatus: String? = null,
    previewMode: Boolean,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit = {},
    onClearAllErrors: () -> Unit = {},
    turnNotices: List<me.rerere.myagent.service.ChatService.TurnNotice> = emptyList(),
    onDismissTurnNotice: (Uuid) -> Unit = {},
    onRegenerate: (UIMessage) -> Unit = {},
    onEdit: (UIMessage) -> Unit = {},
    onForkMessage: (UIMessage) -> Unit = {},
    onDelete: (UIMessage) -> Unit = {},
    onUpdateMessage: (MessageNode) -> Unit = {},
    onClickSuggestion: (String) -> Unit = {},
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onJumpToMessage: (Int) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.myagent.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.myagent.service.ChatService.RerunToolResult)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    turnFooters: Map<String, TurnFooter> = emptyMap(),
    /** 插件槽位动作：把文本填进输入框 / 直接发出去。null = 不渲染消息内槽位。 */
    onPluginInsert: ((String) -> Unit)? = null,
    onPluginSend: ((String) -> Unit)? = null,
) {
    AnimatedContent(
        targetState = previewMode,
        label = "ChatListMode",
        transitionSpec = {
            (fadeIn() + scaleIn(initialScale = 0.8f) togetherWith fadeOut() + scaleOut(targetScale = 0.8f))
        }
    ) { target ->
        if (target) {
            ChatListPreview(
                innerPadding = innerPadding,
                conversation = conversation,
                settings = settings,
                hazeState = hazeState,
                onJumpToMessage = onJumpToMessage,
                animatedVisibilityScope = this@AnimatedContent,
            )
        } else {
            ChatListNormal(
                innerPadding = innerPadding,
                conversation = conversation,
                state = state,
                loading = loading,
                processingStatus = processingStatus,
                settings = settings,
                hazeState = hazeState,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                turnNotices = turnNotices,
                onDismissTurnNotice = onDismissTurnNotice,
                onRegenerate = onRegenerate,
                onEdit = onEdit,
                onForkMessage = onForkMessage,
                onDelete = onDelete,
                onUpdateMessage = onUpdateMessage,
                onClickSuggestion = onClickSuggestion,
                onTranslate = onTranslate,
                onClearTranslation = onClearTranslation,
                turnFooters = turnFooters,
                animatedVisibilityScope = this@AnimatedContent,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onRerunTool = onRerunTool,
                onToggleFavorite = onToggleFavorite,
                onConversationSystemPromptChange = onConversationSystemPromptChange,
                onPluginInsert = onPluginInsert,
                onPluginSend = onPluginSend,
            )
        }
    }
}

@Composable
private fun ChatListNormal(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    loading: Boolean,
    processingStatus: String? = null,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    turnNotices: List<me.rerere.myagent.service.ChatService.TurnNotice>,
    onDismissTurnNotice: (Uuid) -> Unit,
    onRegenerate: (UIMessage) -> Unit,
    onEdit: (UIMessage) -> Unit,
    onForkMessage: (UIMessage) -> Unit,
    onDelete: (UIMessage) -> Unit,
    onUpdateMessage: (MessageNode) -> Unit,
    onClickSuggestion: (String) -> Unit,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.myagent.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.myagent.service.ChatService.RerunToolResult)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    turnFooters: Map<String, TurnFooter> = emptyMap(),
    onPluginInsert: ((String) -> Unit)? = null,
    onPluginSend: ((String) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val loadingState by rememberUpdatedState(loading)
    var isRecentScroll by remember { mutableStateOf(false) }
    val conversationUpdated by rememberUpdatedState(conversation)
    val density = LocalDensity.current
    val activity = LocalActivity.current as? me.rerere.myagent.RouteActivity

    DisposableEffect(Unit) {
        val listener: (Boolean) -> Boolean = { isVolumeUp ->
            if (settings.displaySetting.enableVolumeKeyScroll) {
                val bottomPaddingPx = with(density) {
                    (32.dp + innerPadding.calculateBottomPadding()).toPx()
                }
                val scrollAmount = (state.layoutInfo.viewportSize.height - bottomPaddingPx) *
                    settings.displaySetting.volumeKeyScrollRatio
                scope.launch { state.scrollBy(if (isVolumeUp) -scrollAmount else scrollAmount) }
                true
            } else false
        }
        activity?.volumeKeyListeners?.add(listener)
        onDispose {
            activity?.volumeKeyListeners?.remove(listener)
        }
    }

    // 聊天选择
    val selectedItems = remember { mutableStateListOf<Uuid>() }
    var selecting by remember { mutableStateOf(false) }
    var showExportSheet by remember { mutableStateOf(false) }

    // 自动跟随键盘滚动
    ImeLazyListAutoScroller(lazyListState = state)

    // 对话大小警告对话框
    val sizeInfo = rememberConversationSizeInfo(conversation)
    var showSizeWarningDialog by rememberSaveable(conversation.id) { mutableStateOf(true) }
    if (sizeInfo.showWarning && showSizeWarningDialog) {
        ConversationSizeWarningDialog(
            sizeInfo = sizeInfo,
            onDismiss = { showSizeWarningDialog = false }
        )
    }

    val assistant = remember(settings.assistants, conversation.assistantId) {
        AssistantResolver.byId(settings, conversation.assistantId)
    }
    // 同桌：每条消息按 authorAssistantId 取作者，老消息（无作者）仍用会话助手。
    val participants = remember(conversation.participantIds, settings.assistants) {
        GroupChatCoordinator.participants(conversation, settings.assistants)
    }
    val assistantById = remember(participants) { participants.associateBy { it.id } }
    val modelById = remember(settings.providers) {
        settings.providers
            .flatMap { it.models }
            .associateBy { it.id }
    }
    val displayGroups = remember(conversation.messageNodes) {
        conversation.messageNodes.groupAutomaticCompactionMessages()
    }
    val lastMessageNodeId = conversation.messageNodes.lastOrNull()?.id

    // Markdown 预热：把视口上下若干条消息的解析先算进 MarkdownParseCache，拖拽经过时直接命中。
    // 只在滚动停下一小会儿之后做（collectLatest + delay），不跟拖拽抢 CPU；预热线程固定一条，
    // 避免长历史连续预热时把主线程的帧预算挤掉。
    val prewarmGroups by rememberUpdatedState(displayGroups)
    val prewarmAssistantById by rememberUpdatedState(assistantById)
    val prewarmFallbackAssistant by rememberUpdatedState(assistant)
    LaunchedEffect(conversation.id, state) {
        snapshotFlow {
            val info = state.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()?.index
            val last = info.visibleItemsInfo.lastOrNull()?.index
            if (first == null || last == null) null else first to last
        }
            .distinctUntilChanged()
            .collectLatest { range ->
                if (range == null) return@collectLatest
                delay(MARKDOWN_PREWARM_DEBOUNCE_MS)
                val groups = prewarmGroups
                val from = (range.first - MARKDOWN_PREWARM_RADIUS).coerceAtLeast(0)
                val to = (range.second + MARKDOWN_PREWARM_RADIUS).coerceAtMost(groups.lastIndex)
                if (to < from) return@collectLatest
                val nearby = (from..to).mapNotNull { index -> groups.getOrNull(index) }
                withContext(prewarmDispatcher) {
                    nearby.forEach { group ->
                        val author = group.terminalNode.currentMessage.authorAssistantId
                            ?.let(prewarmAssistantById::get)
                            ?: prewarmFallbackAssistant
                        group.displayMessage.parts.forEach { part ->
                            if (part is UIMessagePart.Text && part.text.isNotEmpty()) {
                                val text = part.text.replaceRegexes(
                                    assistant = author,
                                    scope = AssistantAffectScope.ASSISTANT,
                                    visual = true,
                                )
                                MarkdownParseCache.prewarm(text)
                                prewarmMarkdownHtml(text)
                            }
                        }
                    }
                }
            }
    }

    // 消息内插件槽位：默认只挂在最新一条消息下（否则长对话会同时存在几十个 WebView），
    // manifest 的 all_messages=true 才逐条挂。改插件文件后下一轮自动变成新界面。
    val pluginRegistry: PluginRegistry = koinInject()
    var messageSlots by remember { mutableStateOf(emptyList<PluginSlot>()) }
    LaunchedEffect(conversation.id, conversation.messageNodes.size) {
        messageSlots = pluginRegistry.slots(PluginSlotWhere.MESSAGE)
    }
    val slotInsert = onPluginInsert
    val slotSend = onPluginSend
    val slotActionsReady = slotInsert != null && slotSend != null

    Box(
        modifier = Modifier
            .fillMaxSize(),
    ) {
        // 自动滚动到底部
        // 只在「本来就在跟随、且用户没有接管过滚动」时跟随流式输出：任何滚动一开始就暂停跟随，
        // 直到列表真正停在末尾才恢复。判定见 ChatAutoFollow.kt —— 不能退化成「离底部近」，
        // 那会在「拖动结束 → 惯性滑行开始」的那一帧把用户的快速滑动拽回底部
        // （requestScrollToItem 会取消同优先级的 fling）。
        if (settings.displaySetting.enableAutoScroll) {
            var following by remember { mutableStateOf(false) }

            LaunchedEffect(state) {
                // 四个信号必须在同一个快照里读：拆成两个 collector 时，同一个 apply 里会读到
                // 彼此错位的值（正是上面说的那一帧）。
                snapshotFlow {
                    AutoFollowSample(
                        scrolling = state.isScrollInProgress,
                        canScrollForward = state.canScrollForward,
                        itemCount = state.layoutInfo.totalItemsCount,
                        loading = loadingState,
                    )
                }.collect { sample ->
                    when (autoFollowAction(sample, following)) {
                        AutoFollowAction.PAUSE -> following = false
                        AutoFollowAction.RESUME -> following = true
                        AutoFollowAction.FOLLOW ->
                            state.requestScrollToItem(conversationUpdated.messageNodes.size + 10)
                        AutoFollowAction.NONE -> Unit
                    }
                }
            }
        }

        // 判断最近是否滚动
        LaunchedEffect(state.isScrollInProgress) {
            if (state.isScrollInProgress) {
                isRecentScroll = true
                delay(1500)
                isRecentScroll = false
            } else {
                delay(1500)
                isRecentScroll = false
            }
        }

        // 滚动信号（拖拽 / 惯性滑行）：内嵌 WebView 之类的重量级内容据此推迟挂载。见 ChatScrollActivity.kt。
        val scrollingState = remember(state) {
            derivedStateOf { state.isScrollInProgress }
        }
        ChatFontProvider(displaySetting = settings.displaySetting) {
            val bounceEnabled = settings.displaySetting.enableBounceOverscroll
            val defaultOverscrollFactory = LocalOverscrollFactory.current
            CompositionLocalProvider(
                LocalChatListScrolling provides scrollingState,
                LocalOverscrollFactory provides if (bounceEnabled) null else defaultOverscrollFactory,
            ) {
                LazyColumn(
                    state = state,
                    // The top inset is content padding rather than a modifier padding, so the messages
                    // can scroll UNDER the title bar (where they fade out) instead of being clipped by it.
                    contentPadding = PaddingValues(16.dp) + PaddingValues(
                        top = innerPadding.calculateTopPadding(),
                        bottom = 32.dp + innerPadding.calculateBottomPadding(),
                    ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .bounceOverscroll(state, enabled = bounceEnabled)
                        .hazeSource(state = hazeState),
                ) {
            items(
                items = displayGroups,
                key = { it.id },
            ) { group ->
                val node = group.terminalNode
                Column {
                    ListSelectableItem(
                        key = group.id,
                        onSelectChange = {
                            if (group.nodes.any { it.id !in selectedItems }) {
                                selectedItems.addAll(group.nodes.map { it.id }.filterNot(selectedItems::contains))
                            } else {
                                selectedItems.removeAll(group.nodes.map { it.id }.toSet())
                            }
                        },
                        selectedKeys = selectedItems,
                        enabled = selecting,
                    ) {
                        ChatMessage(
                            node = node,
                            displayMessage = group.displayMessage,
                            turnFooter = turnFooters[group.displayMessage.id.toString()],
                            hazeState = hazeState,
                            model = node.currentMessage.modelId?.let(modelById::get),
                            assistant = node.currentMessage.authorAssistantId
                                ?.let(assistantById::get)
                                ?: assistant,
                            loading = loading && node.id == lastMessageNodeId,
                            // Un-narrowed: whether ANY generation is running in this
                            // conversation, not just one targeting this message - the
                            // rerun button in an older message's tool-call sheet must stay
                            // hidden while a newer message is still streaming.
                            generationActive = loading,
                            onRegenerate = {
                                onRegenerate(node.currentMessage)
                            },
                            onEdit = {
                                onEdit(node.currentMessage)
                            },
                            onFork = {
                                onForkMessage(node.currentMessage)
                            },
                            onDelete = {
                                onDelete(node.currentMessage)
                            },
                            onShare = {
                                selecting = true  // 使用 CoroutineScope 延迟状态更新
                                selectedItems.clear()
                                selectedItems.addAll(conversation.messageNodes.map { it.id }
                                    .subList(0, conversation.messageNodes.indexOf(node) + 1))
                            },
                            onUpdate = {
                                onUpdateMessage(it)
                            },
                            isFavorite = node.isFavorite,
                            onToggleFavorite = {
                                onToggleFavorite?.invoke(node)
                            },
                            onTranslate = onTranslate,
                            onClearTranslation = onClearTranslation,
                            onToolApproval = onToolApproval,
                            onToolAnswer = onToolAnswer,
                            onRerunTool = onRerunTool,
                            lastMessage = node.id == lastMessageNodeId,
                        )
                    }
                    if (slotActionsReady && messageSlots.isNotEmpty()) {
                        val visible = messageSlots.filter { slot ->
                            slot.spec.allMessages || node.id == lastMessageNodeId
                        }
                        if (visible.isNotEmpty()) {
                            // 同样的理由：流式生成时消息正文每个 token 都在变，参数必须在
                            // 调用时刻才组装，否则整张卡片会跟着每个 token 重组。
                            val latestMessage = rememberUpdatedState(group.displayMessage)
                            val slotArgsProvider = remember(conversation.id, node.id) {
                                {
                                    val message = latestMessage.value
                                    buildJsonObject {
                                        put("conversation_id", conversation.id.toString())
                                        put("message_id", node.id.toString())
                                        put("role", message.role.name.lowercase())
                                        put("text", message.toText().take(4_000))
                                    }.toString()
                                }
                            }
                            PluginSlots(
                                slots = visible,
                                argsProvider = slotArgsProvider,
                                onInsert = { text -> slotInsert?.invoke(text) },
                                onSend = { text -> slotSend?.invoke(text) },
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            if (!loading && assistant?.allowConversationSystemPrompt == true && onConversationSystemPromptChange != null) {
                item(key = "ConversationSystemPrompt") {
                    ConversationSystemPromptButton(
                        customSystemPrompt = conversation.customSystemPrompt,
                        onSystemPromptChange = onConversationSystemPromptChange,
                    )
                }
            }

            if (loading) {
                item(LoadingIndicatorKey) {
                    // Same wallpaper test as the message's usage line: plate only over a photo.
                    val photoShown = chatPhotoShown(
                        effectiveBackground(
                            darkTheme = LocalDarkMode.current,
                            background = assistant?.background,
                            darkBackground = assistant?.darkBackground,
                            lightBackground = assistant?.lightBackground,
                            mode = assistant?.backgroundMode ?: AssistantBackgroundMode.AUTO,
                        ),
                        assistant?.useGradientBackground == true,
                    )
                    ChatLoadingIndicator(
                        processingStatus = processingStatus,
                        photoShown = photoShown,
                        hazeState = hazeState,
                    )
                }
            }

            // 为了能正确滚动到这
            item(ScrollBottomKey) {
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                )
            }
            }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // 回合结束提示（步数 / 时间 / 重复调用）与错误卡片共用底部这一条，
            // 提示在上、错误在下：两者不会同时出现（notice 只在成功收尾时发布），
            // 但共用 Column 能保证任何情况下都贴着底部、不重叠。
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(5f),
            ) {
                TurnNoticesDisplay(
                    notices = turnNotices,
                    onDismiss = onDismissTurnNotice,
                )
                ErrorCardsDisplay(
                    errors = errors,
                    onDismissError = onDismissError,
                    onClearAllErrors = onClearAllErrors,
                )
            }

            // 完成选择
            AnimatedVisibility(
                visible = selecting,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -(48).dp),
                enter = slideInVertically(
                    initialOffsetY = { it * 2 },
                ),
                exit = slideOutVertically(
                    targetOffsetY = { it * 2 },
                ),
            ) {
                HorizontalFloatingToolbar(
                    expanded = true,
                ) {
                    Tooltip(
                        tooltip = {
                            Text(stringResource(R.string.chat_list_clear_selection))
                        }
                    ) {
                        IconButton(
                            onClick = {
                                selecting = false
                                selectedItems.clear()
                            }
                        ) {
                            Icon(
                                HugeIcons.Cancel01,
                                stringResource(R.string.chat_list_clear_selection),
                            )
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text(stringResource(R.string.chat_list_select_all))
                        }
                    ) {
                        IconButton(
                            onClick = {
                                if (selectedItems.isNotEmpty()) {
                                    selectedItems.clear()
                                } else {
                                    selectedItems.addAll(conversation.messageNodes.map { it.id })
                                }
                            }
                        ) {
                            Icon(
                                HugeIcons.CursorPointer01,
                                stringResource(R.string.chat_list_select_all),
                            )
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text(stringResource(R.string.confirm))
                        }
                    ) {
                        FilledIconButton(
                            onClick = {
                                selecting = false
                                val messages = conversation.messageNodes.filter { it.id in selectedItems }
                                if (messages.isNotEmpty()) {
                                    showExportSheet = true
                                }
                            }
                        ) {
                            Icon(HugeIcons.Tick01, stringResource(R.string.confirm))
                        }
                    }
                }
            }

            // 导出对话框
            ChatExportSheet(
                visible = showExportSheet,
                onDismissRequest = {
                    showExportSheet = false
                    selectedItems.clear()
                },
                conversation = conversation,
                selectedMessages = conversation.messageNodes.filter { it.id in selectedItems }
                    .map { it.currentMessage }
            )

            val captureProgress = LocalScrollCaptureInProgress.current

            // 消息快速跳转
            MessageJumper(
                show = isRecentScroll && !state.isScrollInProgress && settings.displaySetting.showMessageJumper && !captureProgress,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
                state = state
            )

            // Suggestion
            if (conversation.chatSuggestions.isNotEmpty() && !captureProgress) {
                ChatSuggestionsRow(
                    conversation = conversation,
                    onClickSuggestion = onClickSuggestion,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }
}

/**
 * 提取包含搜索词的文本片段，确保匹配词在开头可见
 */
private fun extractMatchingSnippet(
    text: String,
    query: String
): String {
    if (query.isBlank()) {
        return text
    }

    val matchIndex = text.indexOf(query, ignoreCase = true)
    if (matchIndex == -1) {
        return text
    }

    // 直接从匹配词开始显示，确保匹配词在最前面
    val snippet = text.substring(matchIndex)

    // 只在前面有内容时添加省略号
    return if (matchIndex > 0) {
        "...$snippet"
    } else {
        snippet
    }
}

private fun buildHighlightedText(
    text: String,
    query: String,
    highlightColor: Color
): AnnotatedString {
    if (query.isBlank()) {
        return AnnotatedString(text)
    }

    return buildAnnotatedString {
        var startIndex = 0
        var index = text.indexOf(query, startIndex, ignoreCase = true)

        while (index >= 0) {
            // 添加高亮前的文本
            append(text.substring(startIndex, index))

            // 添加高亮文本
            withStyle(
                style = SpanStyle(
                    background = highlightColor,
                    color = Color.Black
                )
            ) {
                append(text.substring(index, index + query.length))
            }

            startIndex = index + query.length
            index = text.indexOf(query, startIndex, ignoreCase = true)
        }

        // 添加剩余文本
        if (startIndex < text.length) {
            append(text.substring(startIndex))
        }
    }
}

@Composable
private fun ChatListPreview(
    innerPadding: PaddingValues,
    conversation: Conversation,
    settings: Settings,
    hazeState: HazeState,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onJumpToMessage: (Int) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }

    // 过滤消息，同时保留原始 index 避免后续 O(n) indexOf 查找
    // Key by node-count + last-node id to avoid list-reference comparison on every recomp.
    val nodesKey = conversation.messageNodes.size.toString() +
        (conversation.messageNodes.lastOrNull()?.id?.toString() ?: "")
    val filteredMessages = remember(nodesKey, searchQuery) {
        if (searchQuery.isBlank()) {
            conversation.messageNodes.mapIndexed { index, node -> index to node }
        } else {
            conversation.messageNodes.mapIndexed { index, node -> index to node }
                .filter { (_, node) -> node.currentMessage.toText().contains(searchQuery, ignoreCase = true) }
        }
    }

    Column(
        modifier = Modifier
            .padding(top = innerPadding.calculateTopPadding())
            .fillMaxSize()
            .hazeSource(state = hazeState),
    ) {
        // 搜索框
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = { Text(stringResource(R.string.history_page_search)) },
            leadingIcon = {
                Icon(
                    imageVector = HugeIcons.Search01,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.accessibility_clear_text),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            },
            singleLine = true,
            shape = CircleShape,
            maxLines = 1,
        )

        // 消息预览
        LazyColumn(
            contentPadding = PaddingValues(16.dp) + PaddingValues(bottom = 32.dp + innerPadding.calculateBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            itemsIndexed(
                items = filteredMessages,
                key = { index, item -> item.second.id },
            ) { _, (originalIndex, node) ->
                val message = node.currentMessage
                val isUser = message.role == me.rerere.ai.core.MessageRole.USER
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (!isUser) Modifier.padding(end = 24.dp) else Modifier
                        ),
                    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Row(
                            modifier = Modifier
                                .clickable {
                                    onJumpToMessage(originalIndex)
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val highlightColor = MaterialTheme.colorScheme.tertiaryContainer
                            val highlightedText = remember(searchQuery, message) {
                                val fullText = message.toText().trim().ifBlank { "[...]" }
                                val messageText = extractMatchingSnippet(
                                    text = fullText,
                                    query = searchQuery
                                )
                                buildHighlightedText(
                                    text = messageText,
                                    query = searchQuery,
                                    highlightColor = highlightColor
                                )
                            }
                            Text(
                                text = highlightedText,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatSuggestionsRow(
    modifier: Modifier = Modifier,
    conversation: Conversation,
    onClickSuggestion: (String) -> Unit
) {
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(conversation.chatSuggestions) { suggestion ->
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable {
                        onClickSuggestion(suggestion)
                    }
                    .background(MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp))
                    .padding(vertical = 4.dp, horizontal = 8.dp),
            ) {
                Text(
                    text = suggestion,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun BoxScope.MessageJumper(
    show: Boolean,
    onLeft: Boolean,
    scope: CoroutineScope,
    state: LazyListState
) {
    AnimatedVisibility(
        visible = show,
        modifier = Modifier.align(if (onLeft) Alignment.CenterStart else Alignment.CenterEnd),
        enter = slideInHorizontally(
            initialOffsetX = { if (onLeft) -it * 2 else it * 2 },
        ),
        exit = slideOutHorizontally(
            targetOffsetX = { if (onLeft) -it * 2 else it * 2 },
        )
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                onClick = {
                    scope.launch {
                        state.scrollToItem(0)
                    }
                },
                shape = CircleShape,
                tonalElevation = 4.dp,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowUpDouble,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    scope.launch {
                        state.animateScrollToItem(
                            (state.firstVisibleItemIndex - 1).fastCoerceAtLeast(
                                0
                            )
                        )
                    }
                },
                shape = CircleShape,
                tonalElevation = 4.dp,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowUp01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    scope.launch {
                        state.animateScrollToItem(state.firstVisibleItemIndex + 1)
                    }
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    scope.launch {
                        state.scrollToItem(state.layoutInfo.totalItemsCount - 1)
                    }
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f),
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowDownDouble,
                    contentDescription = stringResource(R.string.chat_page_scroll_to_bottom),
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
        }
    }
}


