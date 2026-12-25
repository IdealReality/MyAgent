package me.rerere.myagent.data.agentrun

import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.uuid.Uuid

private const val TAG = "AgentRunRepository"

/**
 * Phase 24 — single shared writer/reader for the unified `agent_runs` ledger.
 *
 * All five autonomous paths (cron, workflow, sub-agent, Telegram, external automation)
 * write through this one repository. Every mutating method serialises through a single
 * [Mutex] so two concurrent runs transitioning at the same time can't last-writer-win
 * each other's `status` / `last_error` fields — each transition is read-modify-write
 * under the lock.
 *
 * Write throughput is comfortably within budget: the absolute peak is a workflow burst at
 * roughly ten writes/sec, far below what a serialised Room writer handles.
 *
 * Every public method is best-effort: ledger failures are logged, never thrown. The
 * ledger is observability infrastructure — a write failure here must never break the
 * domain run it is shadowing.
 */
class AgentRunRepository(private val dao: AgentRunDao) {

    private val writeMutex = Mutex()

    /**
     * Open a new ledger row. Returns the generated row id (a UUID string). The row starts
     * in [AgentRunStatus.running] with `started_at_ms` set — callers that need a distinct
     * `queued` phase should call [setStatus] afterwards, but for the five v1 paths the run
     * is already executing by the time the row is opened.
     *
     * On failure a fallback UUID is still returned so callers can keep a stable handle and
     * later [setStatus] / [markTerminal] calls simply no-op against a missing row.
     */
    suspend fun open(
        kind: AgentRunKind,
        domainId: String,
        parentRunId: String? = null,
        metadata: JsonObject? = null,
        status: AgentRunStatus = AgentRunStatus.running,
    ): String {
        val id = Uuid.random().toString()
        val now = System.currentTimeMillis()
        val started = if (status == AgentRunStatus.queued || status == AgentRunStatus.awaiting_approval) null else now
        val row = AgentRun(
            id = id,
            kind = kind.wire,
            domainId = domainId,
            parentRunId = parentRunId,
            status = status.name,
            createdAtMs = now,
            updatedAtMs = now,
            startedAtMs = started,
            finishedAtMs = null,
            lastError = null,
            metadataJson = boundMetadata(metadata),
        )
        runCatching {
            writeMutex.withLock {
                dao.insert(row)
                dao.purgeOldest(AgentRunDefaults.RETENTION_CAP)
            }
        }.onFailure { logSafe { Log.w(TAG, "open($kind, $domainId) failed", it) } }
        return id
    }

    /**
     * Move a row to a non-terminal status (e.g. `running`, `awaiting_approval`). Read-
     * modify-write under the lock. No-ops if the row is unknown or already terminal.
     */
    suspend fun setStatus(id: String, status: AgentRunStatus, lastError: String? = null) {
        runCatching {
            writeMutex.withLock {
                val existing = dao.getById(id) ?: return@withLock
                val current = AgentRunStatus.fromName(existing.status)
                if (current.isTerminal) return@withLock
                val now = System.currentTimeMillis()
                dao.update(
                    existing.copy(
                        status = status.name,
                        updatedAtMs = now,
                        startedAtMs = existing.startedAtMs ?: if (status == AgentRunStatus.running) now else null,
                        lastError = lastError?.take(LAST_ERROR_MAX) ?: existing.lastError,
                    )
                )
            }
        }.onFailure { logSafe { Log.w(TAG, "setStatus($id, $status) failed", it) } }
    }

    /**
     * Move a row to a terminal status. Idempotent — if the row is already terminal the
     * call is a no-op so a process-lost row can't be overwritten by a late terminal write
     * from a coroutine that survived.
     */
    suspend fun markTerminal(id: String, status: AgentRunStatus, lastError: String? = null) {
        if (!status.isTerminal) {
            logSafe { Log.w(TAG, "markTerminal($id) called with non-terminal status $status — ignoring") }
            return
        }
        runCatching {
            writeMutex.withLock {
                val existing = dao.getById(id) ?: return@withLock
                if (AgentRunStatus.fromName(existing.status).isTerminal) return@withLock
                val now = System.currentTimeMillis()
                dao.update(
                    existing.copy(
                        status = status.name,
                        updatedAtMs = now,
                        finishedAtMs = now,
                        lastError = lastError?.take(LAST_ERROR_MAX) ?: existing.lastError,
                    )
                )
            }
        }.onFailure { logSafe { Log.w(TAG, "markTerminal($id, $status) failed", it) } }
    }

    fun observeRecent(limit: Int = 50): Flow<List<AgentRun>> = dao.observeRecent(limit)

