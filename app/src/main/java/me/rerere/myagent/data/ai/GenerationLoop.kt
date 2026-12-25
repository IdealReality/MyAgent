package me.rerere.myagent.data.ai

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import me.rerere.myagent.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import me.rerere.myagent.service.AgentOverlay
import me.rerere.myagent.service.RikkaAccessibilityService
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ResponseStreamErrorException
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.limitContext
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.isAdmissionTimeout
import me.rerere.ai.util.redactSecrets
import me.rerere.myagent.data.repository.ConversationRepository
import me.rerere.myagent.data.agentrun.RecoveryNoteDelivery
import me.rerere.myagent.data.ai.limits.ConversationReasoningOverrides
import me.rerere.myagent.data.ai.tools.ConversationInjections
import me.rerere.myagent.data.ai.tools.assistantConfigPromptHint
import me.rerere.myagent.data.ai.transformers.InputMessageTransformer
import me.rerere.myagent.data.ai.transformers.MessageTransformer
import me.rerere.myagent.data.ai.transformers.OutputMessageTransformer
import me.rerere.myagent.data.files.FileFolders
import me.rerere.myagent.data.ai.transformers.onGenerationFinish
import me.rerere.myagent.data.ai.transformers.transforms
import me.rerere.myagent.data.ai.transformers.visualTransforms
import me.rerere.myagent.data.ai.limits.ToolRuntimeLimits
import me.rerere.myagent.data.ai.tools.ToolExecutionRetryPolicy
import me.rerere.myagent.data.ai.tools.truncateToolResult
import me.rerere.myagent.data.memory.ToolOutputPool
import me.rerere.myagent.data.datastore.NetworkSetting
import me.rerere.myagent.data.datastore.Settings
import me.rerere.myagent.data.datastore.findProvider
import me.rerere.myagent.data.model.Assistant
import java.io.File
import java.io.IOException
import kotlin.time.Clock
import kotlin.uuid.Uuid
import me.rerere.myagent.data.usage.UsageCallContext
import me.rerere.myagent.data.usage.UsageRunContexts
import me.rerere.myagent.data.usage.UsagePurpose

private const val TAG = "GenerationHandler"
/**
 * Budget used when the caller has no assistant-level setting to consult.
 *
 * Same value as `DEFAULT_TOOL_RESULT_MAX_TOKENS`, duplicated here as a compile-time constant so
 * this hot path does not reach across into the model package for a default. Kept in sync by
 * `GenerationLoopToolBudgetTest`.
 */
private const val FALLBACK_TOOL_RESULT_MAX_TOKENS = 8_000
private const val GENERATION_STREAM_RETRY_INITIAL_DELAY_MS = 750L
private const val GENERATION_STREAM_RETRY_MAX_DELAY_MS = 4_000L
// OpenRouter admission-control 429 (upstream 3a6ee1224, #2477): 5s、15s、30s，有 Retry-After 优先用它（上限 60s）
private val ADMISSION_RETRY_DELAYS_MS = listOf(5_000L, 15_000L, 30_000L)
private const val ADMISSION_RETRY_MAX_RETRY_AFTER_MS = 60_000L

/**
 * Upper bound for both stream-silence watchdogs, in seconds. Its only job is to keep a hand-typed
 * setting sane; the values themselves are user-configurable (Settings -> Network), defaulting to
 * 120s each. Kept in [NetworkSetting] so the settings screen clamps to the same number the
 * generation loop does.
 */
private const val STREAM_SILENCE_MAX_SECONDS = NetworkSetting.MAX_WATCHDOG_SECONDS

/**
 * U3 — how many times a mid-stream break is patched by asking the model to continue from the text
 * it had already produced, before falling back to restarting the whole reply.
 */
private const val MAX_STREAM_CONTINUATIONS = 2

/**
 * How many times a reply that ended NORMALLY but hit the provider's output cap
 * (`finish_reason = length` / `max_tokens` / `incomplete`) is continued. Deliberately a
 * separate budget from [MAX_STREAM_CONTINUATIONS]: truncation is a routine, expected end of a
 * long answer, while a transport break is an incident — sharing one counter would let a long
 * document eat the recovery budget it may still need.
 */
private const val MAX_TRUNCATION_CONTINUATIONS = 2

/**
 * U3 — the synthetic user turn appended to a continuation request. It is sent to the provider but
 * never written back into the visible conversation, so the user only sees the streamed continuation
 * text (which merges into the same assistant message).
 */
internal const val CONTINUATION_INSTRUCTION =
    "Your previous reply was cut off by a network error. Continue it from exactly where it " +
        "stopped. Do not repeat anything you already wrote, do not restate the question, and do " +
        "not start over — just keep going to a natural end."

/**
 * The synthetic user turn for "the user hand-edited the last assistant reply and asked to redo
 * what follows". Deliberately a different instruction from [CONTINUATION_INSTRUCTION]: nothing
 * broke, the edited text is final, and the model must write the *next* assistant message rather
 * than re-answer the turn or rewrite the edit.
 */
internal const val EDITED_ASSISTANT_CONTINUATION_INSTRUCTION =
    "The previous assistant message was edited by the user and is now final. Continue the " +
        "conversation from it: write what comes next. Do not repeat or paraphrase the edited " +
        "message, do not restate the question, and do not start the answer over."

/**
 * How the next request relates to a trailing ASSISTANT message in the history.
 *
 * Two continuation shapes need two different instructions *and* two different merge targets, so
 * they cannot share one boolean:
 *  - [ResumeInterrupted]: the stream broke mid-reply. The model keeps writing the SAME message
 *    (the text continues in the same bubble, so the user sees one answer, not two).
 *  - [ContinueEditedAssistant]: the user hand-edited that finished reply and asked to redo what
 *    follows. The model's output is a NEW assistant message — a new node — and the edited text
 *    must survive byte-for-byte. Without the distinction the stream handler merges into the last
 *    assistant message (its documented behaviour) and silently overwrites the user's edit.
 */
enum class AssistantContinuation {
    None,
    ResumeInterrupted,
    ContinueEditedAssistant,
}

private val USER_CANCELLATION_MARKERS = listOf(
    "canceled by user",
    "cancelled by user",
    "user_canceled",
    "user_cancelled",
)

// A deterministic 4xx will not succeed on retry, so retrying it just burns quota and delay for
// an outcome that was never going to change. These four are the exceptions: they signal a
// transient condition (timeout, conflict, precondition, rate limit) rather than a request that
// is permanently invalid.
private val RETRYABLE_4XX_STATUS_CODES = setOf(408, 409, 425, 429)

private fun isCancellationFailure(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }
        .take(8)
        .any { cause ->
            cause is CancellationException ||
                USER_CANCELLATION_MARKERS.any { marker ->
                    cause.message?.contains(marker, ignoreCase = true) == true
                }
        }

/**
 * A clean stream close only signals a transport failure worth retrying when NOTHING was ever
 * received. If at least one chunk arrived but none of them yielded parseable parts (e.g. every
 * part shape was unrecognized), that is a permanent condition - retrying the whole generation
 * cannot help, so the caller should log it and let the generation end normally instead of
 * synthesizing a retryable failure.
 */
internal fun shouldReportEmptyGenerationStream(receivedAnyChunk: Boolean): Boolean =
    !receivedAnyChunk

internal fun shouldRetryGenerationStreamFailure(
    failure: Throwable,
    retryAttempt: Long,
    maxRetries: Int,
    receivedMeaningfulOutput: Boolean,
): Boolean {
    if (receivedMeaningfulOutput || retryAttempt >= maxRetries.coerceAtLeast(0).toLong()) {
        return false
    }
    // OpenRouter 没来得及核实余额时的 429：请求没发给模型，等一会儿再试是上游明确的语义
    if (failure.isAdmissionRetryable()) {
        return true
    }
    if (failure is ResponseStreamErrorException || isContextLimitFailure(failure)) {
        return false
    }
    if (isNonRetryableClientError(failure)) {
        return false
    }
    if (isQuotaExhaustedFailure(failure)) {
        return false
    }
    // Retry provider, parsing, and local processing failures alike. Cancellation is kept
    // out of the retry loop so stop-generation and parent-scope cancellation propagate.
    return !isCancellationFailure(failure)
}

/**
 * U3 — should a stream that broke AFTER the model had already written something be CONTINUED,
 * i.e. re-issued with the partial text and an instruction to keep going, instead of being handed
 * to the caller as a truncated reply?
 *
 * This is deliberately the mirror image of [shouldRetryGenerationStreamFailure]: that one refuses
 * to retry once output has arrived (a fresh retry would regenerate and duplicate text), while this
 * one only fires once output HAS arrived. The permanent conditions — an explicit response-stream
 * error, a context-limit failure, an exhausted quota, and a deterministic non-retryable 4xx — stay
 * non-continuable, because asking the model again cannot fix any of them.
 */
internal fun shouldContinueGenerationStream(
    failure: Throwable,
    receivedMeaningfulOutput: Boolean,
    continuationsUsed: Int,
    maxContinuations: Int = MAX_STREAM_CONTINUATIONS,
): Boolean {
    if (!receivedMeaningfulOutput) return false
    if (continuationsUsed >= maxContinuations.coerceAtLeast(0)) return false
    if (isCancellationFailure(failure)) return false
    if (failure is ResponseStreamErrorException || isContextLimitFailure(failure)) return false
    if (isNonRetryableClientError(failure)) return false
    if (isQuotaExhaustedFailure(failure)) return false
    return true
}

/**
 * Provider-agnostic test for "the reply ended because it ran out of output budget" rather than
 * because it was finished. Every provider spells it differently — OpenAI `length`, Anthropic
 * `max_tokens`, Gemini `MAX_TOKENS`, some gateways `incomplete` — so the check is a
 * case-insensitive substring match on all three families. Matching all spellings is deliberate:
 * missing a truncation is silent (the user reads a half answer and thinks it ended), while
 * matching one extra time costs a single continuation request.
 */
internal fun isTruncatedFinishReason(reason: String?): Boolean {
    val normalized = reason?.lowercase() ?: return false
    return "length" in normalized ||
        "max_token" in normalized ||
        "incomplete" in normalized
}

/**
 * Should a reply that ended normally with [finishReason] be continued instead of handed back?
 *
 * Unlike [shouldContinueGenerationStream] this is reached on the success path: there is no
 * failure to classify, only a finish reason plus the fact that text was actually produced.
 * A reply that produced nothing is left to the existing failure/retry paths — continuing from an
 * empty partial has nothing to anchor on.
 */
internal fun shouldContinueTruncatedReply(
    finishReason: String?,
    receivedMeaningfulOutput: Boolean,
    continuationsUsed: Int,
    maxContinuations: Int = MAX_TRUNCATION_CONTINUATIONS,
): Boolean {
    if (!receivedMeaningfulOutput) return false
    if (continuationsUsed >= maxContinuations.coerceAtLeast(0)) return false
    return isTruncatedFinishReason(finishReason)
}

/**
 * Can [partial] seed a TRUNCATION continuation?
 *
 * Stricter than [canContinueFromPartial]: a truncated reply that ended with a tool call must be
 * left to the tool loop (the next step executes the tool), not continued as text. A completed
 * tool call is a [UIMessagePart.Tool], not the half-streamed [UIMessagePart.ToolCall] that the
 * transport-break check already excludes — so the check has to name both.
 */
internal fun canContinueTruncatedPartial(partial: UIMessage?): Boolean {
    if (!canContinueFromPartial(partial)) return false
    return partial!!.parts.none { it is UIMessagePart.Tool || it is UIMessagePart.ToolCall }
}

/**
 * U3 — can [partial] (the assistant message a broken stream left behind) seed a continuation
 * request? Only plain text is safe to continue: re-sending an assistant turn that holds a
 * half-streamed tool call would produce a request with a dangling tool call and no matching
 * result, which several providers reject outright.
 */
internal fun canContinueFromPartial(partial: UIMessage?): Boolean =
    partial != null &&
        partial.role == MessageRole.ASSISTANT &&
        partial.parts.none { it is UIMessagePart.ToolCall } &&
        partial.parts.any { it is UIMessagePart.Text && it.text.isNotBlank() }

/**
 * U3 — the request messages for a continuation attempt: the original system + context, then the
 * partial assistant turn, then a synthetic user instruction to keep going. The synthetic turn is
 * deliberately NOT written back into `messages`, so the visible conversation gains only the
 * streamed continuation text — merged into the same assistant message by [StreamChunkHandler].
 */
internal fun continuationRequestMessages(
    baseRequestMessages: List<UIMessage>,
    currentMessages: List<UIMessage>,
): List<UIMessage> {
    val partial = currentMessages.lastOrNull()
        ?.takeIf { it.role == MessageRole.ASSISTANT }
        ?: return baseRequestMessages
    return baseRequestMessages +
        UIMessage(role = MessageRole.ASSISTANT, parts = partial.parts) +
        UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(CONTINUATION_INSTRUCTION)),
            isSynthetic = true,
        )
}

/**
 * U3 — the final fallback: when a continuation is not possible, or has already been tried and the
 * stream broke again, restart the whole request ONCE from the pre-stream snapshot. The partial
 * reply is discarded, so the user sees the answer regenerate rather than stop mid-sentence.
 * [receivedMeaningfulOutput] here is the loop-wide flag, so this still fires when a continuation
 * attempt itself died before writing a single chunk.
 */
internal fun shouldRestartGenerationStreamAfterPartial(
    failure: Throwable,
    receivedMeaningfulOutput: Boolean,
    alreadyRestarted: Boolean,
): Boolean {
    if (!receivedMeaningfulOutput || alreadyRestarted) return false
    if (isCancellationFailure(failure)) return false
    if (failure is ResponseStreamErrorException || isContextLimitFailure(failure)) return false
    if (isNonRetryableClientError(failure)) return false
    if (isQuotaExhaustedFailure(failure)) return false
    return true
}

/**
 * U3 — the "we lost the connection, keeping your reply going" note shown in the chat's status line
 * while a continuation attempt runs. Plain mirror of [retryStatusText], but for the post-output
 * case, which never carries a failure reason the user needs to read.
 */
