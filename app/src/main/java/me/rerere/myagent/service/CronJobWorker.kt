package me.rerere.myagent.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.agentrun.AgentRun
import me.rerere.myagent.data.agentrun.AgentRunKind
import me.rerere.myagent.data.agentrun.AgentRunRepository
import me.rerere.myagent.data.agentrun.AgentRunStatus
import me.rerere.myagent.data.ai.tools.HeadlessConversations
import me.rerere.myagent.data.ai.AssistantResolver
import me.rerere.myagent.data.ai.ToolSurfaceResolver
import me.rerere.myagent.data.ai.tools.LocalTools
import me.rerere.myagent.data.datastore.SettingsStore
import me.rerere.myagent.data.db.entity.ScheduledJobEntity
import me.rerere.myagent.data.db.entity.ScheduledJobRunEntity
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.repository.ConversationRepository
import me.rerere.myagent.data.repository.ScheduledJobRepository
import me.rerere.myagent.data.repository.ScheduledJobRunRepository
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "CronJobWorker"

/** Outer bound on how long after [startedAtMs] a WorkManager replay can plausibly arrive. */
internal const val REPLAY_WINDOW_MS = 10L * 60_000L

/**
 * Prepended to every cron LLM-mode prompt. Models otherwise treat a `post_notification`
 * call as "done" and leave a terse chat reply, but the reply IS what the user reads when
 * they tap that notification (it deep-links back to this conversation), so it has to
 * carry the full result, not the notification.
 */
private const val CRON_DELIVERY_DIRECTIVE = "[System] Your full text reply to this task is saved to a conversation the user can open in the app, including by tapping any notification you post (the notification deep-links to this conversation). ALWAYS write your complete result as your reply here. If you also call post_notification, keep the notification a short alert and still include the full content in your reply. Do not rely on writing files or external channels for the user to read the result: your reply in this conversation is the record."

/**
 * Wait for the ChatService generation job on [flow] to terminate (transition to null)
 * within a wall-clock [timeoutMs] cap. Returns `true` on natural completion, `false` if
 * the cap fired first.
 *
 * The `Unit` sentinel is load-bearing: `.first { it == null }` returns the matched value
 * (null), and `withTimeoutOrNull` also returns null on timeout. Without the sentinel the
 * two outcomes are indistinguishable — every successful LLM-mode cron run was
 * misclassified as `timed_out` until this fix. (SubAgentEngine carries the same fix
 * inline; this helper exists so a JVM unit test can pin the contract.)
 */
internal suspend fun awaitGenerationTerminal(
    flow: Flow<Job?>,
    timeoutMs: Long,
): Boolean {
    val completed: Unit? = withTimeoutOrNull(timeoutMs) {
        flow.first { it == null }
        Unit
    }
    return completed != null
}

/**
 * Turn an [awaitGenerationTerminal] result into the LLM-mode run outcome, stopping the
 * still-running generation on timeout via [stop]. Left uncalled, a timed-out generation
 * keeps burning tokens indefinitely, and a later fire of the same job can start a second
 * parallel generation while the first is still going. [stop] is responsible for its own
 * failure handling (see the call site in [CronJobWorker.runLlm]) — this function only
 * guarantees it is invoked before the timeout is reported. Split out (like
 * [awaitGenerationTerminal]) so a JVM test can pin the stop-on-timeout contract without a
 * live ChatService.
 */
internal suspend fun finishRunLlm(
    completed: Boolean,
    convId: Uuid,
    stop: suspend () -> Unit,
): Triple<String, String?, Uuid?> {
    if (!completed) {
        stop()
        return Triple("timed_out", "llm turn exceeded 15min", convId)
    }
    return Triple("success", null, convId)
}

/**
 * The slot to stamp into the run row. Manual fires (trigger_job_now) happen at nowMs and
 * are NOT bound to any scheduled slot — stamping them with [jobNextRunAtMs] would poison
 * the next regular fire's replay guard. Natural fires stamp the slot they were enqueued
 * for so a true WorkManager replay still matches.
 */
internal fun computeRunSlot(isManual: Boolean, jobNextRunAtMs: Long?, nowMs: Long): Long =
    if (isManual) nowMs else (jobNextRunAtMs ?: nowMs)

