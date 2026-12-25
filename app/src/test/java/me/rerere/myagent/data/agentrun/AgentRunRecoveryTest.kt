package me.rerere.myagent.data.agentrun

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Recovery notes must survive three failure modes a plain "read the newest N rows and clear
 * them" pass has: a note on an old run being pushed out of the window, a note being cleared by a
 * turn that never delivered it (failed/cancelled request), and a note that arrives between the
 * read and the acknowledgement being swallowed by a blanket clear.
 *
 * Uses the shared [FakeAgentRunDao], so these are plain JVM tests against the real repository —
 * including [RecoveryNoteDelivery], the peek/ack handshake GenerationLoop drives.
 */
class AgentRunRecoveryTest {

    private val conversationId = "conv-1"

    private fun row(
        id: String,
        status: AgentRunStatus = AgentRunStatus.failed,
        updatedAtMs: Long = 1_000L,
        metadata: String? = null,
    ) = AgentRun(
        id = id,
        kind = AgentRunKind.Cron.wire,
        domainId = "job-$id",
        status = status.name,
        createdAtMs = updatedAtMs - 100,
        updatedAtMs = updatedAtMs,
        metadataJson = metadata,
    )

    @Test
    fun `a peeked note stays pending until it is acknowledged`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repository = AgentRunRepository(dao)
        dao.insert(row("run-1"))

        repository.markRecoveryPending("run-1", conversationId, "check before repeating")

        // Peek is non-destructive: reading for a request that then fails/cancels must not eat
        // the note, so the next turn still gets it.
        assertEquals(listOf("check before repeating"), repository.peekRecoveryNotes(conversationId))
        assertEquals(listOf("check before repeating"), repository.peekRecoveryNotes(conversationId))

        assertEquals(1, repository.ackRecoveryNotes(conversationId, listOf("check before repeating")))
        assertTrue(repository.peekRecoveryNotes(conversationId).isEmpty())
        // The flag is gone from metadata, so the row itself stays in the ledger.
        assertTrue(dao.getById("run-1")!!.metadataJson?.contains("recovery_pending") != true)
    }

    @Test
    fun `a note on a row far outside a newest-200 window is still delivered`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repository = AgentRunRepository(dao)

        // 250 newer rows with no note, then one older row that is still waiting to be told.
        repeat(250) { index ->
            dao.insert(row("new-$index", status = AgentRunStatus.succeeded, updatedAtMs = 10_000L + index))
        }
        dao.insert(
            row(
                "old",
                status = AgentRunStatus.process_lost,
                updatedAtMs = 1L,
                metadata = """{"conversation_id":"$conversationId","recovery_pending":true,"recovery_note":"old note"}""",
            )
        )

        assertEquals(listOf("old note"), repository.peekRecoveryNotes(conversationId))
        repository.ackRecoveryNotes(conversationId, listOf("old note"))

        // A window scan would have returned nothing here; assert the row is now clean too.
        assertTrue(repository.peekRecoveryNotes(conversationId).isEmpty())
        assertTrue(dao.getById("old")!!.metadataJson?.contains("recovery_pending") != true)
    }

    @Test
    fun `notes are per conversation`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repository = AgentRunRepository(dao)
        dao.insert(row("a"))
        dao.insert(row("b"))

        repository.markRecoveryPending("a", "conv-1", "note A")
        repository.markRecoveryPending("b", "conv-2", "note B")

        assertEquals(listOf("note A"), repository.peekRecoveryNotes("conv-1"))
        assertEquals(listOf("note B"), repository.peekRecoveryNotes("conv-2"))
        // Acknowledging one conversation must not touch the other's pending note.
        repository.ackRecoveryNotes("conv-1", listOf("note A"))
        assertTrue(repository.peekRecoveryNotes("conv-1").isEmpty())
        assertEquals(listOf("note B"), repository.peekRecoveryNotes("conv-2"))
    }

    @Test
    fun `a note that arrives between peek and ack survives the ack`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repository = AgentRunRepository(dao)
        dao.insert(row("first", updatedAtMs = 1_000L))
        dao.insert(row("second", updatedAtMs = 2_000L))

        repository.markRecoveryPending("first", conversationId, "note from the first run")
        assertEquals(listOf("note from the first run"), repository.peekRecoveryNotes(conversationId))

        // A second run dies while the turn that peeked is still streaming its request.
        repository.markRecoveryPending("second", conversationId, "note from the second run")

        repository.ackRecoveryNotes(conversationId, listOf("note from the first run"))

        // Only the delivered note is cleared: the newer one must reach the next turn.
        assertEquals(listOf("note from the second run"), repository.peekRecoveryNotes(conversationId))
    }

    @Test
    fun `delivery acknowledges only after the first response`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repository = AgentRunRepository(dao)
        dao.insert(row("run-1"))
        repository.markRecoveryPending("run-1", conversationId, "check before repeating")

        // A turn that dies before answering: peeked, never confirmed.
        val cancelledTurn = repository.recoveryNoteDelivery()
        assertEquals(listOf("check before repeating"), cancelledTurn.notesFor(conversationId))
        assertEquals(listOf("check before repeating"), repository.peekRecoveryNotes(conversationId))

        // The next turn answers the request, so the note is finally acknowledged once.
        val answeredTurn = repository.recoveryNoteDelivery()
        assertEquals(listOf("check before repeating"), answeredTurn.notesFor(conversationId))
        answeredTurn.confirmFirstResponse()
        answeredTurn.confirmFirstResponse()

        assertTrue(repository.peekRecoveryNotes(conversationId).isEmpty())
    }

    @Test
    fun `delivery without notes never calls ack`() = runBlocking {
        var ackCalls = 0
        val delivery = RecoveryNoteDelivery(
            peek = { emptyList() },
            ack = { _, _ ->
                ackCalls++
                1
            },
        )

        // No pending notes at all: nothing to acknowledge, and a confirm after the fact is a
        // no-op (the loop calls it on every turn's first step).
        assertTrue(delivery.notesFor(conversationId).isEmpty())
        delivery.confirmFirstResponse()
        assertEquals(0, ackCalls)
    }

    @Test
    fun `a reply closes the parked run and reports the closed row`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repository = AgentRunRepository(dao)
        dao.insert(
            row(
                "ask",
                status = AgentRunStatus.awaiting_answer,
                updatedAtMs = 5L,
                metadata = """{"conversation_id":"$conversationId"}""",
            )
        )
        dao.insert(
            row(
                "other",
                status = AgentRunStatus.awaiting_answer,
                updatedAtMs = 6L,
                metadata = """{"conversation_id":"conv-2"}""",
            )
        )

        val closed = repository.resolveAwaitingAnswer(conversationId)

        // The rows — not just a count — because the cron domain sync needs the job id, and it
        // must only reconcile what was actually closed here.
        assertEquals(listOf("ask"), closed.map { it.id })
        assertEquals(AgentRunStatus.succeeded.name, dao.getById("ask")!!.status)
        assertEquals(AgentRunStatus.awaiting_answer.name, dao.getById("other")!!.status)
        // A second reply has nothing left to close.
        assertTrue(repository.resolveAwaitingAnswer(conversationId).isEmpty())
    }
}