    suspend fun getRecent(limit: Int = 50): List<AgentRun> =
        runCatching { dao.getRecent(limit) }.getOrDefault(emptyList())

    suspend fun getByDomainId(kind: AgentRunKind, domainId: String, limit: Int = 100): List<AgentRun> =
        runCatching { dao.getByDomainId(kind.wire, domainId, limit) }.getOrDefault(emptyList())

    suspend fun getChildren(parentRunId: String): List<AgentRun> =
        runCatching { dao.getChildren(parentRunId) }.getOrDefault(emptyList())

    /** In-flight rows untouched since [beforeMs] — for boot recovery. */
    suspend fun getStranded(beforeMs: Long): List<AgentRun> =
        runCatching { dao.findStranded(beforeMs) }.getOrDefault(emptyList())

    suspend fun getById(id: String): AgentRun? =
        runCatching { dao.getById(id) }.getOrNull()

    suspend fun count(): Int = runCatching { dao.count() }.getOrDefault(0)

    suspend fun countByStatusSince(status: AgentRunStatus, sinceMs: Long): Int =
        runCatching { dao.countByStatusSince(status.name, sinceMs) }.getOrDefault(0)

    /**
     * Flip every supplied row to [AgentRunStatus.process_lost] under the lock. Used by
     * [AgentRunBootRecovery]; returns the ids actually flipped (rows that turned terminal
     * between the scan and the flip are skipped) so the caller can attach a recovery note
     * only to rows that really were interrupted.
     */
    suspend fun markAllProcessLost(ids: List<String>): List<String> {
        if (ids.isEmpty()) return emptyList()
        val flipped = ArrayList<String>(ids.size)
        runCatching {
            writeMutex.withLock {
                val now = System.currentTimeMillis()
                for (id in ids) {
                    val existing = dao.getById(id) ?: continue
                    if (AgentRunStatus.fromName(existing.status).isTerminal) continue
                    dao.update(
                        existing.copy(
                            status = AgentRunStatus.process_lost.name,
                            updatedAtMs = now,
                            finishedAtMs = now,
                            lastError = existing.lastError ?: "process killed mid-run",
                        )
                    )
                    flipped += id
                }
            }
        }.onFailure { logSafe { Log.w(TAG, "markAllProcessLost failed", it) } }
        return flipped
    }

    /**
     * Store a recovery note on an interrupted row so the model can be told, the next time
     * that conversation runs, what happened and that it must verify external state before
     * repeating anything. The flag lives in `metadata_json`, so the row stays in the ledger
     * (the page can still show it) and no schema change is needed.
     *
     * Best-effort, like every other ledger write.
     */
    suspend fun markRecoveryPending(id: String, conversationId: String?, note: String) {
        if (conversationId.isNullOrBlank()) return
        runCatching {
            writeMutex.withLock {
                val existing = dao.getById(id) ?: return@withLock
                val base = readMetadata(existing) ?: JsonObject(emptyMap())
                val next = JsonObject(
                    base + mapOf(
                        RECOVERY_PENDING to JsonPrimitive(true),
                        RECOVERY_NOTE to JsonPrimitive(note.take(RECOVERY_NOTE_MAX)),
                        CONVERSATION_ID to JsonPrimitive(conversationId),
                    )
                )
                dao.update(existing.copy(metadataJson = boundMetadata(next) ?: existing.metadataJson))
            }
        }.onFailure { logSafe { Log.w(TAG, "markRecoveryPending($id) failed", it) } }
    }

    /**
     * Read (without clearing) the pending recovery notes for [conversationId]. Returns notes
     * newest-first, capped at [limit] ([RECOVERY_NOTE_LIMIT] by default) so a pathologically
     * long backlog can never turn into an unbounded system injection.
     *
     * Delivery is deliberately two-phase: [peekRecoveryNotes] is non-destructive and
     * [ackRecoveryNotes] clears only what a turn actually delivered. The previous one-phase
     * take-and-clear lost the note whenever the request failed or was cancelled before the
     * model answered — the next turn then never learned that a previous run was interrupted
     * mid-side-effect and re-ran the action blindly.
     *
     * The candidate rows come from [AgentRunDao.findPendingRecovery] rather than the newest
     * [RECOVERY_BATCH_LIMIT] rows: scanning a fixed window silently stranded notes on older
     * runs once a busy install pushed them past it.
     */
    suspend fun peekRecoveryNotes(conversationId: String, limit: Int = RECOVERY_NOTE_LIMIT): List<String> {
        if (conversationId.isBlank() || limit <= 0) return emptyList()
        return runCatching {
            val notes = ArrayList<String>(limit)
            for (run in dao.findPendingRecovery(RECOVERY_BATCH_LIMIT)) {
                if (notes.size >= limit) break
                val metadata = readMetadata(run) ?: continue
                if (metadata[CONVERSATION_ID]?.jsonPrimitive?.contentOrNull != conversationId) continue
                if (metadata[RECOVERY_PENDING]?.jsonPrimitive?.booleanOrNull != true) continue
                metadata[RECOVERY_NOTE]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?.let(notes::add)
            }
            notes
        }.onFailure { logSafe { Log.w(TAG, "peekRecoveryNotes($conversationId) failed", it) } }
            .getOrDefault(emptyList())
    }