/**
 * A WorkManager replay re-fires the SAME enqueued work request, so a true replay's
 * [slotMs] matches the prior row's exactly AND its [nowMs] is within minutes of the prior
 * row's [ScheduledJobRunEntity.startedAtMs]. Both checks are required: matching slot alone
 * lets stale rows (e.g. a manual fire from yesterday) suppress today's regular fire.
 */
internal fun shouldSuppressAsReplay(
    priorRow: ScheduledJobRunEntity?,
    slotMs: Long,
    nowMs: Long,
    windowMs: Long = REPLAY_WINDOW_MS,
): Boolean {
    if (priorRow == null) return false
    if (priorRow.scheduledAtMs != slotMs) return false
    if (priorRow.outcome == "concurrent_skip" || priorRow.outcome == "skipped_catchup") return false
    return priorRow.startedAtMs >= nowMs - windowMs
}

/**
 * Ceiling on how many run-history rows a single job's max_runs can force [trim] to retain.
 * schedule_job only validates max_runs >= 1 (ScheduleJobValidator), so without this cap
 * historyRetentionFor scales with an unbounded max_runs and trim(keep=...) would retain the
 * job's run history essentially forever — the same class of unbounded-row-growth bug
 * [CatchupPlanner.SKIPPED_ROWS_CAP] bounds on the catchup side.
 */
internal const val MAX_HISTORY_RETENTION = 1000

/**
 * How many run-history rows [ScheduledJobRunDao.trim] must retain for max_runs enforcement
 * to stay correct. boundsExpired() derives the job's progress from
 * [ScheduledJobRunRepository.countSuccessful], which only sees rows that survived trim() —
 * trimming below [maxRuns] silently caps the achievable success count at the trim floor, so
 * a job configured for e.g. 150 runs would fire forever once history reaches 100 rows.
 */
internal fun historyRetentionFor(maxRuns: Int?, baseline: Int = 100): Int =
    maxOf(baseline, maxRuns ?: 0).coerceAtMost(MAX_HISTORY_RETENTION)

/** Domain outcome of a fire that parked on an `ask_user` question — not yet a success. */
internal const val AWAITING_ANSWER_OUTCOME = "awaiting_answer"

/** Domain outcome once the person answered that question: the answer resumed the work. */
internal const val ANSWERED_RUN_OUTCOME = "success"

/** The envelope `ask_user` returns when no interactive surface exists. */
private const val ASK_USER_PENDING_MARKER = "ask_user_pending"

/**
 * True when [messages] still carry an unanswered `ask_user` envelope: the tool result holds the
 * `ask_user_pending` marker and no answer has been recorded. The conversation is the only durable
 * record of that question, so both the run outcome and the answered-run reconciliation derive
 * their verdict from it instead of guessing from the model's prose. Pure so the check can be
 * unit-tested without a repository.
 */
internal fun parksOnQuestion(messages: List<UIMessage>): Boolean =
    messages.flatMap { message -> message.parts }
        .filterIsInstance<UIMessagePart.Tool>()
        .any { tool ->
            tool.toolName == me.rerere.myagent.data.ai.tools.ToolApprovalPolicy.ASK_USER_TOOL_NAME &&
                tool.output.filterIsInstance<UIMessagePart.Text>()
                    .any { part -> part.text.contains(ASK_USER_PENDING_MARKER) }
        }

/**
 * Does [row] have to be counted as a success now that its conversation was answered?
 *
 * Only rows that are still `awaiting_answer` and belong to an answered conversation: the fire
 * delivered its work as soon as the answer resumed it. Leaving the row at `awaiting_answer`
 * permanently undercounts `runs_so_far` (the UI keeps saying "waiting for your answer" after
 * the answer arrived) and, worse, `countSuccessful` never sees it so a job with `max_runs`
 * keeps firing past its cap.
 */
internal fun shouldMarkAnsweredRunSuccessful(
    row: ScheduledJobRunEntity,
    answeredConversationIds: Set<String>,
): Boolean = row.outcome == AWAITING_ANSWER_OUTCOME &&
    row.conversationId != null &&
    row.conversationId in answeredConversationIds

/**
 * `runs_so_far` / `enabled` for a job after a reconciled success. The count is *derived* from
 * the authoritative success count (same rule the fire path uses for a normal success), never
 * incremented, so a replay and a reconciliation together cannot drift past `max_runs`.
 */
