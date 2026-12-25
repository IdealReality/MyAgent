package me.rerere.myagent.data.agentrun

import android.app.NotificationChannel
import android.app.NotificationManager
import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

private const val TAG = "AgentRunBootRecovery"

/**
 * Phase 24 — cross-pillar boot-recovery sweep for the unified `agent_runs` ledger.
 *
 * Run once per process start from [me.rerere.myagent.MyAgentApp.onCreate], after Koin
 * init. The ledger is the source of truth for "which autonomous runs were mid-flight when
 * the process died": any row still in `running` / `awaiting_approval` / `queued` that
 * hasn't been touched in [AgentRunDefaults.STRANDED_THRESHOLD_MS] is stranded — the
 * process that owned it is gone (a live run updates its row well within 30 minutes).
 *
 * Stranded rows are flipped to [AgentRunStatus.process_lost] and a SINGLE aggregate
 * notification is posted (no per-row storm) — mirrors the Phase 9.5 cron stranded-row
 * sweep, generalised across all five autonomous paths.
 *
 * Best-effort throughout: a stuck or slow app start is worse than a skipped recovery
 * sweep, so failures are logged and never thrown.
 */
class AgentRunBootRecovery(
    private val repository: AgentRunRepository,
    /**
     * Aggregate-notification sink. Defaults to a real Android notification; injectable so
     * the sweep logic can be unit-tested on the JVM without a [Context]. Called at most
     * once per [runRecovery] invocation, only when at least one row was flipped.
     */
    private val notifyStranded: (List<AgentRun>) -> Unit = {},
) {

    /** Convenience constructor for production wiring — posts a real Android notification. */
    constructor(context: Context, repository: AgentRunRepository) : this(
        repository = repository,
        notifyStranded = { stranded -> postAggregateNotification(context, stranded) },
    )

    /**
     * Walk the ledger, flip stranded rows to `process_lost`, fire one aggregate
     * notification if anything was flipped. Returns the count flipped (useful for tests).
     */
    suspend fun runRecovery(): Int {
        return runCatching {
            val cutoff = System.currentTimeMillis() - AgentRunDefaults.STRANDED_THRESHOLD_MS
            val stranded = repository.getStranded(cutoff)
            if (stranded.isEmpty()) {
                logSafe { Log.i(TAG, "runRecovery: no stranded runs") }
                return@runCatching 0
            }
            val flippedIds = repository.markAllProcessLost(stranded.map { it.id })
            logSafe { Log.w(TAG, "runRecovery: flipped ${flippedIds.size} stranded run(s) to process_lost") }
            if (flippedIds.isNotEmpty()) {
                // Record what happened on the row itself, so the conversation that owned it
                // can be told the next time it runs. The model is the one that repeats
                // side effects; a notification only reaches the person.
                flippedIds.forEach { id ->
                    val row = stranded.firstOrNull { it.id == id } ?: return@forEach
                    repository.markRecoveryPending(
                        id = id,
                        conversationId = repository.conversationIdOf(row),
                        note = recoveryNote(row),
                    )
                }
                runCatching { notifyStranded(stranded) }
                    .onFailure { logSafe { Log.w(TAG, "notifyStranded failed", it) } }
            }
            flippedIds.size
        }.onFailure { logSafe { Log.w(TAG, "runRecovery failed", it) } }
            .getOrDefault(0)
    }

    /**
     * The text the conversation's model receives. It must say three things a generic
     * "something failed" cannot: what was interrupted, that the outcome is unknown, and that
     * the right move is to verify before repeating — the only instruction that prevents a
     * duplicated message or write.
     */
    private fun recoveryNote(run: AgentRun): String {
        val kind = AgentRunKind.fromWire(run.kind)?.wire ?: run.kind
        return "A background run (kind=$kind, id=${run.domainId}) was interrupted when the app " +
            "process was killed, so its outcome is unknown. Before repeating any external " +
            "action it may have taken (sent messages, created or updated remote objects, " +
            "written files), verify what actually landed. If you cannot verify a side effect, " +
            "ask the user instead of redoing it."
    }

    companion object {
        const val CHANNEL_ID = "myagent_agent_run_recovery"

        /** Fixed id so subsequent boots replace, not stack, the aggregate notification. */
        private const val AGGREGATE_NOTIF_ID = Int.MAX_VALUE - 101

        /**
         * One notification for the whole sweep, summarised by kind — never one per row.
         * Fixed notification id so a subsequent boot replaces the prior aggregate rather
         * than stacking them.
         */
        // POST_NOTIFICATIONS may be denied: NotificationManagerCompat.notify then drops the
        // notification silently, and the whole block is already wrapped in runCatching.
        @SuppressLint("MissingPermission")
        private fun postAggregateNotification(context: Context, stranded: List<AgentRun>) {
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            "Autonomous run recovery",
                            NotificationManager.IMPORTANCE_DEFAULT,
                        )
                    )
                }
                val byKind = stranded.groupingBy { AgentRunKind.fromWire(it.kind)?.wire ?: it.kind }
                    .eachCount()
                val breakdown = byKind.entries.joinToString(", ") { "${it.value} ${it.key}" }
                val title = if (stranded.size == 1) {
                    "An autonomous run was interrupted"
                } else {
                    "${stranded.size} autonomous runs were interrupted"
                }
                val text = "The app was killed mid-run ($breakdown). " +
                    "If this keeps happening, check the battery whitelist and foreground service settings."
                val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setAutoCancel(true)
                NotificationManagerCompat.from(context).notify(AGGREGATE_NOTIF_ID, builder.build())
            }.onFailure {
                // POST_NOTIFICATIONS not granted, or notifications restricted — non-fatal.
                logSafe { Log.w(TAG, "postAggregateNotification failed", it) }
            }
        }
    }
}

/**
 * Run a [android.util.Log] call inside a guard so JVM unit tests — where `android.util.Log`
 * is an unmocked stub that throws — don't crash before the code under test can return.
 * Mirrors `WorkflowActionRunner.logSafe`.
 */
private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
