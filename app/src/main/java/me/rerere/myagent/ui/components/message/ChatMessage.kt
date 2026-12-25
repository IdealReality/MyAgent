package me.rerere.myagent.ui.components.message

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ToolApprovalState
import dev.chrisbanes.haze.HazeState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.myagent.data.trpg.auditTrpgRollClaim
import me.rerere.myagent.data.trpg.splitTrpgDialogue
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.myagent.R
import me.rerere.myagent.Screen
import me.rerere.myagent.data.datastore.ToolCallStyle
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.ui.components.message.tools.ToolResultImage
import me.rerere.myagent.data.model.AssistantAffectScope
import me.rerere.myagent.data.model.AssistantBackgroundMode
import me.rerere.myagent.data.model.MessageNode
import me.rerere.myagent.data.usage.TurnFooter
import me.rerere.myagent.data.model.replaceRegexes
import me.rerere.myagent.ui.components.richtext.MarkdownBlock
import me.rerere.myagent.ui.components.richtext.ZoomableAsyncImage
import me.rerere.myagent.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.myagent.ui.components.webview.WebViewContentCache
import me.rerere.myagent.ui.components.ui.ChainOfThought
import me.rerere.myagent.ui.components.ui.Favicon
import me.rerere.myagent.ui.context.LocalNavController
import me.rerere.myagent.ui.modifier.shimmer
import me.rerere.myagent.ui.context.LocalSettings
import me.rerere.myagent.ui.pages.chat.PHOTO_TEXT_PLATE_ALPHA
import me.rerere.myagent.ui.pages.chat.assistantTextNeedsPhotoPlate
import me.rerere.myagent.ui.pages.chat.chatPhotoShown
import me.rerere.myagent.ui.pages.chat.effectiveBackground
import me.rerere.myagent.ui.theme.LocalChatFontFamily
import me.rerere.myagent.ui.theme.Radius
import me.rerere.myagent.ui.theme.Spacing
import me.rerere.myagent.ui.theme.LocalDarkMode
import me.rerere.myagent.ui.theme.rememberChatFontFamily
import me.rerere.myagent.ui.theme.extendColors
import me.rerere.myagent.utils.JsonInstant
import me.rerere.myagent.utils.openUrl
import me.rerere.myagent.utils.urlDecode
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun ChatMessage(
    node: MessageNode,
    // Tolerant default: node.currentMessage throws when selectIndex is stale, and a default
    // argument is evaluated before the body runs, so the guard below could never catch it.
    displayMessage: UIMessage = node.messages.getOrNull(node.selectIndex)
        ?: node.messages.lastOrNull()
        ?: UIMessage.assistant(""),
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    // Whether a generation is running anywhere in this conversation, independent of
    // `loading` (which the caller narrows to this node being the last message) - see the
    // rerun-button gate in ChatMessageToolStep, which must not show while any generation
    // is in flight, not just one on this exact message.
    generationActive: Boolean = loading,
    model: Model? = null,
    assistant: Assistant? = null,
    lastMessage: Boolean = false,
    onFork: () -> Unit,
    onRegenerate: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onUpdate: (MessageNode) -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.myagent.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.myagent.service.ChatService.RerunToolResult)? = null,
    turnFooter: TurnFooter? = null,
    // Chat page haze state; the usage line blurs the wallpaper source under its pill.
    hazeState: HazeState? = null,
) {
    // node.selectIndex can be stale (e.g. after a branch/message was removed) or the
    // node can be empty; degrade to the last message, or render nothing, instead of
    // crashing with an IndexOutOfBoundsException.
    if (node.messages.isEmpty()) return
    val message = displayMessage
    val actionMessage = node.messages.getOrNull(node.selectIndex) ?: node.messages.last()
    val settings = LocalSettings.current.displaySetting
    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings)
    val textStyle = LocalTextStyle.current.copy(
        fontSize = LocalTextStyle.current.fontSize * settings.fontSizeRatio,
        lineHeight = LocalTextStyle.current.lineHeight * settings.fontSizeRatio,
        fontFamily = chatFontFamily,
        color = if (LocalDarkMode.current) MaterialTheme.colorScheme.onSurface else LocalTextStyle.current.color,
    )
    var showActionsSheet by remember { mutableStateOf(false) }
    var showSelectCopySheet by remember { mutableStateOf(false) }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (!message.parts.isEmptyUIMessage()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                ChatMessageAssistantAvatar(
                    message = message,
                    model = model,
                    assistant = assistant,
                    loading = loading,
                    modifier = Modifier.weight(1f)
                )
                ChatMessageUserAvatar(
                    message = message,
                    avatar = settings.userAvatar,
                    nickname = settings.userNickname,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        ProvideTextStyle(textStyle) {
            MessagePartsBlock(
                assistant = assistant,
                role = message.role,
                parts = message.parts,
                annotations = message.annotations,
                loading = loading,
                generationActive = generationActive,
                model = model,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onRerunTool = onRerunTool,
                onUserMessageClick = if (message.role == MessageRole.USER) onEdit else null,
            )

            message.translation?.let { translation ->
                CollapsibleTranslationText(
                    content = translation,
                    onClickCitation = {}
                )
            }
        }

        // Photo wallpaper behind this message (in-app dark mode picks the light / dark image):
        // the action row and the usage line then sit on a plate.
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

        // 被插话打断的前半保持 finishedAt == null：它“话还没说完”，不出操作栏，
        // 避免在同一个回合中间出现“这条回复已结束”的视觉断裂。
        val showActions = if (lastMessage) {
            !loading
        } else {
            message.parts.isEmptyUIMessage().not() && message.finishedAt != null
        }

        AnimatedVisibility(
            visible = showActions,
            enter = slideInVertically { it / 2 } + fadeIn(),
            exit = slideOutVertically { it / 2 } + fadeOut()
        ) {
            Column(
                modifier = Modifier.animateContentSize()
            ) {
                ChatMessageActionButtons(
                    message = actionMessage,
                    onRegenerate = onRegenerate,
                    node = node,
                    onUpdate = onUpdate,
                    onOpenActionSheet = {
                        showActionsSheet = true
                    },
                    onTranslate = onTranslate,
                    onClearTranslation = onClearTranslation,
                    photoShown = photoShown,
                    hazeState = hazeState,
                )
            }
        }

        EditedFilesList(
            parts = message.parts,
            assistant = assistant,
        )

        ProvideTextStyle(textStyle) {
            ChatMessageNerdLine(
                message = message,
                turnFooter = turnFooter,
                photoShown = photoShown,
                hazeState = hazeState,
            )
        }

    }
    if (showActionsSheet) {
        ChatMessageActionsSheet(
            message = actionMessage,
            onEdit = onEdit,
            onDelete = onDelete,
            onShare = onShare,
            onFork = onFork,
            model = model,
            onSelectAndCopy = {
                showSelectCopySheet = true
            },
            isFavorite = isFavorite,
            onToggleFavorite = onToggleFavorite,
            onWebViewPreview = {
                val textContent = message.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()
                if (textContent.isNotBlank()) {
                    val htmlContent = buildMarkdownPreviewHtml(
                        context = context,
                        markdown = textContent,
                        colorScheme = colorScheme
                    )
                    val contentId = WebViewContentCache.store(context.cacheDir, htmlContent)
                    navController.navigate(Screen.WebView(contentId = contentId))
                }
            },
            onDismissRequest = {
                showActionsSheet = false
            }
        )
    }

    if (showSelectCopySheet) {
        ChatMessageCopySheet(
            message = message,
            onDismissRequest = {
                showSelectCopySheet = false
            }
        )
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun MessagePartsBlock(
    assistant: Assistant?,
    role: MessageRole,
    model: Model?,
    parts: List<UIMessagePart>,
    annotations: List<UIMessageAnnotation>,
    loading: Boolean,
    generationActive: Boolean = loading,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.myagent.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.myagent.service.ChatService.RerunToolResult)? = null,
    onUserMessageClick: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)

    // 消息输出HapticFeedback
    val hapticFeedback = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val partsState by rememberUpdatedState(parts)

    val handleClickCitation: (String) -> Unit = remember {
        handler@{ citationId ->
            partsState.forEach { part ->
                if (part is UIMessagePart.Tool && part.toolName == "search_web" && part.isExecuted) {
                    val outputText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    val items =
                        runCatching { JsonInstant.parseToJsonElement(outputText).jsonObject["items"]?.jsonArray }.getOrNull()
                            ?: return@forEach
                    items.forEach { item ->
                        val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
                        val url = item.jsonObject["url"]?.jsonPrimitive?.content ?: return@forEach
                        if (citationId == id) {
                            context.openUrl(url)
                            return@handler
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(settings.displaySetting) {
        snapshotFlow { partsState }
            .debounce(50.milliseconds)
            .collect { parts ->
                if (parts.isNotEmpty() && loading && settings.displaySetting.enableMessageGenerationHapticEffect) {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                }
            }
    }

    // Render parts in original order (group thinking/tool as chain-of-thought).
    //
    // The grouping is recomputed whenever ANY part changes, not only when the list grows or its
    // tail changes. Parts mutate in place at positions that are not the tail all the time: a tool
    // result or approval lands while another tool (or the next round's reasoning) already sits
    // after it, and a text/reasoning part can still be streaming with a later part appended. A key
    // built from `size + last.hashCode()` cannot see any of those, so the message kept rendering a
    // frozen snapshot - tools that never appeared, a reply that stopped mid-sentence, a reasoning
    // card stuck on "thinking" - until something else happened to change the tail, at which point
    // everything jumped forward at once.
    //
    // `remember(parts)` compares structurally, which is cheap here: these are data classes, and
    // the bulk of a streaming part is one string whose length differs on every delta, so the
    // comparison short-circuits without walking the text.
    val foldProcessNarration = settings.displaySetting.foldProcessNarration
    val groupedParts = remember(parts, foldProcessNarration) {
        parts.groupMessageParts(foldProcessNarration = foldProcessNarration)
    }
    groupedParts.fastForEach { block ->
        when (block) {
            is MessagePartBlock.ThinkingBlock -> {
                if (block.steps.isNotEmpty()) {
                    val isReasoningOnlyBlock = block.steps.fastAll { it is ThinkingStep.ReasoningStep }
                    val toolCallStyle = settings.displaySetting.toolCallStyle
                    // Capsule drops the timeline only for a pure tool/server-tool group.
                    // Reasoning or process narration keeps the classic line and icon mask.
                    val capsuleToolOnly = toolCallStyle == ToolCallStyle.CAPSULE &&
                        block.steps.fastAll {
                            it is ThinkingStep.ToolStep || it is ThinkingStep.ServerToolStep
                        }
                    // Force-expand whenever any tool step is awaiting approval. Without
                    // this, on 3+ pending tool calls only the last 2 rows are visible
                    // and the first sits hidden behind the "show more" arrow — easy to
                    // miss when the agent is asking for the user's go-ahead.
                    val hasPendingApproval = block.steps.any {
                        it is ThinkingStep.ToolStep &&
                            it.tool.approvalState is ToolApprovalState.Pending
                    }
                    ChainOfThought(
                        // 流式期间思考链每来一个 token 就长一截，animateContentSize 每帧都要
                        // 重新测量并对高度做插值，和列表自动跟随滚动抢同一帧；生成结束、
                        // 内容稳定后再恢复动画。
                        modifier = if (loading) Modifier else Modifier.animateContentSize(),
                        steps = block.steps,
                        collapsedVisibleCount = thinkingStepsCollapsedVisibleCount(
                            setting = settings.displaySetting.thinkingStepsVisibleCount,
                            isStreamingTail = loading && block === groupedParts.lastOrNull(),
                        ),
                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                        forceExpanded = hasPendingApproval,
                        // 排版跟随 moxw：思考/工具活动默认压成一行「N 步 · 最新动作」，
                        // 而不是尾部留两步可见——后者在长回合里仍然占掉半屏。
                        // 有工具待审批时不压缩：那一步必须被看见。
                        compactSummary = if (hasPendingApproval) null else {
                            val latestStep = block.steps.last()
                            val latestLabel = when (latestStep) {
                                is ThinkingStep.ReasoningStep ->
                                    latestStep.reasoning.reasoning.trim().lineSequence().firstOrNull().orEmpty()
                                is ThinkingStep.ToolStep -> latestStep.tool.toolName
                                is ThinkingStep.ServerToolStep -> latestStep.tool.toolName
                                is ThinkingStep.NarrationStep ->
                                    latestStep.text.text.trim().lineSequence().firstOrNull().orEmpty()
                            }.ifBlank { "…" }
                            stringResource(
                                R.string.chain_of_thought_compact_summary,
                                block.steps.size,
                                latestLabel,
                            )
                        },
                        showTimeline = !capsuleToolOnly,
                        maskIcons = !capsuleToolOnly,
                        shape = RoundedCornerShape(if (capsuleToolOnly) 20.dp else 16.dp),
                        toolCallStyle = toolCallStyle,
                        cardColors = CardDefaults.cardColors(
                            containerColor = if (capsuleToolOnly) {
                                MaterialTheme.colorScheme.surfaceContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            }.copy(alpha = settings.displaySetting.bubbleOpacity),
                        ),
                    ) { step ->
                        when (step) {
                            is ThinkingStep.ReasoningStep -> {
                                key(step.reasoning.createdAt) {
                                    ChatMessageReasoningStep(
                                        reasoning = step.reasoning,
                                        model = model,
                                        assistant = assistant,
                                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                    )
                                }
                            }

                            is ThinkingStep.ToolStep -> {
                                key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                    Column {
                                        ChatMessageToolStep(
                                            tool = step.tool,
                                            loading = loading && !step.tool.isExecuted,
                                            generationActive = generationActive,
                                            onToolApproval = onToolApproval,
                                            onToolAnswer = onToolAnswer,
                                            onRerunTool = onRerunTool,
                                            collapseInlineOutput = shellInlineOutputShouldCollapse(parts, step.tool),
                                        )
                                        // 工具产出的图片：留在思考链内，跟在这一步后面。
                                        // show_image / take_screenshot / 生图工具都走这里。
                                        // 既不塞进工具卡内部，也不再铺到正文流。
                                        step.tool.output
                                            .filterIsInstance<UIMessagePart.Image>()
                                            .forEachIndexed { imageIndex, image ->
                                                key("tool-image-$imageIndex") {
                                                    ToolResultImage(
                                                        url = image.url,
                                                        modifier = Modifier
                                                            .padding(top = 8.dp)
                                                            .fillMaxWidth()
                                                            .clip(RoundedCornerShape(14.dp)),
                                                    )
                                                }
                                            }
                                    }
                                }
                            }

                            is ThinkingStep.ServerToolStep -> {
                                key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                    ChatMessageServerToolStep(tool = step.tool)
                                }
                            }

                            is ThinkingStep.NarrationStep -> {
                                key("narration-${step.index}") {
                                    ChatMessageNarrationStep(
                                        text = step.text,
                                        assistant = assistant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            is MessagePartBlock.ContentBlock -> key(block.index) {
                when (val part = block.part) {
                    // 画布这类工具的结果不进思考链，直接在正文流里铺开：
                    // 没有折叠步骤、没有卡片外壳，跟互动页面一样当场可操作。
                    // 哪些工具走这条路见 [INLINE_BODY_TOOL_NAMES]。
                    is UIMessagePart.Tool -> {
                        if (part.toolName in INLINE_BODY_TOOL_NAMES) {
                            InlineBodyToolBlock(tool = part)
                        }
                    }

                    is UIMessagePart.Text -> {
                        // A Text part may carry a `myagent.webview` metadata block
                        // emitted by a JS skill. When present we render a tap-to-open
                        // card that routes into BrowserActivity instead of the standard
                        // markdown ("browser as the viewer"). The card returns true on
                        // render so we skip the markdown branch. Only consider for
                        // non-user messages: user messages don't carry this metadata.
                        val renderedAsWebviewCard =
                            role != MessageRole.USER && SkillWebviewCardOrNull(part)
                        // 插话卡片：合并渲染（AutoCompactionMessageGroup）把用户插话转成
                        // 带 `myagent.interjection` 标记的 Text part，这里画成内嵌卡片，
                        // 让前后两段 assistant 在视觉上是同一条连续消息。
                        val renderedAsInterjection =
                            !renderedAsWebviewCard && role != MessageRole.USER && InterjectionCard(part)
                        // 跑团助手：把 `**名字**：台词` 拆成多个角色块。日常助手不启用，
                        // 所以普通的 `**粗体**：说明` 不会被误认成台词。
                        // 正则变换每个可重组周期都跑一遍纯属浪费：文本与助手正则没变就复用上次结果。
                        // 长消息 + 多条正则时这一步是可观的纯 CPU 开销，而它只在正文文本变化时才需要重算。
                        val messageText = remember(part.text, assistant?.id, assistant?.regexes) {
                            part.text.replaceRegexes(
                                assistant = assistant,
                                scope = AssistantAffectScope.ASSISTANT,
                                visual = true,
                            )
                        }
                        // 流式中不拆台词、不审计：`**名字**：` 还没写完时拆分会抖动，
                        // 骰值审计也要等消息落定才有意义。
                        val dialogueBlocks = remember(messageText, assistant?.trpgStateInjection, loading) {
                            if (!loading && assistant?.trpgStateInjection == true) {
                                splitTrpgDialogue(messageText)
                            } else {
                                null
                            }
                        }
                        val rollAuditNotice = remember(messageText, parts, assistant?.trpgStateInjection, loading) {
                            if (!loading && assistant?.trpgStateInjection == true) {
                                auditTrpgRollClaim(
                                    text = messageText,
                                    hasDiceToolResult = parts.any { part ->
                                        part is UIMessagePart.Tool &&
                                            part.toolName == "trpg_dice" &&
                                            part.isExecuted
                                    },
                                )
                            } else {
                                null
                            }
                        }
                        val renderBody: @Composable (Modifier) -> Unit = { bodyModifier ->
                            Column(modifier = bodyModifier) {
                                if (dialogueBlocks != null) {
                                    TrpgDialogue(
                                        blocks = dialogueBlocks,
                                        onClickCitation = handleClickCitation,
                                    )
                                } else {
                                    MarkdownBlock(
                                        content = messageText,
                                        onClickCitation = handleClickCitation,
                                    )
                                }
                                rollAuditNotice?.let { notice ->
                                    Text(
                                        text = "⚠ $notice",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 6.dp),
                                    )
                                }
                            }
                        }
                        val textContent = @Composable {
                            if (role == MessageRole.USER) {
                                // Long pasted prompts collapse to a preview. The chevron
                                // expands in place; tapping the bubble still edits.
                                UserMessageBubble(
                                    text = part.text.replaceRegexes(
                                        assistant = assistant,
                                        scope = AssistantAffectScope.USER,
                                        visual = true,
                                    ),
                                    bubbleColor = MaterialTheme.colorScheme.primaryContainer.copy(
                                        alpha = settings.displaySetting.bubbleOpacity,
                                    ),
                                    onClick = { onUserMessageClick?.invoke() },
                                    onClickCitation = handleClickCitation,
                                )
                            } else {
                                // Light theme no longer fogs the photo, so bare onSurface text
                                // would sit on the picture. A plate stands in for the veil.
                                // A user-enabled bubble already is that plate.
                                val onPhoto = assistantTextNeedsPhotoPlate(
                                    darkTheme = LocalDarkMode.current,
                                    photoShown = chatPhotoShown(
                                        effectiveBackground(
                                            darkTheme = LocalDarkMode.current,
                                            background = assistant?.background,
                                            darkBackground = assistant?.darkBackground,
                                            lightBackground = assistant?.lightBackground,
                                            mode = assistant?.backgroundMode ?: AssistantBackgroundMode.AUTO,
                                        ),
                                        assistant?.useGradientBackground == true,
                                    ),
                                    showAssistantBubble = settings.displaySetting.showAssistantBubble,
                                )
                                if (settings.displaySetting.showAssistantBubble || onPhoto) {
                                    Surface(
                                        // 流式期间关掉高度动画：内容每个 token 都在长，
                                        // 动画每帧都要重测+插值，和自动跟随滚动抢帧。
                                        modifier = if (loading) Modifier else Modifier.animateContentSize(),
                                        shape = RoundedCornerShape(16.dp),
                                        color = if (settings.displaySetting.showAssistantBubble) {
                                            MaterialTheme.colorScheme.surfaceContainerHigh.copy(
                                                alpha = settings.displaySetting.bubbleOpacity,
                                            )
                                        } else {
                                            MaterialTheme.colorScheme.surface.copy(alpha = PHOTO_TEXT_PLATE_ALPHA)
                                        },
                                    ) {
                                        Column(modifier = Modifier.padding(8.dp)) {
                                            renderBody(Modifier)
                                        }
                                    }
                                } else {
                                    // 同上：流式中不做高度动画，结束后恢复。
                                    renderBody(if (loading) Modifier else Modifier.animateContentSize())
                                }
                            }
                        }

                        // 流式生成期间不启用 SelectionContainer：Markdown 在不断重渲染，
                        // 内部可选择的 Text 会频繁注册/注销，与 Compose 选择工具栏在绘制阶段
                        // 对 selectable 列表的排序产生并发修改，导致 ConcurrentModificationException。
                        // 生成结束后内容稳定，再启用文本选择。
                        if (!renderedAsWebviewCard && !renderedAsInterjection) {
                            if (loading) {
                                textContent()
                            } else {
                                SelectionContainer {
                                    textContent()
                                }
                            }
                        }
                    }

                    is UIMessagePart.Video -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                                Icon(HugeIcons.Video01, null)
                            }
                        }
                    }

                    is UIMessagePart.Audio -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.MusicNote03,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    is UIMessagePart.Image -> {
                        val isImageLoading =
                            part.url.isBlank() || part.url.matches(Regex("^data:image/[^;]*;base64,\\s*$"))
                        if (isImageLoading) {
                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .shimmer(isLoading = true)
                            )
                        } else {
                            ZoomableAsyncImage(
                                model = part.url,
                                contentDescription = null,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.medium)
                                    .height(72.dp)
                            )
                        }
                    }

                    is UIMessagePart.Document -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    when (part.mime) {
                                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                                            Icon(
                                                painter = painterResource(R.drawable.docx),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        "application/pdf" -> {
                                            Icon(
                                                painter = painterResource(R.drawable.pdf),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        else -> {
                                            Icon(
                                                imageVector = HugeIcons.File02,
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }

                                    Text(
                                        text = part.fileName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 200.dp)
                                    )
                                }
                            }
                        }
                    }

                    else -> {
                        // Skip unknown part types (e.g., deprecated ToolCall, ToolResult, Search)
                    }
                }
            }
        }
    }

    // Annotations (always rendered at the end)
    if (annotations.isNotEmpty()) {
        Column(
            modifier = Modifier.animateContentSize(),
        ) {
            var expand by remember { mutableStateOf(false) }
            if (expand) {
                ProvideTextStyle(
                    MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.extendColors.gray8.copy(alpha = 0.65f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .drawWithContent {
                                drawContent()
                                drawRoundRect(
                                    color = contentColor.copy(alpha = 0.2f),
                                    size = Size(width = 10f, height = size.height),
                                )
                            }
                            .padding(start = 16.dp)
                            .padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        annotations.fastForEachIndexed { index, annotation ->
                            when (annotation) {
                                is UIMessageAnnotation.UrlCitation -> {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                        Text(
                                            text = buildAnnotatedString {
                                                append("${index + 1}. ")
                                                withLink(LinkAnnotation.Url(annotation.url)) {
                                                    append(annotation.title.urlDecode())
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            TextButton(
                onClick = {
                    expand = !expand
                }
            ) {
                Text(stringResource(R.string.citations_count, annotations.size))
            }
        }
    }
}

@Composable
private fun UserMessageBubble(
    text: String,
    bubbleColor: Color,
    onClick: () -> Unit,
    onClickCitation: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var showToggle by remember(text) { mutableStateOf(UserMessageCollapse.likelyOverflows(text)) }
    val limitPx = with(LocalDensity.current) { UserMessageCollapse.LIMIT_DP.dp.roundToPx() }
    val collapsed = showToggle && !expanded
    Surface(
        modifier = Modifier.animateContentSize(),
        // 排版跟随 moxw：不对称圆角——朝着说话人的那个角收紧（6dp），其余三角 18dp。
        // 四角一律 16dp 时，一屏上下十几个气泡排下来像一排胶囊，看不出谁在说话；
        // 收紧的那个角就是一个不占地方的「尾巴」。
        shape = RoundedCornerShape(
            topStart = Radius.card + 2.dp,
            topEnd = Radius.card + 2.dp,
            bottomEnd = Radius.chip - 2.dp,
            bottomStart = Radius.card + 2.dp,
        ),
        color = bubbleColor,
        // 用户气泡是唯一带底色的消息块，用一条极淡描边把它「钉」在纸面上：
        // primaryContainer 在浅色主题下只比背景深一点，没有边界时会显得发灰。
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
        ),
        onClick = onClick,
    ) {
        Column(modifier = Modifier.padding(horizontal = Spacing.md + 2.dp, vertical = Spacing.sm + 2.dp)) {
            Box(
                modifier = Modifier
                    .clipToBounds()
                    .then(
                        if (collapsed) {
                            Modifier
                                // Offscreen, or DstIn punches through the bubble color.
                                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                                .drawWithContent {
                                    drawContent()
                                    val fade = 28.dp.toPx()
                                    if (size.height > fade) {
                                        val stop = (size.height - fade) / size.height
                                        drawRect(
                                            brush = Brush.verticalGradient(
                                                0f to Color.Black,
                                                stop to Color.Black,
                                                1f to Color.Transparent,
                                            ),
                                            blendMode = BlendMode.DstIn,
                                        )
                                    }
                                }
                        } else {
                            Modifier
                        }
                    )
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(
                            constraints.copy(maxHeight = Constraints.Infinity),
                        )
                        val decision = UserMessageCollapse.layout(
                            fullHeightPx = placeable.height,
                            limitPx = limitPx,
                            expanded = expanded,
                        )
                        if (showToggle != decision.showToggle) showToggle = decision.showToggle
                        layout(placeable.width, decision.heightPx) {
                            placeable.place(0, 0)
                        }
                    },
            ) {
                MarkdownBlock(
                    content = text,
                    onClickCitation = onClickCitation,
                )
            }
            if (showToggle) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Surface(
                        onClick = { expanded = !expanded },
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface,
                        shadowElevation = 1.dp,
                        modifier = Modifier.size(30.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                contentDescription = stringResource(
                                    if (expanded) R.string.chat_message_collapse else R.string.chat_message_expand,
                                ),
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Interjection card: a user interjection sandwiched between two assistant halves is turned into a
 * Text part tagged with `myagent.interjection`, so the two halves read as one continuous message.
 *
 * Attachments are NOT flattened into placeholder text any more: the image URLs ride in metadata
 * and are drawn as thumbnails once the card is expanded from its chevron.
 */
@Composable
internal fun InterjectionCard(
    part: UIMessagePart.Text,
    modifier: Modifier = Modifier,
): Boolean {
    val metadata = part.metadata ?: return false
    if (metadata["myagent.interjection"]?.jsonPrimitive?.booleanOrNull != true) return false
    val images = remember(metadata) {
        metadata["myagent.interjection.images"]
            ?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            .orEmpty()
    }
    // Only offer the chevron when there is something to reveal.
    val collapsible = images.isNotEmpty() || part.text.length > INTERJECTION_COLLAPSED_CHARS
    var expanded by rememberSaveable(part.text) { mutableStateOf(!collapsible) }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.chat_interjection_label),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                if (collapsible) {
                    Icon(
                        imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(start = 6.dp)
                            .size(16.dp)
                            .clickable { expanded = !expanded },
                    )
                }
            }
            if (part.text.isNotBlank()) {
                Text(
                    text = part.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (expanded) {
                images.forEach { url ->
                    ZoomableAsyncImage(
                        model = url,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .height(96.dp),
                    )
                }
            }
        }
    }
    return true
}

private const val INTERJECTION_COLLAPSED_CHARS = 80