internal fun ScheduledJobEntity.afterAnsweredRunCounted(successCount: Int): ScheduledJobEntity {
    val capReached = maxRuns != null && successCount >= maxRuns
    return copy(
        runsSoFar = successCount,
        enabled = if (capReached) false else enabled,
    )
}

/**
 * The slice of cron persistence the answered-run reconciliation needs. An interface (not the
 * concrete repositories) so the reconciliation is unit-testable on the JVM with a list-backed
 * fake: flipping a row, re-counting successes and switching the job off must be observed as
 * one ordered sequence.
 */
internal interface CronAnsweredRunStore {
    suspend fun updateRun(row: ScheduledJobRunEntity)
    suspend fun countSuccessful(jobId: String): Int
    suspend fun updateJob(job: ScheduledJobEntity)
    fun cancelSchedule(jobId: String)
}

/** Production [CronAnsweredRunStore] over the real Room repositories + WorkManager scheduler. */
internal class RepositoryCronAnsweredRunStore(
    private val jobRepo: ScheduledJobRepository,
    private val runRepo: ScheduledJobRunRepository,
    private val scheduler: CronJobScheduler,
) : CronAnsweredRunStore {
    override suspend fun updateRun(row: ScheduledJobRunEntity) = runRepo.update(row)
    override suspend fun countSuccessful(jobId: String) = runRepo.countSuccessful(jobId)
    override suspend fun updateJob(job: ScheduledJobEntity) = jobRepo.update(job)
    override fun cancelSchedule(jobId: String) = scheduler.cancel(jobId)
}

/** What one reconciliation pass changed. */
internal data class CronAnswerReconciliation(
    /** Domain rows flipped from `awaiting_answer` to `success`. */
    val flipped: Int,
    /** The job after re-deriving progress — callers continue with this row, not the stale one. */
    val job: ScheduledJobEntity,
)

/**
 * Count the runs of [job] that were parked on a question and have now been answered.
 *
 * [answeredConversationIds] is the evidence: at reply time the caller knows the conversation the
 * person just answered in; at fire time the caller has already compared each parked run's
 * conversation with its current `ask_user` state (see [CronJobWorker]). When the cap is reached
 * the job is switched off *and* its already-enqueued next fire is cancelled, so `max_runs` is not
 * overshot by one.
 */
internal suspend fun reconcileAnsweredCronRuns(
    store: CronAnsweredRunStore,
    job: ScheduledJobEntity,
    recentRuns: List<ScheduledJobRunEntity>,
    answeredConversationIds: Set<String>,
): CronAnswerReconciliation {
    val answered = recentRuns.filter { shouldMarkAnsweredRunSuccessful(it, answeredConversationIds) }
    if (answered.isEmpty()) return CronAnswerReconciliation(flipped = 0, job = job)

    answered.forEach { row ->
        store.updateRun(row.copy(outcome = ANSWERED_RUN_OUTCOME, errorMessage = null))
    }
    val successCount = store.countSuccessful(job.id)
    val updated = job.afterAnsweredRunCounted(successCount)
    store.updateJob(updated)
    if (!updated.enabled && job.enabled) {
        store.cancelSchedule(job.id)
    }
    return CronAnswerReconciliation(flipped = answered.size, job = updated)
}

/**
 * Cron ledger rows carry `jobId:scheduledAtMs` as their domain id (see the `AgentRun.domainId`
 * contract); the job id itself is a UUID and never contains a colon.
 */
internal fun cronJobIdOf(run: AgentRun): String? =
    if (run.kind != AgentRunKind.Cron.wire) null
    else run.domainId.substringBeforeLast(':', missingDelimiterValue = "").takeIf { it.isNotBlank() }

/**
 * The seam ChatService calls when a reply closed a parked `awaiting_answer` ledger row: the
 * cron domain row must stop saying "waiting for your answer", and the job's success count /
 * max_runs bookkeeping must catch up. Lives here because this file owns cron's domain
 * vocabulary; ChatService only knows the ledger.
 *
 * Best-effort: a domain-sync failure must never break sending a message.
 */
internal object CronAnswerSync : KoinComponent {
    private val jobRepo: ScheduledJobRepository by inject()
    private val runRepo: ScheduledJobRunRepository by inject()
    private val scheduler: CronJobScheduler by inject()