    /**
     * Clear the recovery-note flag from the rows whose note is in [delivered] and belongs to
     * [conversationId]. Returns how many rows were cleared.
     *
     * Only notes that were actually delivered are cleared: a note written between the peek and
     * this ack (e.g. a second run that just died) stays pending for the next turn instead of
     * being swallowed by a blanket clear.
     */
    suspend fun ackRecoveryNotes(conversationId: String, delivered: Collection<String>): Int {
        if (conversationId.isBlank() || delivered.isEmpty()) return 0
        val wanted = delivered.toSet()
        var cleared = 0
        runCatching {
            writeMutex.withLock {
                for (run in dao.findPendingRecovery(RECOVERY_BATCH_LIMIT)) {
                    val metadata = readMetadata(run) ?: continue
                    if (metadata[CONVERSATION_ID]?.jsonPrimitive?.contentOrNull != conversationId) continue
                    if (metadata[RECOVERY_PENDING]?.jsonPrimitive?.booleanOrNull != true) continue
                    val note = metadata[RECOVERY_NOTE]?.jsonPrimitive?.contentOrNull ?: continue
                    if (note !in wanted) continue
                    val nextMetadata = JsonObject(metadata - RECOVERY_PENDING - RECOVERY_NOTE)
                    dao.update(run.copy(metadataJson = boundMetadata(nextMetadata) ?: run.metadataJson))
                    cleared++
                }
            }
        }.onFailure { logSafe { Log.w(TAG, "ackRecoveryNotes($conversationId) failed", it) } }
        return cleared
    }

    /**
     * Build the peek/ack delivery handshake [me.rerere.myagent.data.ai.GenerationLoop] uses for
     * one generation turn. A fresh instance per turn: the pending-note bookkeeping is
     * deliberately not shared across turns.
     */
    fun recoveryNoteDelivery(): RecoveryNoteDelivery = RecoveryNoteDelivery(
        peek = { conversationId -> peekRecoveryNotes(conversationId) },
        ack = { conversationId, notes -> ackRecoveryNotes(conversationId, notes) },
    )

    /** Record which conversation owns this run, so a recovery note can find it later. */
    suspend fun attachConversationId(id: String, conversationId: String?) {
        if (conversationId.isNullOrBlank()) return
        runCatching {
            writeMutex.withLock {
                val existing = dao.getById(id) ?: return@withLock
                val base = readMetadata(existing) ?: JsonObject(emptyMap())
                val next = JsonObject(base + (CONVERSATION_ID to JsonPrimitive(conversationId)))
                dao.update(existing.copy(metadataJson = boundMetadata(next) ?: existing.metadataJson))
            }
        }.onFailure { logSafe { Log.w(TAG, "attachConversationId($id) failed", it) } }
    }

    /**
     * A person replied in [conversationId]. Any run parked on that conversation's answer is no
     * longer waiting, so close it as succeeded: the answer resumed the work. Without this the
     * row would say "waiting for your answer" forever after the answer arrived.
     *
     * Returns the rows actually closed (empty when there was nothing waiting). Callers that
     * own a domain detail table need the rows — the cron domain row must stop saying
     * `awaiting_answer` too, and only the closed rows name the job to reconcile — so this
     * reports rows rather than a bare count.
     */
    suspend fun resolveAwaitingAnswer(conversationId: String): List<AgentRun> {
        if (conversationId.isBlank()) return emptyList()
        val closed = ArrayList<AgentRun>()
        runCatching {
            writeMutex.withLock {
                val now = System.currentTimeMillis()
                for (run in dao.findByStatus(AgentRunStatus.awaiting_answer.name, RECOVERY_BATCH_LIMIT)) {
                    val metadata = readMetadata(run) ?: continue
                    if (metadata[CONVERSATION_ID]?.jsonPrimitive?.contentOrNull != conversationId) continue
                    val resolved = run.copy(
                        status = AgentRunStatus.succeeded.name,
                        updatedAtMs = now,
                        finishedAtMs = now,
                        lastError = null,
                    )
                    dao.update(resolved)
                    closed += resolved
                }
            }
        }.onFailure { logSafe { Log.w(TAG, "resolveAwaitingAnswer($conversationId) failed", it) } }
        return closed
    }