private fun continueStatusText(
    context: Context,
    number: Int,
    max: Int,
): String = context.getString(me.rerere.myagent.R.string.chat_page_continuing, number, max)

/**
 * Status line while continuing a reply the provider cut off at its output cap. Kept separate from
 * [continueStatusText] because "connection lost" would be a lie here: the transport was fine, the
 * model simply ran out of output budget.
 */
private fun truncatedContinueStatusText(
    context: Context,
    number: Int,
    max: Int,
): String = context.getString(
    me.rerere.myagent.R.string.chat_page_continuing_truncated,
    number,
    max,
)

// A 4xx other than the RETRYABLE_4XX_STATUS_CODES exceptions is deterministic: the same
// request will fail the same way on every retry. 5xx and failures with no known status code
// (most providers don't attach one) keep the existing retry behaviour.
private fun isNonRetryableClientError(failure: Throwable): Boolean {
    val statusCode = generateSequence(failure) { it.cause }
        .take(8)
        .filterIsInstance<HttpException>()
        .firstOrNull()
        ?.statusCode
        ?: return false
    return statusCode in 400..499 && statusCode !in RETRYABLE_4XX_STATUS_CODES
}

// 429 is normally in RETRYABLE_4XX_STATUS_CODES because it usually signals ordinary rate
// limiting, which is worth retrying. But a 429 that also carries a RESOURCE_EXHAUSTED marker
// means the account is quota-blocked server-side (CCA returns this instantly): the same
// request will fail the same way on every retry, so retrying just burns time and requests.
private val QUOTA_EXHAUSTED_MARKERS = listOf(
    "resource exhausted",
    "resource has been exhausted",
)

private fun isQuotaExhaustedFailure(failure: Throwable): Boolean {
    if (failure.isAdmissionRetryable()) return false
    val statusCode = generateSequence(failure) { it.cause }
        .take(8)
        .filterIsInstance<HttpException>()
        .firstOrNull()
        ?.statusCode
    if (statusCode != 429) {
        return false
    }
    return generateSequence(failure) { it.cause }
        .take(8)
        .any { cause ->
            val text = (cause.message.orEmpty() + " " + cause.toString())
                .lowercase()
                .replace('_', ' ')
            QUOTA_EXHAUSTED_MARKERS.any { marker -> marker in text }
        }
}

private fun isContextLimitFailure(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }
        .take(8)
        .any { cause ->
            val text = (cause.message.orEmpty() + " " + cause.toString())
                .lowercase()
                .replace('_', ' ')
            "context length exceeded" in text ||
                "maximum context length" in text ||
                "maximum context window" in text
        }

private fun Throwable.findAdmissionTimeout(): HttpException? =
    generateSequence(this) { it.cause }
        .take(8)
        .filterIsInstance<HttpException>()
        .firstOrNull { it.isAdmissionTimeout() }

internal fun Throwable.isAdmissionRetryable(): Boolean = findAdmissionTimeout() != null

internal fun generationStreamRetryDelayMs(retryAttempt: Long, failure: Throwable? = null): Long {
    val admission = failure?.findAdmissionTimeout()
    if (admission != null) {
        val retryAfterMs = admission.retryAfter?.inWholeMilliseconds
        if (retryAfterMs != null && retryAfterMs > 0) {
            return retryAfterMs.coerceAtMost(ADMISSION_RETRY_MAX_RETRY_AFTER_MS)
        }
        val index = retryAttempt.coerceIn(0L, (ADMISSION_RETRY_DELAYS_MS.size - 1).toLong()).toInt()
        return ADMISSION_RETRY_DELAYS_MS[index]
    }
    return ((retryAttempt + 1) * GENERATION_STREAM_RETRY_INITIAL_DELAY_MS)
        .coerceAtMost(GENERATION_STREAM_RETRY_MAX_DELAY_MS)
}

private fun retryFailureReason(failure: Throwable): String =
    generateSequence(failure) { it.cause }
        .mapNotNull { it.message?.trim()?.takeIf(String::isNotBlank) }
        .firstOrNull()
        ?.replace(Regex("\\s+"), " ")
        ?.take(240)
        ?: failure.javaClass.simpleName

private fun retryStatusText(
    context: Context,
    retryNumber: Long,
    maxRetries: Int,
    failure: Throwable,
): String {
    val reason = if (failure.isAdmissionRetryable()) {
        context.getString(me.rerere.myagent.R.string.chat_generation_provider_busy)
    } else {
        retryFailureReason(failure)
    }
    return context.getString(
        me.rerere.myagent.R.string.chat_page_retrying,
        retryNumber,
        maxRetries,
        reason,
    )
}

/**
 * Poll [notifier] while a streamed reply is in flight and turn its verdict into the same
 * processing-status line the retry path already writes, so the chat can say "still working" or
 * "looks stalled" instead of counting seconds with no explanation. Never cancels anything: once
 * output has started the stream retry policy refuses to re-run the turn, so cancelling here would
 * only turn a slow-but-alive reply into a failure. See [StreamIdleNotifier].
 */
private suspend fun watchStreamIdle(
    context: Context,
    notifier: StreamIdleNotifier,
    processingStatus: MutableStateFlow<String?>,
) {
    while (currentCoroutineContext().isActive) {
        delay(StreamIdleThresholds.POLL_MS)
        when (val notice = notifier.tick()) {
            null -> Unit
            StreamIdleNotice.Clear -> processingStatus.value = null
            is StreamIdleNotice.Waiting -> processingStatus.value = context.getString(
                me.rerere.myagent.R.string.chat_stream_waiting_first_output,
                notice.idleMs / 1000,
            )
            is StreamIdleNotice.Stalled -> processingStatus.value = context.getString(
                me.rerere.myagent.R.string.chat_stream_stalled,
                notice.idleMs / 1000,
            )
        }
    }
}

private fun clearRetryStatus(processingStatus: MutableStateFlow<String?>) {
    processingStatus.value = null
}

// Marks the retry loop's "meaningful output already arrived" flag. Only chunks that carry
// actual model output (text/reasoning/tool/image content, or annotations) count - the bare
// Start/End markers and Usage/Finish bookkeeping chunks don't, mirroring the old
// choice.delta/message.parts.isNotEmpty() check against the pre-refactor chunk shape.
private fun isMeaningfulStreamChunk(chunk: StreamChunk): Boolean = when (chunk) {
    is StreamChunk.TextDelta,
    is StreamChunk.ReasoningDelta,
    is StreamChunk.ToolCallDelta,
    is StreamChunk.ImageDelta,
    is StreamChunk.ImageSnapshot,
    is StreamChunk.ServerToolStart,
    is StreamChunk.ServerToolInputDelta,
    is StreamChunk.ServerToolEnd,
    is StreamChunk.Annotations -> true
    else -> false
}

private suspend fun <T> retryGenerationTransportRequest(
    maxRetries: Int,
    onRetry: (retryNumber: Long, failure: Throwable) -> Unit = { _, _ -> },
    request: suspend () -> T,
): T {
    var retryAttempt = 0L
    while (true) {
        try {
            return request()
        } catch (failure: Throwable) {
            if (!shouldRetryGenerationStreamFailure(
                    failure = failure,
                    retryAttempt = retryAttempt,
                    maxRetries = maxRetries,
                    receivedMeaningfulOutput = false,
                )) {
                throw failure
            }
            val delayMs = generationStreamRetryDelayMs(retryAttempt, failure)
            Log.w(
                TAG,
                "generateText: retrying after failure " +
                    "(${retryAttempt + 1}/$maxRetries) in ${delayMs}ms",
                failure,
            )
            onRetry(retryAttempt + 1, failure)
            delay(delayMs)
            retryAttempt++
        }
    }
}

/**
 * Replace older tool-result `Image` parts with a small text elision so the same JPEGs
 * aren't re-encoded into base64 on every subsequent step. We keep the
 * [IMAGE_KEEP_LAST_N_TOOL_RESULTS] most-recent tool-result-bearing assistant messages
 * verbatim and elide everything older. User uploads (`role=USER`) are NEVER elided —
 * those are real input the model needs to reason over. Assistant-generated images
 * (model image-gen output) are also kept verbatim as those are visible product, not
 * intermediate reasoning state.
 */
private fun List<UIMessage>.ageOldToolImages(): List<UIMessage> {
    var toolResultsWithImagesSeen = 0
    return this.asReversed().map { msg ->
        if (msg.role == MessageRole.USER) return@map msg
        val hasImageInTool = msg.parts.any { p ->
            p is UIMessagePart.Tool && p.output.any { it is UIMessagePart.Image }
        }
        if (!hasImageInTool) return@map msg
        toolResultsWithImagesSeen++
        if (toolResultsWithImagesSeen <= IMAGE_KEEP_LAST_N_TOOL_RESULTS) return@map msg
        val newParts = msg.parts.map { part ->
            if (part is UIMessagePart.Tool) {
                val newOutput = part.output.map { o ->
                    if (o is UIMessagePart.Image) {
                        UIMessagePart.Text(
                            "[image elided — original at ${o.url}; superseded by newer screenshots]"
                        )
                    } else o
                }
                part.copy(output = newOutput)
            } else part
        }
        msg.copy(parts = newParts)
    }.asReversed()
}

@Serializable
sealed interface GenerationChunk {
    data class Messages(
        val messages: List<UIMessage>
    ) : GenerationChunk

    /**
     * Emitted once, immediately before the flow completes, when the turn stopped for a reason the
     * user needs to know about but that is NOT a failure (a failure is thrown). The payload is
     * carried out of the loop as data instead of a synthetic message: appending a notice to
     * `messages` would write it into the conversation JSON and feed it back to the model on every
     * later turn, corrupting the context for a purely UI-level fact.
     */
    data class TurnEnded(
        val reason: GenerationExitReason
    ) : GenerationChunk
}

/**
 * Why a generation turn ended without a natural finish.
 *
 * All three mean "the loop stopped before the model said it was done" — the model itself never got
 * a chance to summarise, so a silent stop reads as a model that gave up rather than a client that
 * cut it off.
 */
@Serializable
enum class GenerationExitReason {
    /** `maxSteps` was reached; the tool loop never produced a final text answer. */
    STEP_BUDGET_EXHAUSTED,

    /** The per-turn wall-clock budget ([ToolRuntimeLimits.turnBudgetMs]) was reached. */
    WALL_CLOCK_EXHAUSTED,

    /** The same tool kept repeating; the loop guard force-ended the turn. */
    LOOP_GUARD_TRIPPED,
}

private const val TAG_GH_LOOP = "GenHandlerLoop"

/**
 * If the model calls the same tool with the same exact JSON args this many times within a
 * single user turn, we refuse the next execution and inject a "loop_detected" envelope. The
 * threshold is INCLUSIVE of the prior occurrences, so a value of 3 means: first call runs,
 * second call runs, third call runs — fourth identical call is blocked. Picked low enough
 * that runaway loops can't drain the user's API tokens but high enough to allow legitimate
 * retries (a notification key going stale between read and dismiss, etc.).
 */
private const val LOOP_GUARD_REPEAT_THRESHOLD = 3

// The per-turn wall-clock budget was hardcoded here (most recently 10 min). It now lives in
// ToolRuntimeLimits.turnBudgetMs (default 30 min), user-configurable via Settings -> Model ->
// every read site below uses that holder directly.

/**
 * Max number of times the loop guard can trip in a single turn before we force-end the
 * turn entirely. Prevents the "model keeps trying different tools, each gets loop-detected"
 * pattern that produced the 27-step / 141K-token disaster: one trip means the model is
 * confused; six trips means it's not coming back.
 */
private const val MAX_LOOP_GUARD_TRIPS_PER_TURN = 6

/**
 * Number of most-recent tool-result-bearing messages whose `Image` parts are kept
 * verbatim in the prompt. Older tool-result images are replaced with a small text
 * elision so the same JPEG isn't re-encoded into base64 on every step. Without this
 * a screen-automation turn that takes 5 screenshots makes the provider re-pay
 * ~1–2MB × 5 base64 encode + upload on every subsequent step.
 *
 * 2 is the smallest value that lets the model do "look at this screenshot, decide
 * action; take new screenshot, compare" — needs both the previous and the current
 * screenshot in context. Anything older has been superseded.
 */
private const val IMAGE_KEEP_LAST_N_TOOL_RESULTS = 2

/**
 * Some read-only tools measure a real-time signal where re-calling after a TTL is
 * legitimate (battery drains, screens change, sensors update). For these, the loop guard
 * lets identical calls through if the most recent identical call is older than the TTL.
 * Without this, asking the model "what's the battery now?" after a previous reading just
 * regurgitates the stale value and the user has no idea.
 *
 * Tools NOT in this map are treated as side-effecting / idempotent-input: re-calling with
 * identical args is a loop, not a refresh. Add new freshness-sensitive tools here.
 */
private val FRESHNESS_TTL_MS_BY_TOOL: Map<String, Long> = mapOf(
    "get_battery_status" to 30_000L,
    "get_audio_info" to 30_000L,
    "get_telephony_info" to 30_000L,
    "get_wifi_info" to 30_000L,
    "get_storage_info" to 60_000L,
    "get_brightness" to 10_000L,
    "get_volume" to 10_000L,
    "get_location" to 30_000L,
    "get_time_info" to 5_000L,
    "read_sensor" to 5_000L,
    "take_screenshot" to 5_000L,
    "read_window_tree" to 5_000L,
    "list_active_notifications" to 5_000L,
    "list_jobs" to 60_000L,
)

/**
 * UI-observation tools that read screen/device state without changing it. Used by the loop
 * guard's reset rule below: when the model drives a UI it runs an act-observe cycle and
 * naturally repeats the same observation call (read_window_tree / take_screenshot with
 * identical args) after every action. Those repeats are progress, NOT a loop, so an
 * intervening ACTION (any executed tool NOT in this set) resets the observation repeat count.
 * Tools that ARE in this set do not reset each other, so a model that merely alternates
 * observers on a frozen screen still trips the guard (the token-drain case we must catch).
 *
 * This is the freshness-sensitive realtime readers plus find_node (the other pure screen
 * reader). Keep it to genuine read-only observers: wrongly adding an ACTION tool here would
 * stop it from resetting the counter and reintroduce the false-positive loop_detected.
 */