    suspend fun onConversationAnswered(
        conversationId: Uuid,
        closedRuns: List<AgentRun>,
    ): Int = runCatching {
        val answered = setOf(conversationId.toString())
        val store = RepositoryCronAnsweredRunStore(jobRepo, runRepo, scheduler)
        closedRuns.mapNotNull(::cronJobIdOf).distinct().sumOf { jobId ->
            val job = jobRepo.getById(jobId) ?: return@sumOf 0
            val rows = runRepo.getRecent(jobId, historyRetentionFor(job.maxRuns))
            reconcileAnsweredCronRuns(store, job, rows, answered).flipped
        }
    }.onFailure {
        runCatching { Log.w(TAG, "CronAnswerSync failed for conversation $conversationId", it) }
    }.getOrDefault(0)
}

/**
 * Tracks which jobs currently have a worker actively running. Prevents two
 * concurrent fires from racing on the same job — the second one writes a
 * 'concurrent_skip' history row and returns immediately.
 */
private object CronJobRunningTracker {
    private val running = ConcurrentHashMap.newKeySet<String>()
    fun start(jobId: String): Boolean = running.add(jobId)
    fun stop(jobId: String) { running.remove(jobId) }
}

class CronJobWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val repo: ScheduledJobRepository by inject()
    private val runRepo: ScheduledJobRunRepository by inject()
    private val scheduler: CronJobScheduler by inject()
    private val chatService: ChatService by inject()
    private val conversationRepo: ConversationRepository by inject()
    private val settingsStore: SettingsStore by inject()
    private val localTools: LocalTools by inject()
    private val directRunner: DirectModeActionRunner by inject()
    private val agentRunRepo: AgentRunRepository by inject()

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val isManual = inputData.getBoolean(KEY_MANUAL, false)

        if (!CronJobRunningTracker.start(jobId)) {
            recordRun(jobId, scheduledAtMs = System.currentTimeMillis(),
                outcome = "concurrent_skip", mode = "?", convId = null, errorMessage = null)
            return Result.success()
        }

        val nowMs = System.currentTimeMillis()
        val runRowId = Uuid.random().toString()

        try {
            val storedJob = repo.getById(jobId) ?: return Result.success()
            if (!storedJob.enabled) return Result.success()

            // A previous fire of this job may have parked on an ask_user question and been
            // answered since (possibly while the process was dead, so no reply-time sync ran).
            // Count it before the bounds check: countSuccessful() is what max_runs is enforced
            // against, so skipping this lets the job fire past its cap and leaves the history
            // row lying about "waiting for your answer".
            val job = reconcileAnsweredRunsBeforeFire(storedJob)

            // Bounds re-check (defends against a stale enqueue surviving a job edit).
            if (boundsExpired(job, nowMs)) {
                repo.update(job.copy(enabled = false))
                return Result.success()
            }

            // Slot stamp: manual fires use nowMs (they aren't bound to a scheduled slot);
            // natural fires use job.nextRunAtMs so a true WorkManager replay can be detected.
            val scheduledAtMs = computeRunSlot(isManual, job.nextRunAtMs, nowMs)

            // Replay guard runs BEFORE the optimistic insert, else the insert self-matches.
            // Manual fires skip the guard so the user can always force a fresh fire.
            if (!isManual) {
                val priorRow = runRepo.getMostRecent(jobId)
                if (shouldSuppressAsReplay(priorRow, scheduledAtMs, nowMs)) {
                    Log.w(TAG, "doWork: suppressing likely WorkManager replay for $jobId " +
                            "(prior row ${priorRow!!.id} same scheduledAtMs=$scheduledAtMs outcome=${priorRow.outcome})")
                    runRepo.insert(ScheduledJobRunEntity(
                        id = runRowId,
                        jobId = jobId,
                        mode = job.mode,
                        scheduledAtMs = scheduledAtMs,
                        startedAtMs = nowMs,
                        finishedAtMs = nowMs,
                        outcome = "process_killed_replay",
                        conversationId = null,
                        errorMessage = "duplicate fire suppressed (prior run ${priorRow.id})",
                    ))
                    return Result.success()
                }
            }

            // Optimistic insert — outcome will be overwritten on completion.
            runRepo.insert(ScheduledJobRunEntity(
                id = runRowId,
                jobId = jobId,
                mode = job.mode,
                scheduledAtMs = scheduledAtMs,
                startedAtMs = nowMs,
                finishedAtMs = null,
                outcome = "success",                          // optimistic
                conversationId = null,
                errorMessage = null,
            ))

            // Phase 24 — open the cross-pillar ledger row alongside the domain detail row.
            // domain_id is keyed per-fire (jobId:slot) so a replay or a later fire of the
            // same job is a distinct ledger row. Best-effort: ledger failures never break the
            // cron run.
            val ledgerId = agentRunRepo.open(
                kind = AgentRunKind.Cron,
                domainId = "$jobId:$scheduledAtMs",
                metadata = buildJsonObject {
                    put("job_name", job.name)
                    put("mode", job.mode)
                    put("manual", isManual)
                },
            )

            val (outcome, errorMessage, convIdMaybe) = when (job.mode) {
                "llm"    -> runLlm(job, ledgerId)
                "direct" -> runDirect(job)
                else     -> Triple("failed", "unknown_mode:${job.mode}", null)
            }

            val awaitingAnswer = outcome == "success" &&
                convIdMaybe != null &&
                parkedOnQuestion(convIdMaybe)
            val effectiveOutcome = if (awaitingAnswer) "awaiting_answer" else outcome

            runRepo.update(ScheduledJobRunEntity(
                id = runRowId,
                jobId = jobId,
                mode = job.mode,
                scheduledAtMs = scheduledAtMs,
                startedAtMs = nowMs,
                finishedAtMs = System.currentTimeMillis(),
                outcome = effectiveOutcome,
                conversationId = convIdMaybe?.toString(),
                errorMessage = errorMessage?.take(500),
            ))

            // Phase 24 — mirror the terminal outcome into the cross-pillar ledger. Cron
            // outcomes map to: success → succeeded; a parked ask_user → awaiting_answer (the
            // run is alive as a question in a conversation); timed_out / failed / unknown →
            // failed. (concurrent_skip / skipped_catchup / process_killed_replay never reach
            // here — they early-return before the ledger row is opened.)
            if (awaitingAnswer) {
                // Not terminal: the row stays visible as "waiting for your answer".
                agentRunRepo.setStatus(ledgerId, AgentRunStatus.awaiting_answer)
            } else {
                agentRunRepo.markTerminal(
                    id = ledgerId,
                    status = if (effectiveOutcome == "success") AgentRunStatus.succeeded else AgentRunStatus.failed,
                    lastError = if (effectiveOutcome == "success") null
                    else "$effectiveOutcome: ${errorMessage.orEmpty()}",
                )
            }

            // Failure notification (post once per failure; the existing channel handles dedup).
            // A parked question is not a failure: it belongs in the run list, not a red toast.
            if (!awaitingAnswer && outcome != "success") {
                postFailureNotification(job.id, job.name, "$outcome: ${errorMessage.orEmpty()}")
            }

            // Manual fires (trigger_job_now) are bonus — they get a history row but
            // don't bump runs_so_far or lastRunAtMs (per spec Decision 13). The regular
            // schedule continues unaffected.
            if (!isManual) {
                // Derive runsSoFar from the authoritative success-count query (post-update,
                // so the final outcome is already committed) rather than incrementing the
                // cached field — this avoids runsSoFar drift after a replay.
                val newRunsSoFar = if (effectiveOutcome == "success") runRepo.countSuccessful(job.id)
                                   else job.runsSoFar
                val maxReached = job.maxRuns != null && newRunsSoFar >= job.maxRuns
                val updated = job.copy(
                    lastRunAtMs = nowMs,
                    runsSoFar = newRunsSoFar,
                    enabled = if (job.scheduleType == "once" || maxReached) false else job.enabled,
                )
                repo.update(updated)
                if (updated.enabled) scheduler.schedule(updated)
            }

            // Trim history at the end so this row's insert/update is reflected in the cap.
            runRepo.trim(jobId, keep = historyRetentionFor(job.maxRuns))

            return Result.success()
        } finally {
            CronJobRunningTracker.stop(jobId)
        }
    }

    /**
     * Checks whether a job has expired before executing.
     *
     * For max_runs we count actual 'success' rows in the DB rather than trusting
     * job.runsSoFar — this makes max_runs immune to the replay race where the process is
     * killed after the run row is inserted (outcome='success') but before repo.update()
     * persists runsSoFar+1. On replay, countSuccessful() sees the existing success row and
     * correctly reports the job as exhausted.
     */
    private suspend fun boundsExpired(job: ScheduledJobEntity, nowMs: Long): Boolean {
        if (job.endAtUnixMs != null && nowMs > job.endAtUnixMs) return true
        if (job.maxRuns != null) {
            val successCount = runRepo.countSuccessful(job.id)
            if (successCount >= job.maxRuns) return true
        }
        return false
    }

    /**
     * True when the run parked itself on an `ask_user` call: the tool result carries the
     * `ask_user_pending` envelope and no answer has been recorded. The conversation is the
     * only durable record of that question, so the ledger status is derived from it instead
     * of being guessed from the model's prose.
     */
    private suspend fun parkedOnQuestion(conversationId: Uuid): Boolean = runCatching {
        conversationRepo.getConversationById(conversationId)
            ?.let { parksOnQuestion(it.currentMessages) }
            ?: false
    }.getOrDefault(false)

    /**
     * Fire-time safety net for [CronAnswerSync]: the reply-time sync only runs when ChatService
     * closed the ledger row, which misses two real cases — the answer arrived while the process
     * was dead, or the ledger row was evicted before the reply. The only durable evidence left is
     * the conversation itself, so a parked run whose conversation still exists and no longer
     * holds a pending `ask_user` envelope was answered.
     *
     * A deleted conversation is NOT evidence of an answer: the row stays parked rather than
     * inflating the success count that `max_runs` is enforced against. Best-effort: a
     * reconciliation failure must not stop the fire that is due.
     */
    private suspend fun reconcileAnsweredRunsBeforeFire(job: ScheduledJobEntity): ScheduledJobEntity {
        return runCatching {
            val rows = runRepo.getRecent(job.id, historyRetentionFor(job.maxRuns))
            val parkedConversationIds = rows
                .filter { it.outcome == AWAITING_ANSWER_OUTCOME }
                .mapNotNull { it.conversationId }
                .distinct()
            if (parkedConversationIds.isEmpty()) return@runCatching job
            val answered = parkedConversationIds.filterTo(mutableSetOf()) { conversationId ->
                val id = runCatching { Uuid.parse(conversationId) }.getOrNull()
                    ?: return@filterTo false
                answeredSinceParked(id)
            }
            if (answered.isEmpty()) return@runCatching job
            reconcileAnsweredCronRuns(
                store = RepositoryCronAnsweredRunStore(repo, runRepo, scheduler),
                job = job,
                recentRuns = rows,
                answeredConversationIds = answered,
            ).job
        }.onFailure {
            Log.w(TAG, "reconcileAnsweredRunsBeforeFire failed for ${job.id}", it)
        }.getOrDefault(job)
    }

    /** Conversation still exists and its `ask_user` envelope is no longer pending. */
    private suspend fun answeredSinceParked(conversationId: Uuid): Boolean = runCatching {
        val conversation = conversationRepo.getConversationById(conversationId)
            ?: return@runCatching false
        !parksOnQuestion(conversation.currentMessages)
    }.getOrDefault(false)

    private suspend fun runLlm(job: ScheduledJobEntity, ledgerId: String): Triple<String, String?, Uuid?> {
        val prompt = job.prompt ?: return Triple("failed", "missing_prompt_for_llm_mode", null)
        val assistantUuid = runCatching { Uuid.parse(job.assistantId) }.getOrNull()
            ?: return Triple("failed", "bad_assistant_id:${job.assistantId}", null)

        val conv = Conversation.ofId(
            id = Uuid.random(),
            assistantId = assistantUuid,
            newConversation = true,
        ).copy(title = "[Scheduled] ${job.name}")
        conversationRepo.insertConversation(conv)
        // Phase 24 — bind the ledger row to the conversation the moment the conversation
        // exists, not after the run. The old after-the-run bind meant a process kill mid-run
        // left the ledger row with no conversation id, so the boot-recovery sweep had nowhere
        // to deliver its "verify before repeating" note: the interrupted side effect was
        // re-run blindly on the next fire. Best-effort, like every ledger write.
        agentRunRepo.attachConversationId(ledgerId, conv.id.toString())
        chatService.initializeConversation(conv.id)
        HeadlessConversations.mark(conv.id)
        try {
            chatService.sendMessage(conv.id, listOf(UIMessagePart.Text(CRON_DELIVERY_DIRECTIVE + "\n\n" + prompt)))
            // Wait for the generation job to clear, with a 15-min wall-clock cap.
            // See awaitGenerationTerminal's KDoc for the Unit-sentinel rationale.
            val completed = awaitGenerationTerminal(
                flow = chatService.getGenerationJobStateFlow(conv.id),
                timeoutMs = 15L * 60_000L,
            )
            return finishRunLlm(completed, conv.id) {
                runCatching { chatService.stopGeneration(conv.id) }
                    .onFailure { Log.w(TAG, "runLlm: stopGeneration failed after timeout for ${job.id}", it) }
            }
        } catch (t: Throwable) {
            return Triple("failed", "${t::class.simpleName}: ${t.message.orEmpty()}", conv.id)
        } finally {
            HeadlessConversations.unmark(conv.id)
        }
    }

    private suspend fun runDirect(job: ScheduledJobEntity): Triple<String, String?, Uuid?> {
        // Replay idempotency guard: if WorkManager replays this worker after a process kill,
        // a run row for this job will already exist with a very recent startedAtMs.
        // Treat any non-skip row created within the last 5 minutes as a duplicate and bail.
        val actionsJson = job.actionsJson ?: return Triple("failed", "missing_actions_for_direct_mode", null)
        val parsed = DirectModeActionRunner.parse(actionsJson).getOrElse {
            return Triple("failed", "actions_parse:${(it as? DirectModeActionRunner.ParseError)?.code ?: it.message}", null)
        }
        // Tool list scoped to the job's assistant — same path ChatService uses.
        val assistantUuid = runCatching { Uuid.parse(job.assistantId) }.getOrNull()
            ?: return Triple("failed", "bad_assistant_id:${job.assistantId}", null)
        val settings = settingsStore.settingsFlow.first()
        val assistant = AssistantResolver.byId(settings, assistantUuid)
            ?: return Triple("failed", "assistant_not_found", null)
        // Headless context — sub-agent recursion guard fires from this dispatch path so
        // a cron job's direct-mode action sequence cannot itself spawn a sub-agent.
        val tools = ToolSurfaceResolver.resolve(
            localTools = localTools,
            assistant = assistant,
            context = ToolSurfaceResolver.headlessContext(assistantUuid),
        )
        val seq = directRunner.run(parsed, tools)
        return Triple(seq.finalOutcome, seq.errorMessage, null)
    }

    private suspend fun recordRun(
        jobId: String,
        scheduledAtMs: Long,
        outcome: String,
        mode: String,
        convId: Uuid?,
        errorMessage: String?,
    ) {
        // Used for the concurrent_skip early return only. doWork() is already a suspend
        // function on the worker's dispatcher, so this insert runs inline. No runBlocking
        // bridge needed (which would have blocked the worker thread).
        runCatching {
            runRepo.insert(ScheduledJobRunEntity(
                id = Uuid.random().toString(),
                jobId = jobId,
                mode = mode,
                scheduledAtMs = scheduledAtMs,
                startedAtMs = scheduledAtMs,
                finishedAtMs = scheduledAtMs,
                outcome = outcome,
                conversationId = convId?.toString(),
                errorMessage = errorMessage?.take(500),
            ))
        }.onFailure { Log.w(TAG, "recordRun failed", it) }
    }

    private fun postFailureNotification(jobId: String, jobName: String, errorMessage: String) {
        val ctx = applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "Scheduled jobs", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setContentTitle("Scheduled job failed")
            .setContentText("$jobName: $errorMessage")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$jobName: $errorMessage"))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
        try {
            // jobId is the job's DB primary key (a stable UUID string), not the
            // user-editable display name — two jobs can share a name (and thus a
            // hashCode) but never an id, so this can't collide across different jobs
            // while still hashing to the same value across reruns of the same job.
            NotificationManagerCompat.from(ctx).notify(jobId.hashCode(), builder.build())
        } catch (_: SecurityException) { /* POST_NOTIFICATIONS not granted — fine */ }
    }

    companion object {
        const val KEY_JOB_ID = "cron_job_id"
        const val KEY_MANUAL = "cron_job_manual"
        const val CHANNEL_ID = "myagent_cron_jobs"
    }
}