    /** Conversation id this row belongs to, when the writer recorded one. */
    fun conversationIdOf(run: AgentRun): String? =
        readMetadata(run)?.get(CONVERSATION_ID)?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun readMetadata(run: AgentRun): JsonObject? = run.metadataJson?.let {
        runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull()
    }

    private fun boundMetadata(metadata: JsonObject?): String? {
        if (metadata == null) return null
        val encoded = runCatching { metadata.toString() }.getOrNull() ?: return null
        // 4 KB cap so a runaway writer can't bloat the table. If it's over, drop it rather
        // than store a truncated-and-now-invalid JSON blob.
        return if (encoded.toByteArray(Charsets.UTF_8).size <= AgentRunDefaults.METADATA_MAX_BYTES) {
            encoded
        } else {
            logSafe { Log.w(TAG, "metadata_json over ${AgentRunDefaults.METADATA_MAX_BYTES} bytes — dropping") }
            null
        }
    }

    companion object {
        /** `last_error` column is kept short — full detail lives in the domain table. */
        private const val LAST_ERROR_MAX = 500

        /** `metadata_json` keys for the recovery note (see [peekRecoveryNotes]). */
        const val CONVERSATION_ID = "conversation_id"
        const val RECOVERY_PENDING = "recovery_pending"
        const val RECOVERY_NOTE = "recovery_note"

        private const val RECOVERY_NOTE_MAX = 1_500

        /**
         * How many pending recovery notes one turn carries. Notes are ~400 chars of system
         * text each; this bounds a backlog that accumulated over many interrupted runs.
         */
        private const val RECOVERY_NOTE_LIMIT = 3

        /**
         * Upper bound on rows inspected per recovery pass. It is a safety valve, not a time
         * window: the query already filters to rows still carrying a note, so this only caps
         * a pathological backlog.
         */
        private const val RECOVERY_BATCH_LIMIT = 200
    }
}

/**
 * Peek/ack handshake for one generation turn's durable recovery notes.
 *
 * [notesFor] reads the pending notes without clearing them; [confirmFirstResponse] clears
 * exactly those notes once the model actually answered the request that carried them. A turn
 * that fails or is cancelled before that point clears nothing, so the next turn injects the
 * note again instead of losing it — which is the whole point: the model must be told a
 * previous run died mid-side-effect before it decides to repeat that side effect.
 *
 * State is per-turn on purpose (see [AgentRunRepository.recoveryNoteDelivery]); callers must
 * not share an instance between concurrent generations.
 */
class RecoveryNoteDelivery(
    private val peek: suspend (conversationId: String) -> List<String>,
    private val ack: suspend (conversationId: String, delivered: List<String>) -> Int,
) {
    private var pendingConversationId: String? = null
    private var pendingNotes: List<String> = emptyList()

    /**
     * Notes to inject into this turn's first request. Re-peeking on a later turn replaces the
     * remembered set: the ledger still holds the earlier notes, so the newer peek returns them
     * again along with anything new.
     */
    suspend fun notesFor(conversationId: String): List<String> {
        val notes = peek(conversationId)
        pendingConversationId = conversationId
        pendingNotes = notes
        return notes
    }

    /**
     * The request carrying [notesFor]'s notes completed: the model has seen them, so the ledger
     * may drop them. Safe to call more than once (and before any peek) — it only acts once and
     * never throws: a ledger failure must not break a turn that already succeeded.
     */
    suspend fun confirmFirstResponse() {
        val conversationId = pendingConversationId ?: return
        val notes = pendingNotes
        pendingConversationId = null
        pendingNotes = emptyList()
        if (notes.isEmpty()) return
        runCatching { ack(conversationId, notes) }
    }

    companion object {
        /** A delivery that carries nothing — the default for callers with no ledger. */
        fun noop(): RecoveryNoteDelivery = RecoveryNoteDelivery(
            peek = { emptyList() },
            ack = { _, _ -> 0 },
        )
    }
}

/**
 * Run a [android.util.Log] call inside a guard so JVM unit tests — where `android.util.Log`
 * is an unmocked stub that throws — don't crash the code under test. Mirrors
 * `WorkflowActionRunner.logSafe`.
 */
private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