private val READ_ONLY_OBSERVATION_TOOLS: Set<String> =
    FRESHNESS_TTL_MS_BY_TOOL.keys + "find_node"

/** One prior executed tool call in the current turn, in chronological order. */
internal data class PriorToolCall(
    val toolName: String,
    val signature: String,
    val epochMs: Long,
)

internal data class LoopGuardDecision(
    val block: Boolean,
    val priorOccurrences: Int,
)

/**
 * Pure, testable loop-detection decision, extracted from [GenerationLoop.generateText] so
 * the act-observe reset and freshness-TTL rules can be unit-tested without an Android Context.
 */
internal object LoopGuard {
    fun evaluate(
        priorCalls: List<PriorToolCall>,
        toolName: String,
        signature: String,
        nowMs: Long,
        threshold: Int = LOOP_GUARD_REPEAT_THRESHOLD,
        readOnlyTools: Set<String> = READ_ONLY_OBSERVATION_TOOLS,
        freshnessTtlMs: Map<String, Long> = FRESHNESS_TTL_MS_BY_TOOL,
    ): LoopGuardDecision {
        // For observation tools, only repeats since the most recent ACTION count: acting on
        // the world is progress, so identical observations taken before it are stale for
        // loop-detection purposes. Side-effecting tools count every identical call in the
        // turn (re-sending the same message 3x is a loop regardless of what ran between).
        val relevant = if (toolName in readOnlyTools) {
            val lastActionIdx = priorCalls.indexOfLast { it.toolName !in readOnlyTools }
            if (lastActionIdx >= 0) priorCalls.subList(lastActionIdx + 1, priorCalls.size)
            else priorCalls
        } else {
            priorCalls
        }
        val matching = relevant.filter { it.signature == signature }
        val priorOccurrences = matching.size
        if (priorOccurrences < threshold) return LoopGuardDecision(false, priorOccurrences)
        // Freshness-TTL bypass: a real-time reader re-called after its TTL is a refresh, not
        // a loop; let it through so the model gets a fresh reading instead of a stale one.
        val ttl = freshnessTtlMs[toolName]
        if (ttl != null && nowMs - matching.maxOf { it.epochMs } >= ttl) {
            return LoopGuardDecision(false, priorOccurrences)
        }
        return LoopGuardDecision(true, priorOccurrences)
    }
}

/**
 * On resume after a tool-approval decision, picks every tool from the same model step that
 * should execute now: the ones the user acted on ([UIMessagePart.Tool.canResumeExecution] -
 * Approved/Denied/Answered) plus any sibling that was classified `Auto` but never got to run
 * because the step broke early on a *different*, Pending sibling (#107 - otherwise those Auto
 * tools are orphaned forever and the model never learns their results). Order matches [tools],
 * i.e. the original call order. A tool still Pending is never included. This does not change
 * [canResumeToolExecution] itself - Auto stays false there ([ToolApprovalStateTest] and the
 * top-of-loop Pending-detection both rely on that); the inclusion happens only at this resume
 * call site.
 *
 * An Auto tool with [UIMessagePart.Tool.executionStartedAt] set is excluded from the "never
 * got to run" clause even though it isn't executed: that shape means a previous attempt was
 * interrupted mid-execute (see [UIMessagePart.Tool.isInterruptedAttempt]), not that it's
 * still waiting its turn. In production the top-of-generateText replay-safety pass already
 * flips that tool to Denied before this function runs, but this pure function must not rely
 * on that ordering to avoid re-running it.
 */
internal fun resumableToolsIncludingUnexecutedAuto(
    tools: List<UIMessagePart.Tool>,
): List<UIMessagePart.Tool> = tools.filter { tool ->
    tool.canResumeExecution ||
        (tool.approvalState is ToolApprovalState.Auto && !tool.isExecuted && tool.executionStartedAt == null)
}

/**
 * 用户插话打断当前 step 的内部信号。
 *
 * **不能**继承 [CancellationException]：取消路径会把它当成用户点了停止，从而走
 * stopGeneration 的收尾逻辑，插话就变成了"结束本轮"。
 */
private class SteerInterrupt : RuntimeException("interrupted by user steer") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * 插话打断后的消息整理：最后一条 assistant 消息若没有任何内容（空文本、空推理），
 * 把 parts 清空——UI 的 isEmptyUIMessage 会跳过它，provider 也会丢弃空 assistant。
 *
 * 注意**不能** dropLast：ChatService 的 updateCurrentMessages 只更新/追加节点、从不删除，
 * 删掉一条会让后续 messages 与 messageNodes 的 index 对应整体错位（插话消息会被写进
 * 上一条 assistant 的版本列表里）。保留一个空壳节点是唯一安全的做法。
 *
 * 半截工具调用不会解析成 Tool part（StreamChunkHandler 只在 JSON 完整时产出），
 * 所以这里不需要额外过滤工具。
 */
internal fun List<UIMessage>.trimSteeredTail(): List<UIMessage> {
    val last = lastOrNull() ?: return this
    if (last.role != MessageRole.ASSISTANT) return this
    val hasContent = last.parts.any { part ->
        part !is UIMessagePart.Text || part.text.isNotBlank()
    }
    return if (hasContent) this else dropLast(1) + last.copy(parts = emptyList())
}

class GenerationLoop(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val json: Json,
    private val conversationRepo: ConversationRepository,
    private val aiLoggingManager: AILoggingManager,
    private val systemPromptBuilder: SystemPromptBuilder,
    // P2-40: plugin prompt contributions are read from the registry each turn so a plugin
    // the model wrote a moment ago is in the prompt on the next request, no restart needed.
    private val pluginRegistry: me.rerere.myagent.plugin.PluginRegistry,
    /**
     * 行为记忆（可选）：工具执行完把「做了什么」记进行为流。
     * 默认 null 让单测/其它构造点不受影响；生产由 DI 注入。
     */
    private val behaviorRecorder: me.rerere.myagent.data.behavior.BehaviorRecorder? = null,
) {
    fun generateText(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        // 记忆引擎 v1（P1）：调用方预组装的 L1 注入段（L1 摘要 + MEMORY_TOOL_HINT），
        // 由 ChatService 经 AssistantMemoryEngine.injectL1Prompt 生成；空串 = 不注入。
        // 旧 memories: List<AssistantMemory> 参数已删除（热记录停用，数据不迁移）。
        memoryPrompt: String = "",
        // 记忆引擎 v1（P4）：任务边界折叠摘要。非空时作为 request-only 合成用户消息
        // 注入到对话消息之前（existing injectedNotices 机制），不落盘、不写 compaction
        // 条目、界面不动。由 ChatService 组装请求时经 TaskBoundary.shouldFold 判定生成。
        contextDigest: String = "",
        tools: List<Tool> = emptyList(),
        // The host-tool pool for `ctx.tool(...)`: the built-in surface only. ChatService passes
        // its built-in list separately because the model surface also carries plugin tools and
        // a plugin must never be able to call another plugin. null keeps the historical
        // behaviour (the pool is exactly `tools`), which is correct for callers that never add
        // plugin tools.
        hostTools: List<Tool>? = null,
        // 2026-11-07: 每步重建工具面。	ool_open / 	ool_close 改的是激活集，但
        // 	ools 是求值一次传进来的快照，所以同一条消息内激活的 schema 要等到下一条
        // 用户消息才出现（工具面在 handleMessageComplete 构建）。传了这个 provider 之后
        // L781 每一步都会重新求值，激活当场生效。null 时行为与旧版完全一致。
        refreshTools: (suspend () -> List<Tool>)? = null,
        // Read live from the runtime holder, not captured once: the default expression is
        // evaluated per call, so a settings change takes effect on the next turn.
        maxSteps: Int = ToolRuntimeLimits.maxToolSteps,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        // Called after a tool result has been emitted and persisted, before the next model
        // request is built. The callback may return a compacted request history; the returned
        // list is request-only and does not replace the conversation's original messages.
        onAfterToolExecution: suspend (List<UIMessage>) -> List<UIMessage>? = { null },
        // Called immediately before every model request, including the request after a tool
        // result. ChatService uses this to reassert the foreground service before a background
        // continuation opens a new socket.
        onBeforeModelRequest: suspend () -> Unit = {},
        // 用户插话（steer）：生成中投递的新用户消息。hasPendingSteer 在每个 stream chunk
        // 到达时检查，用于立刻收尾当前 step；drainSteerMessages 只在即将发起模型请求前
        // 调用（见 pendingTools.isEmpty 分支），返回的消息会并入 messages 并 emit，
        // 因此既进入请求上下文，也作为真实用户消息落盘。
        hasPendingSteer: () -> Boolean = { false },
        drainSteerMessages: () -> List<UIMessage> = { emptyList() },
        // Returns true when the loop may run [toolName] without flipping it to Pending.
        // ChatService injects a closure over the user's blacklist + the YOLO toggle + the
        // non-waivable floor + the in-memory "allow for this chat" grants (see
        // ToolApprovalPolicy). Default returns false so callers that don't care still get
        // vanilla approval gating.
        isToolAutoApproved: suspend (toolName: String, args: JsonElement?) -> Boolean = { _, _ -> false },
        // Durable recovery notes for this conversation: run(s) a previous process left
        // interrupted, which must reach the model before it repeats an external action.
        // ChatService reads them from the agent_runs ledger through this peek/ack handshake —
        // peeked before the first request and cleared only after that request completed, so a
        // turn that fails or is cancelled cannot lose the note (see RecoveryNoteDelivery).
        // The default keeps the loop usable in tests and by callers with no ledger.
        recoveryNoteDelivery: RecoveryNoteDelivery = RecoveryNoteDelivery.noop(),
        // Optional per-call addendum appended to the system prompt. Used by surfaces that
        // need the model to know runtime context (e.g. "you're talking via Telegram, the
        // chat_id is 12345") without polluting the user message body — without this the
        // preamble is replayed in user history every turn, burning ~80 tokens × N turns.
        systemAddendum: String? = null,
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        // How this request relates to a trailing ASSISTANT message in [messages]:
        //  - ResumeInterrupted: a synthetic user instruction asks the model to continue the
        //    partial assistant text left by a failed generation (model routing);
        //  - ContinueEditedAssistant: same request shape, but the trailing message is a
        //    finished reply the user hand-edited, so the output is a NEW assistant message and
        //    the edit is never merged into (see [AssistantContinuation]).
        // Either synthetic message is request-only: it is never written back into the visible
        // conversation.
        continuation: AssistantContinuation = AssistantContinuation.None,
    ): Flow<GenerationChunk> = flow {
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val providerImpl = providerManager.getProviderByType(provider)

        // Replay safety: scan the input messages for tools that were Approved + began
        // execution but never produced output (process killed mid-execute). Without this
        // pass, the loop below would treat them as "Approved, ready to run" and execute
        // them AGAIN on replay — could double-charge a remote, duplicate a message send,
        // re-overwrite a file. Flip them to Denied so the model sees a deterministic
        // envelope and decides whether to retry deliberately.
        var messages: List<UIMessage> = messages.map { msg ->
            val newParts = msg.parts.map { part ->
                if (part is UIMessagePart.Tool && part.isInterruptedAttempt) {
                    Log.w(TAG, "replay: ${part.toolName} (${part.toolCallId}) had executionStartedAt set with empty output → Denied(interrupted_unknown_outcome)")
                    part.copy(approvalState = ToolApprovalState.Denied(
                        "interrupted_unknown_outcome: a previous attempt to execute this tool started " +
                            "but did not complete (process killed mid-execute). The side effect MAY OR " +
                            "MAY NOT have happened. Verify the target state before retrying — do not " +
                            "blindly re-run the same call."
                    ))
                } else part
            }
            if (newParts == msg.parts) msg else msg.copy(parts = newParts)
        }

        val turnStartMs = android.os.SystemClock.elapsedRealtime()
        var loopGuardTripCount = 0
        // Turn-end accounting (see GenerationChunk.TurnEnded). `stepsExhausted` stays true only
        // when the `for (stepIndex in 0 until maxSteps)` loop ran out of steps without breaking
        // out; every early break clears it.
        var exitReason: GenerationExitReason? = null
        var stepsExhausted = true
        // Recovery notes ride the first model request of the turn. That request is not always
        // step 0 (a turn can resume pending tools first), so this tracks "already peeked" for
        // the turn rather than keying the peek on the step index — otherwise a resumed-tool turn
        // silently postpones the note to the user's next message.
        var recoveryNotesPeeked = false

        // P2-40 plugin kernel — the ONE seam where the model's tool surface is extended at
        // runtime. [hostTools] is the caller-assembled BUILT-IN surface for this turn (plugin
        // tools live on the surface but never in this pool, so plugin→plugin recursion stays
        // impossible). The registry re-reads the plugin directory only when its on-disk
        // signature changed, so per-turn cost is one directory scan.
        //
        // Plugin tool schemas themselves arrive through `tools` / `refreshTools` like every
        // other tool: ChatService assembles them (runtime plugins + the always-on authoring
        // tools), which is what lets a catalogued turn expose them through
        // tool_search/tool_open instead of serialising them every request.
        pluginRegistry.setHostTools(hostTools ?: tools)

        for (stepIndex in 0 until maxSteps) {
            // Cancellation checkpoint. Without it the user's "stop" only takes effect at the
            // next suspension point INSIDE the step (a provider call or a tool), and if the
            // step is about to run a blocking tool it will run anyway. One line here makes
            // stop reliable at every step boundary.
            currentCoroutineContext().ensureActive()
            // Wall-clock cap: any single user turn that has been running longer than the
            // budget is force-ended, regardless of whether the model wants more steps.
            // This is the second line of defence after maxSteps; without it a model that
            // discovers many distinct tool calls (each within the loop guard) can still
            // run for hours.
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - turnStartMs
            if (elapsedMs > ToolRuntimeLimits.turnBudgetMs) {
                Log.w(TAG, "generateText: wall-clock cap (${ToolRuntimeLimits.turnBudgetMs}ms) hit at step #$stepIndex; force-ending turn")
                exitReason = GenerationExitReason.WALL_CLOCK_EXHAUSTED
                stepsExhausted = false
                break
            }
            // Repeated loop-guard trips mean the model is flailing: it bumps into the
            // guard, picks a different tool, that one also gets guarded, and so on. After
            // N trips we just stop — the model is not going to recover, and every extra
            // step is paid for in tokens.
            if (loopGuardTripCount >= MAX_LOOP_GUARD_TRIPS_PER_TURN) {
                Log.w(TAG, "generateText: loop-guard tripped $loopGuardTripCount times this turn; force-ending")
                exitReason = GenerationExitReason.LOOP_GUARD_TRIPPED
                stepsExhausted = false
                break
            }

            Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")

            val toolsInternal = buildList {
                Log.i(TAG, "generateInternal: build tools($assistant)")
                // 记忆引擎 v1（P1）：旧 memory_tool 热记录停用（原 enableMemory 时注册
                // create/edit/delete 三操作，注入路径同步移除）。P2 将在此 scope 注册
                // memory_recall / memory_guide / memory_write 三工具。
                    // 2026-11-07: 不能只拦 null。provider 返回空列表时若直接采用，工具面会变成
                    // 空集（连 tool_open 都没了，模型连自救都做不到）。空列表一律回退到传入快照。
                    val refreshedTools = refreshTools?.invoke()
                    addAll(if (refreshedTools.isNullOrEmpty()) tools else refreshedTools)
                }

            // Check if we have tool calls ready to continue after user interaction.
            val pendingTools = messages.lastOrNull()?.getTools()?.filter {
                it.canResumeExecution
            } ?: emptyList()

            // Mixed-state guard: if the last message has tools STILL in Pending (waiting
            // on user approval keyboard) but nothing canResumeExecution, the existing
            // path would call generateInternal and start a brand-new assistant turn,
            // orphaning the Pending tool. Bail out instead and let handleToolApproval
            // re-enter when the user taps the keyboard.
            if (pendingTools.isEmpty()) {
                val lastHasPending = messages.lastOrNull()?.parts?.any { p ->
                    p is UIMessagePart.Tool && p.isPending
                } == true
                if (lastHasPending) {
                    Log.i(TAG, "generateText: last message has Pending tools; waiting for approval, not regenerating")
                    stepsExhausted = false
                    break
                }
            }

            val toolsToProcess: List<UIMessagePart.Tool>

            // Skip generation if we have approved/denied tool calls to handle
            if (pendingTools.isEmpty()) {
                // 本 step 是否被用户插话打断：决定收尾后继续下一 step 还是走工具分支。
                var steered = false
                try {
                    onBeforeModelRequest()
                    // 用户插话：并入当前回合。位置必须在 pendingTools 判定之后 ——
                    // 放到循环顶部会把 messages 末尾变成 USER，已批准的待执行工具
                    // 会被 pendingTools 判定跳过。
                    val steers = drainSteerMessages()
                    if (steers.isNotEmpty()) {
                        messages = messages + steers
                        emit(
                            GenerationChunk.Messages(
                                messages.visualTransforms(
                                    transformers = outputTransformers,
                                    context = context,
                                    model = model,
                                    assistant = assistant,
                                    settings = settings
                                )
                            )
                        )
                    }
                    // System injections (e.g. a background sub-agent's completion notice)
                    // are drained here — once per loop step, so an in-flight turn sees a
                    // notice on its very next request without waiting for the turn to end —
                    // and handed to generateInternal, which appends them to the request-only
                    // `internalMessages` (alongside the system prompt and the continuation
                    // instruction). They must NOT be added to the loop's `messages` var:
                    // generateInternal writes that list back via onUpdateMessages, and
                    // anything in it ends up rendered and persisted in the chat page.
                    val injections = buildList {
                        // Durable notes first: a run interrupted in an earlier process has no
                        // in-memory injection left, and the model must learn about it before
                        // it decides to repeat an external action. Peeked once per turn (the
                        // first request that actually calls the model) so a long tool loop does
                        // not re-query the ledger on every request.
                        // Note the peek does NOT clear them: the delivery is acknowledged only
                        // after the request that carried them completes (below), so a failed or
                        // cancelled turn leaves the note pending for the next turn.
                        if (conversationId != null && !recoveryNotesPeeked) {
                            recoveryNotesPeeked = true
                            addAll(
                                recoveryNoteDelivery.notesFor(conversationId.toString()).map { note ->
                                    "[System notification — recovery] $note"
                                }
                            )
                        }
                        conversationId?.let { ConversationInjections.drain(it) }?.let(::addAll)
                    }
                    steered = generateInternal(
                        assistant = assistant,
                        settings = settings,
                        systemAddendum = systemAddendum,
                        messages = messages,
                        injectedNotices = injections,
                        hasPendingSteer = hasPendingSteer,
                        onUpdateMessages = {
                            messages = it.transforms(
                                transformers = outputTransformers,
                                context = context,
                                model = model,
                                assistant = assistant,
                                settings = settings
                            )
                            emit(
                                GenerationChunk.Messages(
                                    messages.visualTransforms(
                                        transformers = outputTransformers,
                                        context = context,
                                        model = model,
                                        assistant = assistant,
                                        settings = settings
                                    )
                                )
                            )
                        },
                        transformers = inputTransformers,
                        model = model,
                        providerImpl = providerImpl,
                        stepIndex = stepIndex,
                        provider = provider,
                        tools = toolsInternal,
                        memoryPrompt = memoryPrompt,
                        contextDigest = contextDigest,
                        stream = assistant.streamOutput,
                        processingStatus = processingStatus,
                        conversationSystemPrompt = conversationSystemPrompt,
                        conversationId = conversationId,
                        conversationModeInjectionIds = conversationModeInjectionIds,
                        conversationLorebookIds = conversationLorebookIds,
                        workspaceCwd = workspaceCwd,
                        continuation = if (stepIndex == 0) continuation else AssistantContinuation.None,
                    )
                    // The request that carried the recovery notes completed normally, so the
                    // model has answered it: now (and only now) may the ledger drop them. A
                    // throw or cancellation above skips this line on purpose. Idempotent, so
                    // repeating it for later steps of the same turn is a no-op.
                    if (recoveryNotesPeeked) recoveryNoteDelivery.confirmFirstResponse()
                } catch (t: Throwable) {
                    // CancellationException is honoured verbatim — stopGeneration has its
                    // own cancelToolByUser path that marks tools cancelled. We only need
                    // to handle non-cancel failures here.
                    if (t !is CancellationException) {
                        // Server 5xx, JSON parse failure, OOM during chunk-merge, etc. Without
                        // this transition, any tool already at Auto/Pending in the just-built
                        // assistant message is stranded — the next user turn replays the
                        // conversation with tool parts in an in-between state and downstream
                        // filtering misbehaves. We mark them Denied with a generation_failed
                        // envelope so the shape is deterministic on replay.
                        val lastMsg = messages.lastOrNull()
                        if (lastMsg != null) {
                            val newParts = lastMsg.parts.map { part ->
                                if (part is UIMessagePart.Tool &&
                                    (part.approvalState is ToolApprovalState.Auto ||
                                        part.approvalState is ToolApprovalState.Pending)) {
                                    part.copy(approvalState = ToolApprovalState.Denied(
                                        "generation_failed: ${t.javaClass.simpleName}: ${t.message.orEmpty()}"
                                    ))
                                } else part
                            }
                            messages = messages.dropLast(1) + lastMsg.copy(parts = newParts)
                            emit(GenerationChunk.Messages(messages))
                        }
                    } else {
                        // A stop mid-turn must leave the assistant message finalized the same
                        // way a normal completion does below (e.g. ThinkTagTransformer closing
                        // an unclosed <think> block) — otherwise stopGeneration persists a shape
                        // the rest of the app never produces on its own. Reuse the exact same
                        // transformer chain calls the success path runs, just before rethrowing.
                        // The coroutine's Job is already cancelled here, so a plain suspend call
                        // (transformer I/O, or emit reaching ChatService's collector and its own
                        // suspend writes) would immediately re-throw — run under NonCancellable,
                        // same as ChatService's own onCompletion persist for this exact reason.
                        //
                        // This flow ends in .flowOn(Dispatchers.IO), so this block runs in the
                        // upstream producer coroutine: emit() can still throw (e.g. the
                        // downstream channel already closed because the consumer tore down
                        // first) even under NonCancellable. That must never replace the
                        // original CancellationException — best-effort only: log and fall
                        // through to the unconditional rethrow below regardless.
                        // (stopGeneration itself persists after joining these jobs, so skipping
                        // this finalize on failure is safe — see ChatService.stopGeneration.)
                        try {
                            withContext(NonCancellable) {
                                messages = messages.visualTransforms(
                                    transformers = outputTransformers,
                                    context = context,
                                    model = model,
                                    assistant = assistant,
                                    settings = settings
                                )
                                messages = messages.onGenerationFinish(
                                    transformers = outputTransformers,
                                    context = context,
                                    model = model,
                                    assistant = assistant,
                                    settings = settings
                                )
                                if (messages.isNotEmpty()) {
                                    messages = messages.slice(0 until messages.lastIndex) + messages.last().copy(
                                        finishedAt = Clock.System.now()
                                            .toLocalDateTime(TimeZone.currentSystemDefault())
                                    )
                                }
                                emit(GenerationChunk.Messages(messages))
                            }
                        } catch (finalizeError: Throwable) {
                            Log.w(TAG, "generateText: cancellation finalize failed, stop proceeds without it", finalizeError)
                        }
                    }
                    throw t
                }
                if (steered) {
                    // 插话打断：最后一条 assistant 若没有任何内容就丢掉，避免空气泡；
                    // 有内容则保留为“话说到一半”的半截回复（不 finalize，不出操作栏）。
                    messages = messages.trimSteeredTail()
                }
                if (messages.lastOrNull()?.role == MessageRole.ASSISTANT) {
                    messages = messages.visualTransforms(
                        transformers = outputTransformers,
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings
                    )
                    // onGenerationFinish 负责关闭进行中的 part（reasoning 的思考计时等），
                    // 插话打断时也必须跑，否则前半的思考块会一直显示“思考中”。
                    messages = messages.onGenerationFinish(
                        transformers = outputTransformers,
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings
                    )
                    if (!steered) {
                        // 消息级 finishedAt 只在整轮真正结束时设置：被打断的前半保持 null，
                        // UI 不出操作栏、usage 结转到后半（见 UsageTurnViewFactory）。
                        messages = messages.slice(0 until messages.lastIndex) + messages.last().copy(
                            finishedAt = Clock.System.now()
                                .toLocalDateTime(TimeZone.currentSystemDefault())
                        )
                    }
                    emit(GenerationChunk.Messages(messages))
                }

                if (steered) {
                    // 插话已入队：跳过本 step 的工具分支，下一 step 会 drain 并重新请求。
                    continue
                }

                // A provider that only emitted a Usage/Finish chunk leaves `messages` exactly
                // as it was (which is empty for a headless/sub-agent run): `last()` here threw
                // NoSuchElementException outside the try/catch that wraps generateInternal, so
                // it escaped the whole flow instead of ending the turn cleanly.
                val toolCalls = messages.lastOrNull()?.getTools()?.filter { !it.isExecuted }.orEmpty()
                if (toolCalls.isEmpty()) {
                    // no tool calls, break
                    stepsExhausted = false
                    break
                }

                // Imperative loop (was .map) so we can call the suspending
                // [isToolAutoApproved] FRESH per-tool, not from a frozen pre-resolved set.
                // Without this, a grant landing between the pre-resolve and the .map
                // (user taps Always-Allow on tool X mid-iteration) gets ignored — X
                // flips to Pending and a duplicate prompt is emitted even though X is
                // now persisted-approved.
                var hasPendingApproval = false
                val updatedTools = ArrayList<UIMessagePart.Tool>(toolCalls.size)
                for (tool in toolCalls) {
                    val toolDef = toolsInternal.find { it.name == tool.toolName }
                    // HARDLINE check: certain command patterns (rm -rf /, mkfs, shutdown,
                    // fork bomb, …) are blocked unconditionally — even "Always Allow"
                    // can't override. We check BEFORE the auto-approval lookup so a
                    // permanently-allowed ssh tool still can't smuggle one of
                    // these through. Result: tool is marked Denied with the hardline
                    // reason, the regular Denied branch downstream emits an error
                    // envelope to the model without executing.
                    val hardlineReason = me.rerere.myagent.data.ai.tools
                        .HardlineCommandGuard.checkTool(tool.toolName, tool.input)
                    val transformed = when {
                        hardlineReason != null && tool.approvalState is ToolApprovalState.Auto -> {
                            Log.w(TAG, "hardline-blocked ${tool.toolName}: $hardlineReason")
                            tool.copy(approvalState = ToolApprovalState.Denied(
                                "blocked by safety floor (hardline): $hardlineReason. " +
                                    "This command cannot run via the agent under any " +
                                    "circumstances. If the user genuinely needs it, they " +
                                    "should run it themselves in a terminal outside the agent."
                            ))
                        }
                        // Tool needs approval and state is Auto:
                        toolDef?.needsApproval(tool.inputAsJson()) == true &&
                            tool.approvalState is ToolApprovalState.Auto -> {
                            // Fresh per-tool auto-approval check (was a frozen pre-
                            // resolved set). Costs a DataStore.first() per tool but tools
                            // are typically <5 per turn so the latency is negligible, and
                            // freshness matters for the YOLO toggle / mid-iteration grants.
                            // The arguments go with the name so a per-chat grant can be
                            // bound to the concrete call instead of the whole tool.
                            if (isToolAutoApproved(tool.toolName, tool.inputAsJson())) {
                                tool  // leave as Auto so the executor runs it without prompting
                            } else {
                                hasPendingApproval = true
                                tool.copy(approvalState = ToolApprovalState.Pending)
                            }
                        }
                        // State is Pending -> keep waiting
                        tool.approvalState is ToolApprovalState.Pending -> {
                            hasPendingApproval = true
                            tool
                        }

                        else -> tool
                    }
                    updatedTools.add(transformed)
                }

                // If any tools were updated to Pending, update the message and break
                if (updatedTools != toolCalls) {
                    val lastMessage = messages.lastOrNull()
                    if (lastMessage == null) {
                        stepsExhausted = false
                        break
                    }
                    val updatedParts = lastMessage.parts.map { part ->
                        if (part is UIMessagePart.Tool) {
                            updatedTools.find { it.toolCallId == part.toolCallId } ?: part
                        } else {
                            part
                        }
                    }
                    messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
                    emit(GenerationChunk.Messages(messages))
                }

                // If there are pending approvals, break and wait for user
                if (hasPendingApproval) {
                    Log.i(TAG, "generateText: waiting for tool approval")
                    stepsExhausted = false
                    break
                }

                toolsToProcess = updatedTools
            } else {
                // Resuming after user interaction - use the resumable tools, plus any Auto
                // sibling from the same step that never executed because the step broke early
                // on a Pending tool (#107).
                toolsToProcess = resumableToolsIncludingUnexecutedAuto(messages.lastOrNull()?.getTools().orEmpty())
                Log.i(TAG, "generateText: resuming with ${toolsToProcess.size} resumable tools")
            }

            // Handle tools (execute approved tools, handle denied tools)
            val executedTools = arrayListOf<UIMessagePart.Tool>()
            toolsToProcess.forEach { tool ->
                // Per-tool checkpoint: once the user cancels, the remaining siblings in this
                // batch must not run. Inside the tool body the cancellation is turned into a
                // prompt-level stop; here we stop the BATCH.
                currentCoroutineContext().ensureActive()
                when (tool.approvalState) {
                    is ToolApprovalState.Denied -> {
                        // Tool was denied by user
                        val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                        executedTools += tool.copy(
                            output = listOf(
                                UIMessagePart.Text(
                                    json.encodeToString(
                                        buildJsonObject {
                                            put(
                                                "error",
                                                JsonPrimitive("Tool execution denied by user. Reason: ${reason.ifBlank { "No reason provided" }}")
                                            )
                                        }
                                    )
                                )
                            )
                        )
                    }

                    is ToolApprovalState.Answered -> {
                        // Tool was answered by user (e.g., ask_user / request_secret).
                        // Scrub secret-shaped keys from the stored tool input as well.
                        val answer = (tool.approvalState as ToolApprovalState.Answered).answer
                        executedTools += tool.copy(
                            input = redactSecrets(tool.inputAsJson()).toString(),
                            output = listOf(
                                UIMessagePart.Text(answer)
                            )
                        )
                    }

                    is ToolApprovalState.Pending -> {
                        // Should not reach here, but just in case
                    }

                    else -> {
                        // Auto or Approved - execute the tool.
                        //
                        // Defence-in-depth HARDLINE re-check: the primary check at line ~442
                        // only runs when approvalState is Auto (the generation step that just
                        // proposed the tool). On the resume path (pendingTools branch above)
                        // tools arrive here with state=Approved and skip that block entirely.
                        // Re-check here so that a hardline-matched tool persisted in Approved
                        // state from an old DB row (pre-hardline schema, direct DB edit) can
                        // never execute via the resume path.
                        val resumeHardlineReason = me.rerere.myagent.data.ai.tools
                            .HardlineCommandGuard.checkTool(tool.toolName, tool.input)
                        if (resumeHardlineReason != null) {
                            Log.w(TAG, "generateText: resume-path hardline re-check blocked ${tool.toolName}: $resumeHardlineReason")
                            executedTools += tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(buildJsonObject {
                                            put("error", JsonPrimitive(
                                                "blocked by safety floor (hardline): $resumeHardlineReason. " +
                                                    "This command cannot run via the agent under any circumstances."
                                            ))
                                        })
                                    )
                                )
                            )
                            return@forEach
                        }

                        // T-10 / (9) — headless auto-approval floor. A conversation registered
                        // via HeadlessConversations.mark() (cron / sub-agent / skill-tester /
                        // external-automation) has NO approval channel, so ChatService's
                        // isToolAutoApproved hands it every tool. That must not extend to the
                        // tools the user reserved for a per-call confirmation, nor to the ones
                        // that capture the user's surroundings. The refusal cannot be a plain
                        // "not approved": that flips the tool to Pending and the loop below
                        // breaks waiting for an answer that can never come. Emit an envelope
                        // instead — the same shape as the hardline floor above — so the model
                        // sees a structured refusal and can pivot. Sitting here rather than in
                        // the approval lookup is deliberate: it also covers the resume path,
                        // where tools arrive already Approved.
                        val headlessRefusal = me.rerere.myagent.data.ai.tools.HeadlessToolApprovalPolicy
                            .refusalEnvelopeFor(
                                toolName = tool.toolName,
                                headless = conversationId?.let { id ->
                                    me.rerere.myagent.data.ai.tools.HeadlessConversations
                                        .shouldAutoApprove(id)
                                } ?: false,
                            )
                        if (headlessRefusal != null) {
                            Log.w(TAG, "generateText: ${tool.toolName} refused — headless conversation has no approval channel")
                            executedTools += tool.copy(
                                output = listOf(UIMessagePart.Text(headlessRefusal))
                            )
                            return@forEach
                        }

                        // Loop-guard: check whether the model has already called this exact
                        // tool with the same args multiple times in this turn. Refuse a
                        // repeat run and inject a "loop_detected" envelope so the model has
                        // to pivot to a different approach. Cost safety net.
                        val signature = tool.toolName + "::" + tool.input
                        // "This turn" = since the most recent user message. Earlier
                        // identical calls in PREVIOUS turns aren't the model flailing
                        // now — they're history, and counting them produces a confusing
                        // "you already called this 3 times in this turn" envelope after
                        // a single fresh call.
                        val turnStartIndex = messages.indexOfLast { it.role == MessageRole.USER }
                        val turnSlice = messages.subList(
                            (turnStartIndex + 1).coerceAtLeast(0),
                            messages.size
                        )
                        // Flatten this turn's executed tool calls in chronological order. The
                        // epoch ms (for the freshness-TTL bypass) comes from the parent
                        // message's finish/create time, matching the prior inline behaviour.
                        val priorCalls = turnSlice.flatMap { msg ->
                            val epochMs = (msg.finishedAt ?: msg.createdAt)
                                .toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
                            msg.parts.filterIsInstance<UIMessagePart.Tool>()
                                .filter { it.isExecuted }
                                .map { PriorToolCall(it.toolName, it.toolName + "::" + it.input, epochMs) }
                        }
                        val loopDecision = LoopGuard.evaluate(
                            priorCalls = priorCalls,
                            toolName = tool.toolName,
                            signature = signature,
                            nowMs = System.currentTimeMillis(),
                        )
                        val priorOccurrences = loopDecision.priorOccurrences
                        if (loopDecision.block) {
                            loopGuardTripCount++
                            Log.w(TAG, "generateText: loop-guard tripped on $signature (${priorOccurrences + 1} repeat, trip #$loopGuardTripCount this turn); injecting bail-out envelope")
                            executedTools += tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(
                                            buildJsonObject {
                                                put("error", JsonPrimitive("loop_detected"))
                                                put(
                                                    "recovery", JsonPrimitive(
                                                        "You have already called ${tool.toolName} with identical arguments " +
                                                            "${priorOccurrences} time(s) in this turn without making progress. " +
                                                            "Stop retrying. Either: (a) change the args meaningfully, (b) try a " +
                                                            "different tool that addresses the underlying request, or (c) hand " +
                                                            "back to the user with what you have so far. Examples: for 'search " +
                                                            "X in chrome' use open_url(\"https://www.google.com/search?q=X\") " +
                                                            "instead of fighting Chrome's URL bar via set_text; for terminal " +
                                                            "tasks use a shell tool instead of typing into a terminal app."
                                                    )
                                                )
                                            }
                                        )
                                    )
                                )
                            )
                            // Skip the actual execution. The next generation step will see
                            // this envelope and (if the model is well-prompted by the skill
                            // docs) will pivot to a different approach.
                            return@forEach
                        }
                        // Pre-parse args BEFORE the runCatching block so we can surface a
                        // clean structured envelope when the LLM provider truncates the
                        // streaming response mid-string (max_tokens hit, network drop, etc.).
                        // Without this, kotlinx.serialization's raw exception message —
                        // which includes the entire failed input — lands in the LLM-facing
                        // `detail` field, can be thousands of tokens, and the model often
                        // retries the same too-big call.
                        val parsedArgs = runCatching {
                            json.parseToJsonElement(tool.input.ifBlank { "{}" })
                        }
                        if (parsedArgs.isFailure) {
                            val cause = parsedArgs.exceptionOrNull()
                            Log.w(TAG, "tool ${tool.toolName} args failed to parse (likely truncated stream)", cause)
                            executedTools += tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(buildJsonObject {
                                            put("error", JsonPrimitive("invalid_tool_args"))
                                            put(
                                                "detail",
                                                JsonPrimitive(
                                                    (cause?.message ?: cause?.javaClass?.simpleName ?: "json_parse_failed")
                                                        .take(200)
                                                ),
                                            )
                                            put(
                                                "recovery",
                                                JsonPrimitive(
                                                    "Tool args JSON failed to parse — most often the provider's " +
                                                        "stream was cut off mid-string by max_tokens or a network drop. " +
                                                        "Retry with a shorter call. For long payloads (e.g. a 4000-char " +
                                                        "message), split into multiple smaller tool calls or shrink the " +
                                                        "content."
                                                ),
                                            )
                                            put(
                                                "exception",
                                                JsonPrimitive(cause?.javaClass?.simpleName ?: "JsonParseException"),
                                            )
                                        })
                                    )
                                )
                            )
                            return@forEach
                        }
                        // Resolve the tool def BEFORE the runCatching block, same reason as
                        // parsedArgs above: this is not a random tool-body throw, so it gets
                        // its own structured envelope naming exactly what was called and what
                        // was actually available — rather than the generic 500-char-capped
                        // exception message the runCatching/.onFailure below produces (#88:
                        // this is the self-diagnosing surface for a server that connects and
                        // lists tools but contributes zero entries to the dispatch list, e.g.
                        // a newly mcp_add-ed server never enabled for this assistant).
                        val toolDef = toolsInternal.find { toolDef -> toolDef.name == tool.toolName }
                        if (toolDef == null) {
                            Log.w(TAG, "tool ${tool.toolName} not found among ${toolsInternal.size} tools available this turn")
                            executedTools += tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(buildJsonObject {
                                            put("error", JsonPrimitive("tool_not_found"))
                                            put(
                                                "detail",
                                                JsonPrimitive("Tool '${tool.toolName}' was called but is not among the tools available this turn."),
                                            )
                                            put(
                                                "tools_available_this_turn",
                                                JsonPrimitive(toolsInternal.joinToString(", ") { it.name }.take(1500)),
                                            )
                                        })
                                    )
                                )
                            )
                            return@forEach
                        }
                        runCatching {
                            val args = parsedArgs.getOrThrow()
                            if (BuildConfig.DEBUG) {
                                Log.i(TAG, "generateText: executing tool ${toolDef.name} with args: ${redactSecrets(args)}")
                            }
                            // Mark the tool as "execution started" BEFORE actually running.
                            // ChatService persists this when it sees the chunk so a process
                            // kill between mark-and-output leaves a clear breadcrumb on disk:
                            // on replay we'll see Approved + executionStartedAt + empty output
                            // and refuse to silently re-run. The mark survives via the
                            // existing emit-and-persist plumbing — see ChatService chunk
                            // handler's needsImmediatePersist branch.
                            val markedTool = tool.copy(executionStartedAt = System.currentTimeMillis())
                            run {
                                val lastMsg = messages.lastOrNull()
                                if (lastMsg != null) {
                                    val markedParts = lastMsg.parts.map { p ->
                                        if (p is UIMessagePart.Tool && p.toolCallId == tool.toolCallId) markedTool else p
                                    }
                                    messages = messages.dropLast(1) + lastMsg.copy(parts = markedParts)
                                    emit(GenerationChunk.Messages(messages))
                                }
                            }
                            // Hard-cap individual tool execution at the remaining wall-clock
                            // budget so a single tool with its OWN long timeout (camera 5min,
                            // ssh_exec timeout_seconds=300) can't carry the turn past the
                            // global ${ToolRuntimeLimits.turnBudgetMs}ms cap. If the budget is
                            // already blown when we start the tool, return a structured
                            // wall-clock envelope instead of even attempting.
                            val remainingMs = ToolRuntimeLimits.turnBudgetMs -
                                (android.os.SystemClock.elapsedRealtime() - turnStartMs)
                            // A tool may declare its own ceiling (camera 5min, ssh 300s). The
                            // effective cap is the tighter of that and the turn budget, and the
                            // envelope says WHICH one fired. Without this the only bound was the
                            // 30-minute turn budget, so a stuck camera/ssh call held the whole
                            // turn hostage.
                            val toolTimeoutMs = toolDef.timeoutMs
                            val effectiveMs = if (toolTimeoutMs != null) {
                                minOf(remainingMs, toolTimeoutMs)
                            } else {
                                remainingMs
                            }
                            val result = if (effectiveMs <= 0L) {
                                Log.w(TAG, "generateText: ${toolDef.name} skipped — wall-clock budget already exceeded")
                                listOf(UIMessagePart.Text(json.encodeToString(buildJsonObject {
                                    put("error", JsonPrimitive("tool_cancelled_wall_clock"))
                                    put("detail", JsonPrimitive("turn budget exceeded before tool started"))
                                })))
                            } else if (assistant.enableToolExecutionRetry &&
                                ToolExecutionRetryPolicy.isIdempotentReadOnly(toolDef.name, args)
                            ) {
                                executeReadOnlyToolWithRetry(
                                    toolDef = toolDef,
                                    args = args,
                                    turnStartMs = turnStartMs,
                                    firstAttemptRemainingMs = effectiveMs,
                                    toolTimeoutMs = toolTimeoutMs,
                                )
                            } else {
                                withTimeoutOrNull(effectiveMs) { toolDef.execute(args) }
                                    ?: run {
                                        val ownTimeout = toolTimeoutMs != null && effectiveMs == toolTimeoutMs
                                        Log.w(TAG, "generateText: ${toolDef.name} cancelled — ${if (ownTimeout) "its own ${toolTimeoutMs}ms timeout" else "wall-clock budget"} exhausted mid-execution")
                                        listOf(UIMessagePart.Text(json.encodeToString(buildJsonObject {
                                            put("error", JsonPrimitive(if (ownTimeout) "tool_cancelled_timeout" else "tool_cancelled_wall_clock"))
                                            put(
                                                "detail",
                                                JsonPrimitive(
                                                    if (ownTimeout) {
                                                        "tool execution exceeded its own ${toolTimeoutMs}ms timeout"
                                                    } else {
                                                        "tool execution exceeded the ${ToolRuntimeLimits.turnBudgetMs / 1000}s turn budget"
                                                    }
                                                )
                                            )
                                        })))
                                    }
                            }
                            // Upstream tool-output truncation: when the workspace shell is
                            // available, oversized text output is spilled to /tool_outputs/
                            // and replaced with a preview + read/grep instructions so the
                            // model can pull the full payload on demand instead of burning
                            // the context window.
                            val hasShellAccess = toolsInternal.any { it.name == "workspace_shell" }
                            // Persist a redacted copy of tool args so password/private_key never
                            // stay in conversation history (and thus never re-enter the next
                            // provider request even if a code path forgets to redact on encode).
                            executedTools += markedTool.copy(
                                input = redactSecrets(markedTool.inputAsJson()).toString(),
                                output = applyAfterToolHook(
                                    toolName = toolDef.name,
                                    argsJson = args.toString(),
                                    parts = maybeTruncateToolOutput(
                                        toolCallId = tool.toolCallId,
                                        output = result,
                                        hasShellAccess = hasShellAccess,
                                        maxTokens = assistant.toolResultMaxTokens,
                                        ccrEnabled = assistant.memoryCcrEnabled,
                                    ),
                                )
                            )
                            // 行为记忆：成功的工具调用记一条（脱敏/截断/去重都在 recorder 里）。
                            behaviorRecorder?.recordToolCall(
                                assistant = assistant,
                                toolName = toolDef.name,
                                argsJson = args.toString(),
                                resultText = (result.singleOrNull() as? UIMessagePart.Text)?.text,
                                ok = true,
                                conversationId = conversationId?.toString().orEmpty(),
                            )
                        }.onFailure {
                            // runCatching also captures CancellationException (e.g. the user
                            // pressed stop mid tool execution). That must propagate, not turn
                            // into a tool_failed envelope: a swallowed cancellation leaves a
                            // misleading tool_failed result instead of the clean
                            // cancelled-by-user one from cancelToolByUser, and the loop may
                            // wrongly continue to the next sibling tool. Same pattern as the
                            // catch above this runCatching block.
                            if (it is CancellationException) throw it
                            // Stack trace stays in logcat for debugging; the JSON envelope
                            // sent BACK to the LLM gets just the exception's message and a
                            // short class hint. Stuffing the full multi-frame R8-obfuscated
                            // trace into `error` (the prior behaviour) burned hundreds of
                            // tokens per failure, confused the model, and surfaced
                            // user-visible "java.lang.IllegalStateException at ..." walls
                            // for what was usually a one-line "name is required" problem.
                            Log.w(TAG, "tool ${tool.toolName} threw", it)
                            behaviorRecorder?.recordToolCall(
                                assistant = assistant,
                                toolName = toolDef.name,
                                argsJson = tool.input,
                                resultText = it.message ?: it.javaClass.simpleName,
                                ok = false,
                                conversationId = conversationId?.toString().orEmpty(),
                            )
                            executedTools += tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(
                                            buildJsonObject {
                                                put("error", JsonPrimitive("tool_failed"))
                                                put(
                                                    "detail",
                                                    // Cap at 500 chars so a tool that throws with
                                                    // a giant message (e.g. an OkHttp body dump or
                                                    // an echoed input arg) doesn't ship 8000+
                                                    // tokens back to the LLM on every failure.
                                                    JsonPrimitive((it.message ?: it.javaClass.simpleName).take(500)),
                                                )
                                                // Class name as a separate hint so the LLM can
                                                // distinguish validation (IllegalStateException /
                                                // IllegalArgumentException) from runtime issues.
                                                put(
                                                    "exception",
                                                    JsonPrimitive(it.javaClass.simpleName),
                                                )
                                            }
                                        )
                                    )
                                )
                            )
                        }
                    }
                }
            }

            if (executedTools.isEmpty()) {
                // No results to add (all tools were pending)
                stepsExhausted = false
                break
            }

            // Update last message with executed tools (NOT create TOOL message)
            val lastMessage = messages.last()
            val updatedParts = lastMessage.parts.map { part ->
                if (part is UIMessagePart.Tool) {
                    executedTools.find { it.toolCallId == part.toolCallId } ?: part
                } else part
            }
            messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
            emit(
                GenerationChunk.Messages(
                    messages.transforms(
                        transformers = outputTransformers,
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings
                    )
                )
            )

            onAfterToolExecution(messages)?.let { compactedMessages ->
                Log.i(TAG, "generateText: replacing request history after tool execution")
                messages = compactedMessages
            }
        }

        // The tool loop ran all `maxSteps` iterations without any of the early exits above:
        // the model never got a chance to summarise, which is exactly the silent-stop case
        // this chunk exists for. The reason travels out as data; ChatService decides how to
        // surface it (never as a message — that would enter the conversation JSON and every
        // later request).
        if (stepsExhausted && maxSteps > 0) {
            exitReason = GenerationExitReason.STEP_BUDGET_EXHAUSTED
        }
        exitReason?.let { emit(GenerationChunk.TurnEnded(it)) }

    }
        .onStart {
            // Reset per-turn navigation tracking and surface the overlay so the user
            // sees that automation is happening even when the agent runs from Telegram.
            AgentTurnTracker.reset()
            // Screen-automation observations are per-turn too: they are flushed to the app's
            // cold-memory playbook when the turn ends (ChatService.flushAutomationPlaybook).
            AutomationRecorder.reset()
            AgentOverlay.show(context)
        }
        .onCompletion {
            AgentOverlay.hide(context)
            handleAutoReturnAfterTurn()
            // Screen-automation screenshots are working artifacts: unless the model asked to
            // keep one (keep=true), drop the files now that the turn is over. Gated on the turn
            // having actually driven the screen, so a plain "take a screenshot" request keeps
            // its gallery copy. Either way the ledger is cleared, so a file remembered by a
            // non-automation turn can never be swept by a later automation turn.
            if (AgentTurnTracker.didAutomate()) {
                ScreenshotLedger.purge()
            } else {
                ScreenshotLedger.clear()
            }
        }
        .flowOn(Dispatchers.IO)

    /**
     * If the agent navigated away from My Agent during this turn (launch_app / open_url) and
     * the user is still on that destination, bring My Agent back to the foreground so the
     * user is not stranded inside another app / etc. If the user manually switched apps
     * mid-turn, we skip the auto-return and surface a Toast explaining the safety behavior.
     */
    private fun handleAutoReturnAfterTurn() {
        if (!AgentTurnTracker.didNavigateAway()) return
        // Only auto-return when the agent actually drove the destination app via screen
        // automation (tap, click_node, set_text, swipe, scroll, global_action). A pure
        // "open Chrome and stay there" request is just launch_app + a text reply — yanking
        // the user back to My Agent in that case defeats the purpose of the request.
        if (!AgentTurnTracker.didAutomate()) return
        val destination = AgentTurnTracker.lastDestination()
        val currentForeground = RikkaAccessibilityService.instance
            ?.rootInActiveWindow?.packageName?.toString()

        val userSwitchedAway = destination != null
            && currentForeground != null
            && currentForeground != destination
            && currentForeground != context.packageName

        if (userSwitchedAway) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    context.applicationContext,
                    "My Agent: skipped auto-return because you switched apps. (Safety feature)",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            // startActivity throws ActivityNotFoundException / SecurityException —
            // both Exception. Catching Throwable here would also swallow JVM errors
            // (OOM, StackOverflowError); let those propagate.
            Log.w(TAG, "auto-return launch failed", e)
        }
    }

    private suspend fun generateInternal(
        assistant: Assistant,
        settings: Settings,
        systemAddendum: String? = null,
        messages: List<UIMessage>,
        onUpdateMessages: suspend (List<UIMessage>) -> Unit,
        transformers: List<MessageTransformer>,
        model: Model,
        providerImpl: Provider<ProviderSetting>,
        provider: ProviderSetting,
        tools: List<Tool>,
        // 记忆引擎 v1（P1）：预组装的 L1 注入段（空串 = 不注入）。
        memoryPrompt: String,
        // 记忆引擎 v1（P4）：任务边界折叠摘要（request-only 合成消息，空串 = 不注入）。
        contextDigest: String = "",
        stream: Boolean,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        stepIndex: Int = 0,
        /**
         * See [AssistantContinuation]. [AssistantContinuation.ContinueEditedAssistant] also
         * changes the merge target: the streamed text must land in a NEW assistant message so
         * the user's hand-edited reply in the history is never appended to.
         */
        continuation: AssistantContinuation = AssistantContinuation.None,
        /**
         * System notices to append after the conversation messages for THIS request only
         * (e.g. a background sub-agent's completion). They join `internalMessages` — the
         * request-only assembly that is never written back via [onUpdateMessages] — as
         * synthetic user messages, so they reach the model without ever rendering in the
         * chat page, persisting, or being embedded. Default empty: every existing caller
         * sends exactly what it sent before.
         */
        injectedNotices: List<String> = emptyList(),
        // 每个 stream chunk 到达时检查是否有待处理的用户插话（见 generateText 的同名参数）。
        hasPendingSteer: () -> Boolean = { false },
    ): Boolean {
        // 本 step 是否被用户插话打断（SteerInterrupt）。调用方据此决定是否继续下一 step。
        var steered = false
        val internalMessages = buildList {
            // Conversation-level system prompt override (upstream): when the assistant
            // allows it and the conversation supplies one, it replaces the assistant prompt.
            // 应用级系统提示词（Settings.globalSystemPrompt）是所有助手共用的最底层人格段，
            // 拼在每个助手自己的提示词之前；两者都为空时整段不注入。
            val assistantSystemPrompt =
                if (assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()) {
                    conversationSystemPrompt
                } else {
                    assistant.systemPrompt
                }
            val globalPromptText = settings.globalSystemPrompt.trim()
            val assistantPromptText = assistantSystemPrompt?.trim().orEmpty()
            val effectiveSystemPrompt = listOf(globalPromptText, assistantPromptText)
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString("\n\n")
            // 记忆引擎 v1（P1）：L1 注入段由 ChatService 预组装传入（AssistantMemoryEngine），
            // 这里不再读 Room 热记录。旧 buildMemoryPrompt 停用。
            val memoryPrompt = memoryPrompt.trim()
            val recentChatsPrompt = if (assistant.enableRecentChatsReference) {
                buildRecentChatsPrompt(assistant, conversationRepo)
            } else ""
            val toolPrompts = tools.map { tool -> tool.systemPrompt(model, messages) }
            // 助手配置自管理：当助手启用 AssistantConfig 组时，在系统提示词里告知模型可以
            // 查看/修改自身配置。归入 STABLE 段（同一助手逐字节稳定），不影响 prompt 缓存。
            val assistantConfigHint =
                if (assistant.localTools.contains(me.rerere.myagent.data.ai.tools.LocalToolOption.AssistantConfig)) {
                    assistantConfigPromptHint()
                } else ""
            // Split into stable (assistant + tools) and volatile (memory + recent chats +
            // addendum) so prompt caching survives memory injection: the stable part is the
            // cached prefix, the volatile part sits after it. See SystemPromptBuilder.
            // Plugin before_turn hooks: run before the prompt is assembled so their output can
            // ride this turn. Budgeted + failure-isolated inside the registry (no hook declared =
            // zero JS work), and it goes into the volatile section so prompt caching survives.
            val pluginHookPrompt = runCatching {
                pluginRegistry.runHooks("before_turn", namespace = me.rerere.myagent.plugin.PluginKvScope.assistant(assistant.id))
            }.onFailure {
                android.util.Log.w("GenerationLoop", "plugin before_turn hook failed", it)
            }.getOrDefault("")
            val (stableSystem, volatileSystem) = systemPromptBuilder.buildSections(
                assistantPrompt = effectiveSystemPrompt,
                // 宿主身份：应用事实层，优先于用户/助手提示词，解决「模型自称 RikkaHub」。
                hostIdentityPrompt = HostIdentityPrompt.render(
                    appPackage = BuildConfig.APPLICATION_ID,
                    appVersion = BuildConfig.VERSION_NAME,
                    deviceLabel = "${android.os.Build.BRAND} ${android.os.Build.MODEL} " +
                        "(Android ${android.os.Build.VERSION.RELEASE}, SDK ${android.os.Build.VERSION.SDK_INT})",
                    modelName = model.displayName,
                    assistantName = assistant.name,
                ),
                memoryPrompt = memoryPrompt,
                recentChatsPrompt = recentChatsPrompt,
                toolPrompts = toolPrompts,
                systemAddendum = systemAddendum,
                assistantConfigHint = assistantConfigHint,
                pluginPrompt = pluginRegistry.prompt(
                    excludeIds = me.rerere.myagent.data.ai.tools.PluginToolVisibility
                        .hiddenPluginIds(assistant)
                ),
                // 互动图/网页能内联渲染时才告诉模型这条通道，否则它写的 HTML 只会变成代码块。
                renderCapabilityPrompt = if (settings.displaySetting.inlineWebPreview) {
                    me.rerere.myagent.data.ai.prompts.InteractivePreviewPrompt.render()
                } else "",
                pluginHookPrompt = pluginHookPrompt,
                timePrompt = TimeContextPrompt.render(),
            )
            val systemParts = buildList {
                if (stableSystem.isNotBlank()) add(UIMessagePart.Text(stableSystem))
                if (volatileSystem.isNotBlank()) add(UIMessagePart.Text(volatileSystem))
            }
            if (systemParts.isNotEmpty()) {
                add(UIMessage(role = MessageRole.SYSTEM, parts = systemParts, isSynthetic = true))
            }
            // Keeps the fork's multi-part system assembly and tool-image ageing, on top of
            // upstream's isSynthetic marker (keeps this built-up system prompt out of
            // TemplateTransformer) and its stepped truncation (which now preserves
            // prompt caching instead of trimming one message at a time).
            addAll(messages.limitContext(assistant.contextMessageLimit).ageOldToolImages())
            // 记忆引擎 v1（P4）：任务边界折叠摘要。放在对话消息最前（request-only），
            // 让模型在折叠后仍持有上任务线索；后续消息不变。
            if (contextDigest.isNotBlank()) {
                add(UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text(contextDigest)),
                    isSynthetic = true,
                ))
            }
            // Continuation: append a synthetic user instruction so the model continues from
            // the trailing assistant text instead of starting over. The wording differs by
            // cause — an interrupted stream vs. a reply the user finished editing — because
            // telling the model its output was "cut off by a network error" when the user
            // simply edited it primes it to rewrite the edit. Request-only: never written
            // back to messages.
            val continuationInstruction = when (continuation) {
                AssistantContinuation.ResumeInterrupted -> CONTINUATION_INSTRUCTION
                AssistantContinuation.ContinueEditedAssistant -> EDITED_ASSISTANT_CONTINUATION_INSTRUCTION
                AssistantContinuation.None -> null
            }
            if (continuationInstruction != null) {
                add(UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text(continuationInstruction)),
                    isSynthetic = true,
                ))
            }
            // System injections ride this request-only assembly for the same reason the
            // continuation instruction does: the model must see them, the conversation
            // must not keep them.
            injectedNotices.forEach { notice ->
                add(UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text(notice)),
                    isSynthetic = true,
                ))
            }
        }.transforms(
            transformers = transformers,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
            conversationModeInjectionIds = conversationModeInjectionIds,
            conversationLorebookIds = conversationLorebookIds,
            processingStatus = processingStatus,
            workspaceCwd = workspaceCwd,
        )

        val preStreamMessages = messages
        var messages: List<UIMessage> = preStreamMessages
        // Edited-reply continuation: StreamChunkHandler and handleTextGenerationResult both
        // merge an assistant result into a trailing ASSISTANT message ("same bubble"), which
        // for this mode would append the new text onto the message the user just hand-edited
        // and permanently swallow the edit. Seed an empty assistant message so the reply lands
        // in a NEW message (a new node downstream) instead. Seeded after `internalMessages` is
        // assembled — the request must end with the edited text + the synthetic continue turn,
        // never an empty assistant turn.
        if (continuation == AssistantContinuation.ContinueEditedAssistant &&
            messages.lastOrNull()?.role == MessageRole.ASSISTANT
        ) {
            messages = messages + UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        }
        val params = TextGenerationParams(
            model = model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            // Auto-retry is forced on: retrying a transient network failure is strictly better
            // than surfacing it as a dead error, so the switch was removed and the flag ignored.
            maxStreamRetries = settings.responseStreamMaxRetries,
            tools = tools,
            textToolCallParsing = settings.parseTextToolCalls,
            // Per-conversation thinking-depth override (a sub-agent run's `reasoning_level`),
            // pinned for exactly the run's lifetime; otherwise the model's own level, and
            // finally the assistant's legacy level (migration fallback).
            reasoningLevel = conversationId?.let { ConversationReasoningOverrides.get(it) }
                ?: model.reasoningLevel
                ?: assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(model.customBodies)
            },
            sessionId = (conversationId ?: Uuid.random()).toString(),
        )
        try {
            if (stream) {
                aiLoggingManager.addLog(
                    AILogging.Generation(
                        params = params,
                        messages = messages,
                        providerSetting = provider,
                        stream = true
                    )
                )
                var receivedMeaningfulOutput = false
                var receivedAnyChunk = false
                // U3 — a transport failure AFTER the model started writing used to end the turn
                // mid-sentence. The stream is now attempted in a loop that, in order: (1) asks the
                // model to continue from the partial text (up to MAX_STREAM_CONTINUATIONS times);
                // (2) if that is unavailable or also fails, restarts the whole request once from
                // the pre-stream snapshot. `everReceivedMeaningfulOutput` survives the per-attempt
                // reset so (2) still fires when a continuation attempt itself dies before writing.
                var everReceivedMeaningfulOutput = false
                var continuationsUsed = 0
                var restartedAfterPartial = false
                // Truncation continuation (finish_reason = length / max_tokens / incomplete).
                // Its own budget: see MAX_TRUNCATION_CONTINUATIONS.
                var truncatedContinuationsUsed = 0
                // Set when the chunk stream reports Finish; read right before the normal-exit
                // break. Reset per attempt so a continuation starts with a clean slate.
                var finishReason: String? = null
                while (true) {
                    receivedMeaningfulOutput = false
                    receivedAnyChunk = false
                    finishReason = null
                    val continuedOnce = continuationsUsed > 0 || truncatedContinuationsUsed > 0
                    val attemptMessages = if (!continuedOnce) {
                        internalMessages
                    } else {
                        continuationRequestMessages(internalMessages, messages)
                    }
                    val attemptStartMessages = messages
                    try {
                    var streamChunkHandler = StreamChunkHandler(model)
                    // Stream-idle watchdog: lets the chat say "still working" vs "wedged"
                    // instead of counting seconds with no explanation (see StreamIdleNotifier).
                    val idleNotifier = StreamIdleNotifier()
                    // Stream-silence watchdog (see abortIfSilent). Two phases, two settings:
                    //
                    //  - first element: a socket that is silently dead emits nothing and fails
                    //    nothing, so without this the shared client's 10-minute readTimeout is the
                    //    only thing that ever notices. Armed only when a retry is actually
                    //    available - otherwise aborting would just turn a slow-but-alive reply into
                    //    a hard failure. 0 disables it.
                    //  - mid-reply: after the stream has started, a reply can still go quiet for
                    //    minutes while the socket stays open (a stalled provider, a gateway holding
                    //    the request, a dead connection the pings don't catch). The idle notifier
                    //    only *says* "stalled"; this is what actually recovers, by failing the
                    //    stream into the existing continue / restart path. Armed whenever the user
                    //    asked for it, because the post-output recovery does not need a retry.
                    val firstOutputTimeoutMs = if (params.maxStreamRetries > 0) {
                        settings.networkSetting.streamFirstOutputTimeoutSeconds
                            .coerceIn(0, STREAM_SILENCE_MAX_SECONDS)
                            .toLong() * 1_000L
                    } else {
                        0L
                    }
                    val stallTimeoutMs = settings.networkSetting.streamStallTimeoutSeconds
                        .coerceIn(0, STREAM_SILENCE_MAX_SECONDS)
                        .toLong() * 1_000L
                    // P2-12a - a streamed call is a model round trip exactly like the non-stream
                    // one below, so it carries the same ambient context. It was previously left
                    // unwrapped, which (once the decorator started wrapping `streamText`) would have
                    // filed every streamed call as UNKNOWN with no conversation / assistant.
                    // P2-12d — a sub-agent conversation carries a run attribution registered by
                    // SubAgentEngine; interactive turns resolve to null and keep today's context.
                    val usageAttribution = conversationId?.let { UsageRunContexts.get(it.toString()) }
                        coroutineScope {
                            val idleWatchdog = launch { watchStreamIdle(context, idleNotifier, processingStatus) }
                            try {
                                withContext(
                                    UsageCallContext(
                                        purpose = usageAttribution?.purpose
                                            ?: if (stepIndex > 0) UsagePurpose.TOOL_LOOP else UsagePurpose.MAIN,
                                        conversationId = conversationId?.toString(),
                                        assistantId = assistant.id.toString(),
                                        runId = usageAttribution?.runId,
                                        parentRunId = usageAttribution?.parentRunId,
                                    )
                                ) {
                                    providerImpl.streamText(
                                        providerSetting = provider,
                                        messages = attemptMessages,
                                        params = params
                                    )
                                }.abortIfSilent(
                                    firstElementTimeoutMs = firstOutputTimeoutMs,
                                    interChunkTimeoutMs = stallTimeoutMs,
                                    noFirstElement = {
                                        // A dead socket produces neither bytes nor an error; make
                                        // it an ordinary transport failure so retryWhen re-issues
                                        // the request on a fresh connection. Only reached before
                                        // ANY output, which is exactly when a retry is safe.
                                        IOException(
                                            "Model stream produced no output within " +
                                                "${firstOutputTimeoutMs / 1000}s"
                                        )
                                    },
                                    stalled = {
                                        // Reached with the reply already under way: the retry
                                        // policy refuses to re-run the turn here (that would
                                        // duplicate visible text), so this failure is what feeds
                                        // the continue / restart path instead.
                                        IOException(
                                            "Model stream went silent for " +
                                                "${stallTimeoutMs / 1000}s after its first output"
                                        )
                                    },
                                ).onCompletion { cause ->
                                    // Some SSE implementations report an abruptly closed socket through onClosed
                                    // without an exception. Treat a clean close with no chunks at all as a transport
                                    // failure so the retry policy can recover a background continuation. A clean
                                    // close after chunks arrived but none produced parseable parts is a permanent
                                    // condition (unrecognized part shapes), not a transport hiccup, so it must not
                                    // burn retries - log it and let the generation end normally with an empty reply.
                                    if (cause == null && shouldReportEmptyGenerationStream(receivedAnyChunk)) {
                                        throw IOException("Model stream closed without meaningful output")
                                    }
                                    if (cause == null && receivedAnyChunk && !receivedMeaningfulOutput) {
                                        Log.w(
                                            TAG,
                                            "streamText: stream closed after chunks arrived but none contained " +
                                                "parseable parts; ending without retry",
                                        )
                                    }
                                }.retryWhen { cause, retryAttempt ->
                                    val shouldRetry = shouldRetryGenerationStreamFailure(
                                        failure = cause,
                                        retryAttempt = retryAttempt,
                                        maxRetries = params.maxStreamRetries,
                                        receivedMeaningfulOutput = receivedMeaningfulOutput,
                                    )
                                    if (shouldRetry) {
                                        // A new attempt is about to start collecting from scratch: reset the
                                        // per-attempt "did anything arrive" flag so onCompletion's transport-failure
                                        // check reflects this attempt, not a chunk seen in an earlier one.
                                        receivedAnyChunk = false
                                        idleNotifier.onAttemptStart()
                                        // Drop the empty parts the failed attempt's Start markers left
                                        // behind, and the handler's id->index map that points at them.
                                        messages = messagesForStreamRetry(
                                            current = messages,
                                            attemptStart = attemptStartMessages,
                                            receivedMeaningfulOutput = receivedMeaningfulOutput,
                                        )
                                        streamChunkHandler = StreamChunkHandler(model)
                                        onUpdateMessages(messages)
                                        val delayMs = generationStreamRetryDelayMs(retryAttempt, cause)
                                        processingStatus.value = retryStatusText(
                                            context = context,
                                            retryNumber = retryAttempt + 1,
                                            maxRetries = params.maxStreamRetries,
                                            failure = cause,
                                        )
                                        Log.w(
                                            TAG,
                                            "streamText: retrying after failure " +
                                                "(${retryAttempt + 1}/${params.maxStreamRetries}) in ${delayMs}ms",
                                            cause,
                                        )
                                        delay(delayMs)
                                    }
                                    shouldRetry
                                }.collect {
                                    // 用户插话：立刻结束当前 step，让下一 step 带着新指令重新请求。
                                    // 已流出的文本由 catch 分支正常收尾后保留。
                                    if (hasPendingSteer()) throw SteerInterrupt()
                                    receivedAnyChunk = true
                                    val meaningful = isMeaningfulStreamChunk(it)
                                    if (meaningful) {
                                        receivedMeaningfulOutput = true
                                        everReceivedMeaningfulOutput = true
                                        clearRetryStatus(processingStatus)
                                    }
                                    idleNotifier.onChunk(meaningful)
                                    if (it is StreamChunk.Finish) finishReason = it.finishReason
                                    messages = streamChunkHandler.handle(messages, it)
                                    onUpdateMessages(messages)
                                }
                            } finally {
                                idleWatchdog.cancel()
                            }
                        }
                        // Truncated: the stream ended normally but the provider reported it hit
                        // the output cap (`length` / `max_tokens` / `incomplete`). The half
                        // answer is valid — continue into the SAME assistant message rather than
                        // handing it back as if it were complete. Tool-call partials are refused
                        // by canContinueTruncatedPartial (a tool call must be executed, not
                        // continued as text).
                        if (canContinueTruncatedPartial(messages.lastOrNull()) &&
                            shouldContinueTruncatedReply(
                                finishReason = finishReason,
                                receivedMeaningfulOutput = receivedMeaningfulOutput,
                                continuationsUsed = truncatedContinuationsUsed,
                            )
                        ) {
                            truncatedContinuationsUsed++
                            processingStatus.value = truncatedContinueStatusText(
                                context = context,
                                number = truncatedContinuationsUsed,
                                max = MAX_TRUNCATION_CONTINUATIONS,
                            )
                            Log.w(
                                TAG,
                                "streamText: continuing a truncated reply " +
                                    "($truncatedContinuationsUsed/$MAX_TRUNCATION_CONTINUATIONS, " +
                                    "finishReason=$finishReason)",
                            )
                            continue
                        }
                        // The stream finished normally: leave the attempt loop. Without this the
                        // `while (true)` above immediately re-issues the very same request, so a
                        // plain reply never ends (and a tool-call reply never reaches the tool).
                        break
                    } catch (failure: Throwable) {
                        if (failure is SteerInterrupt) {
                            Log.i(TAG, "streamText: step #$stepIndex interrupted by user steer")
                            steered = true
                            break
                        }
                        // Only a plain-text partial can be continued; a half-streamed tool call
                        // would produce a dangling call and no result, which providers reject.
                        val partial = messages.lastOrNull()
                            ?.takeIf { it.role == MessageRole.ASSISTANT }
                        if (canContinueFromPartial(partial) &&
                            shouldContinueGenerationStream(
                                failure = failure,
                                receivedMeaningfulOutput = receivedMeaningfulOutput,
                                continuationsUsed = continuationsUsed,
                            )
                        ) {
                            continuationsUsed++
                            processingStatus.value = continueStatusText(
                                context = context,
                                number = continuationsUsed,
                                max = MAX_STREAM_CONTINUATIONS,
                            )
                            Log.w(
                                TAG,
                                "streamText: continuing after a mid-stream failure " +
                                    "($continuationsUsed/$MAX_STREAM_CONTINUATIONS)",
                                failure,
                            )
                            continue
                        }
                        if (shouldRestartGenerationStreamAfterPartial(
                                failure = failure,
                                receivedMeaningfulOutput = everReceivedMeaningfulOutput,
                                alreadyRestarted = restartedAfterPartial,
                            )
                        ) {
                            restartedAfterPartial = true
                            continuationsUsed = 0
                            truncatedContinuationsUsed = 0
                            messages = preStreamMessages
                            onUpdateMessages(preStreamMessages)
                            Log.w(
                                TAG,
                                "streamText: restarting the reply after a mid-stream failure",
                                failure,
                            )
                            continue
                        }
                        throw failure
                    }
                }
            } else {
                aiLoggingManager.addLog(
                    AILogging.Generation(
                        params = params,
                        messages = messages,
                        providerSetting = provider,
                        stream = false
                    )
                )
                var nonStreamTruncationsUsed = 0
                while (true) {
                    val attemptMessages = if (nonStreamTruncationsUsed == 0) {
                        internalMessages
                    } else {
                        continuationRequestMessages(internalMessages, messages)
                    }
                    val result = retryGenerationTransportRequest(
                        maxRetries = params.maxStreamRetries,
                        onRetry = { retryNumber, failure ->
                            processingStatus.value = retryStatusText(
                                context = context,
                                retryNumber = retryNumber,
                                maxRetries = params.maxStreamRetries,
                                failure = failure,
                            )
                        },
                    ) {
                        val usageAttribution = conversationId?.let { UsageRunContexts.get(it.toString()) }
                        withContext(
                            UsageCallContext(
                                purpose = usageAttribution?.purpose
                                    ?: if (stepIndex > 0) UsagePurpose.TOOL_LOOP else UsagePurpose.MAIN,
                                conversationId = conversationId?.toString(),
                                assistantId = assistant.id.toString(),
                                runId = usageAttribution?.runId,
                                parentRunId = usageAttribution?.parentRunId,
                            )
                        ) { providerImpl.generateText(
                            providerSetting = provider,
                            messages = attemptMessages,
                            params = params,
                        ) }
                    }
                    // handleTextGenerationResult merges an ASSISTANT result into the trailing
                    // ASSISTANT message (text concatenated in place), so a continuation lands in
                    // the same bubble exactly like the streaming path.
                    messages = messages.handleTextGenerationResult(result = result, model = model)
                    onUpdateMessages(messages)
                    if (canContinueTruncatedPartial(messages.lastOrNull()) &&
                        shouldContinueTruncatedReply(
                            finishReason = result.finishReason,
                            receivedMeaningfulOutput = true,
                            continuationsUsed = nonStreamTruncationsUsed,
                        )
                    ) {
                        nonStreamTruncationsUsed++
                        processingStatus.value = truncatedContinueStatusText(
                            context = context,
                            number = nonStreamTruncationsUsed,
                            max = MAX_TRUNCATION_CONTINUATIONS,
                        )
                        Log.w(
                            TAG,
                            "generateText(non-stream): continuing a truncated reply " +
                                "($nonStreamTruncationsUsed/$MAX_TRUNCATION_CONTINUATIONS, " +
                                "finishReason=${result.finishReason})",
                        )
                        continue
                    }
                    break
                }
            }
        } finally {
            processingStatus.value = null
        }
        return steered
    }

    /**
     * T-05 / (3) — run an idempotent READ-ONLY tool with a bounded number of retries when an
     * attempt fails transiently.
     *
     * Only reached when the assistant opted in via
     * [me.rerere.myagent.data.model.Assistant.enableToolExecutionRetry] AND
     * [ToolExecutionRetryPolicy.isIdempotentReadOnly] accepts the call — for `web_fetch` that
     * means its arguments were inspected and the verb is GET/HEAD (T-11). With the flag off the
     * caller's single-attempt path stays byte-identical. Two failure shapes are retried:
     *  - a thrown transient exception (socket timeout / IO / retryable HTTP status), and
     *  - a returned transient error envelope — most local network tools swallow the failure
     *    into `{"error":"timeout"|"network_error"}` instead of throwing, so an exception-only
     *    retry would never fire for the very tools this exists for.
     * Cancellation always propagates, and the wall-clock turn budget still bounds every attempt,
     * so retries can never carry a turn past its budget.
     */
    private suspend fun executeReadOnlyToolWithRetry(
        toolDef: Tool,
        args: kotlinx.serialization.json.JsonElement,
        turnStartMs: Long,
        firstAttemptRemainingMs: Long,
        toolTimeoutMs: Long? = null,
    ): List<UIMessagePart> {
        // The tool's own ceiling covers ALL attempts: a retry must not re-grant it. Tracked
        // from this call's start so attempt 2+ sees what is left of it.
        val toolStartMs = android.os.SystemClock.elapsedRealtime()
        val outcome = ToolExecutionRetryPolicy.runWithRetries(
            firstAttemptRemainingMs = firstAttemptRemainingMs,
            remainingMsProvider = {
                val now = android.os.SystemClock.elapsedRealtime()
                val turnLeft = ToolRuntimeLimits.turnBudgetMs - (now - turnStartMs)
                val toolLeft = toolTimeoutMs?.let { it - (now - toolStartMs) } ?: Long.MAX_VALUE
                minOf(turnLeft, toolLeft)
            },
            execute = { budgetMs -> withTimeoutOrNull(budgetMs) { toolDef.execute(args) } },
            onRetry = { attemptNumber, failure ->
                Log.w(
                    TAG,
                    "generateText: ${toolDef.name} transient failure, retrying " +
                        "($attemptNumber/${ToolExecutionRetryPolicy.MAX_RETRIES})",
                    failure,
                )
            },
        )
        return when (outcome) {
            is ToolExecutionRetryPolicy.RetryOutcome.Completed -> outcome.output
            is ToolExecutionRetryPolicy.RetryOutcome.Failed -> throw outcome.failure
            is ToolExecutionRetryPolicy.RetryOutcome.TimedOut -> {
                val now = android.os.SystemClock.elapsedRealtime()
                val ownTimeout = toolTimeoutMs != null && (now - toolStartMs) >= toolTimeoutMs
                Log.w(TAG, "generateText: ${toolDef.name} cancelled — ${if (ownTimeout) "its own ${toolTimeoutMs}ms timeout" else "wall-clock budget"} exhausted mid-execution")
                listOf(UIMessagePart.Text(json.encodeToString(buildJsonObject {
                    put("error", JsonPrimitive(if (ownTimeout) "tool_cancelled_timeout" else "tool_cancelled_wall_clock"))
                    put(
                        "detail",
                        JsonPrimitive(
                            if (ownTimeout) {
                                "tool execution exceeded its own ${toolTimeoutMs}ms timeout"
                            } else {
                                "tool execution exceeded the ${ToolRuntimeLimits.turnBudgetMs / 1000}s turn budget"
                            }
                        )
                    )
                })))
            }
            is ToolExecutionRetryPolicy.RetryOutcome.BudgetExhausted -> {
                Log.w(TAG, "generateText: ${toolDef.name} skipped — wall-clock budget already exceeded")
                listOf(UIMessagePart.Text(json.encodeToString(buildJsonObject {
                    put("error", JsonPrimitive("tool_cancelled_wall_clock"))
                    put("detail", JsonPrimitive("turn budget exceeded before tool started"))
                })))
            }
        }
    }

    /**
     * 插件 `after_tool` 钩子：让插件后处理工具交回模型的文本（去控制字符、压缩、抽取）。
     *
     * 只处理「单个 Text 结果」。带图片/附件的多段结果原样返回 —— 那是有用载荷，一个文本
     * 钩子不该有机会把它吞成一行字符串。钩子自己失败/超时由 registry 兜住（返回原文本）。
     */
    private suspend fun applyAfterToolHook(
        toolName: String,
        argsJson: String,
        parts: List<UIMessagePart>,
    ): List<UIMessagePart> {
        val text = (parts.singleOrNull() as? UIMessagePart.Text)?.text ?: return parts
        if (text.isEmpty()) return parts
        val replaced = runCatching {
            pluginRegistry.runAfterToolHook(toolName, argsJson, text)
        }.onFailure {
            Log.w(TAG, "plugin after_tool hook failed", it)
        }.getOrDefault(text)
        if (replaced == text) return parts
        return listOf(UIMessagePart.Text(replaced))
    }

    private fun maybeTruncateToolOutput(
        toolCallId: String,
        output: List<UIMessagePart>,
        hasShellAccess: Boolean,
        maxTokens: Int? = null,
        ccrEnabled: Boolean = true,
    ): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val nonTextParts = output.filter { it !is UIMessagePart.Text }
        val totalChars = textParts.sumOf { it.text.length }

        // ONE budget, not two gates in series.
        //
        // This used to be a token budget (only when the assistant set one) followed by a fixed
        // 32 KB *character* ceiling that applied only with a workspace shell. The two were
        // unrelated units, so the effective limit depended on the assistant's settings AND on
        // whether an unrelated tool happened to be enabled: with a shell and no token budget
        // the only limit was ~10k tokens of ASCII (and far more for CJK, where one character is
        // one token); without a shell there was no limit at all.
        //
        // It is now a single token budget. A positive value trims to it; 0 or a negative value
        // is an explicit opt-out; `null` (a store written before the default existed, or a
        // caller that has no assistant) falls back to [FALLBACK_TOOL_RESULT_MAX_TOKENS] rather
        // than shipping the payload verbatim. Over-budget output is never lost: it is spilled
        // to the CCR pool under a content-addressed handle and the result keeps a head/tail
        // preview plus the read-back instructions.
        val budget = when {
            maxTokens == null -> FALLBACK_TOOL_RESULT_MAX_TOKENS
            maxTokens > 0 -> maxTokens
            else -> return output
        }

        val fullText = textParts.joinToString("\n") { it.text }
        val originalTokens = ContextCompactionPlanner.estimateTokens(fullText)
        if (originalTokens <= budget) return output

        Log.i(
            TAG,
            "maybeTruncateToolOutput: tool $toolCallId is $originalTokens tokens, " +
                "budget ${budget}; compressing"
        )

        // CCR pool path: content-addressed spill + smart preview. Falls back to the plain
        // head/tail truncation below when the pool cannot be written — a disk problem must
        // never fail the tool call itself.
        if (ccrEnabled) {
            val compressed = runCatching {
                val kind = ToolOutputPool.detectKind(fullText)
                val headBudgetTokens = (budget * 0.6).toInt()
                val tailBudgetTokens = budget - headBudgetTokens
                val preview = ToolOutputPool.smartPreview(
                    fullText = fullText,
                    headChars = charsForTokenBudget(fullText, headBudgetTokens, fromEnd = false),
                    tailChars = charsForTokenBudget(fullText, tailBudgetTokens, fromEnd = true),
                    kind = kind,
                )
                val handle = ToolOutputPool.handleOf(fullText)
                // 与 spillToolOutput 同一目录契约：filesDir/tool_outputs ↔ /tool_outputs/
                val poolDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
                val poolFile = File(poolDir, "ccr-$handle.txt")
                if (!poolFile.exists()) poolFile.writeText(fullText)
                val totalLines = fullText.lines().size
                val notice = buildString {
                    appendLine("[Tool output compressed to the ${budget}-token budget]")
                    appendLine("[Original: $totalChars characters / $totalLines lines, kind=$kind]")
                    appendLine(
                        ToolOutputPool.handleNotice(
                            handle, "/tool_outputs/ccr-$handle.txt", totalLines, totalChars, kind
                        )
                    )
                    if (!hasShellAccess) {
                        appendLine("[No workspace shell on this turn: re-run the tool with a narrower scope to see more.]")
                    }
                    appendLine()
                    append(preview)
                }
                Log.i(TAG, "maybeTruncateToolOutput: CCR pool tool $toolCallId ($totalChars chars, kind=$kind, handle=$handle)")
                listOf(UIMessagePart.Text(notice)) + nonTextParts
            }.getOrNull()
            if (compressed != null) return compressed
        }

        val outcome = truncateToolResult(text = fullText, maxTokens = budget)
        val fileName = spillToolOutput(toolCallId, fullText)
        return listOf(
            UIMessagePart.Text(
                buildBudgetedTruncationNotice(
                    totalChars = totalChars,
                    fileName = fileName,
                    showShellHints = hasShellAccess,
                    budgetTokens = budget,
                    body = outcome.text,
                )
            )
        ) + nonTextParts
    }

    /**
     * Spills the full tool output to `/tool_outputs/<toolCallId>.txt` and returns the file name,
     * or null when the write fails (read-only storage, disk full). Callers degrade to truncating
     * without a spill — losing the tail of a log must never fail the tool call itself.
     */
    private fun spillToolOutput(toolCallId: String, fullText: String): String? = runCatching {
        val fileName = "${toolCallId}.txt"
        val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
        File(outputDir, fileName).writeText(fullText)
        fileName
    }.getOrNull()

    /**
     * Header for a budget-trimmed tool result. The `cat`/`grep` hints are only advertised when a
     * workspace shell is actually on the table this turn — pointing the model at a path it cannot
     * read is worse than saying nothing.
     */
    private fun buildBudgetedTruncationNotice(
        totalChars: Int,
        fileName: String?,
        showShellHints: Boolean,
        budgetTokens: Int,
        body: String,
    ): String = buildString {
        appendLine("[Tool output truncated to fit the ${budgetTokens}-token per-result budget]")
        appendLine("[Original size: $totalChars characters]")
        if (fileName != null) {
            appendLine("Full output saved to: /tool_outputs/$fileName")
            if (showShellHints) {
                appendLine("Use shell to read: `cat /tool_outputs/$fileName`")
                appendLine("Use shell to search: `grep \"pattern\" /tool_outputs/$fileName`")
            }
        } else {
            appendLine("Full output could not be saved to disk; the trimmed text below is all that remains.")
        }
        appendLine()
        append(body)
    }

}
