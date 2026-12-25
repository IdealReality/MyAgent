package me.rerere.myagent.ui.pages.setting.agentruns

import me.rerere.myagent.data.agentrun.AgentRun
import me.rerere.myagent.data.agentrun.AgentRunKind
import me.rerere.myagent.data.agentrun.AgentRunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The grouping is the whole page: if a failed countdown job lands in "Recent" instead of
 * "Needs you", the panel contradicts its own purpose — and if a month-old failure keeps
 * claiming attention, the section only ever grows. These tests pin the buckets, the
 * attention window, and the metadata line extraction; all are pure and Android-free.
 */
class AgentRunsPageTest {

    private val now = 1_700_000_000_000L
    private val windowStart = now - ATTENTION_WINDOW_MS

    private fun run(
        status: AgentRunStatus,
        domainId: String = "job-1",
        kind: AgentRunKind = AgentRunKind.Cron,
        metadata: String? = null,
        id: String = domainId,
        updatedAtMs: Long = now,
        finishedAtMs: Long? = null,
    ) = AgentRun(
        id = id,
        kind = kind.wire,
        domainId = domainId,
        status = status.name,
        createdAtMs = updatedAtMs - 1_000L,
        updatedAtMs = updatedAtMs,
        finishedAtMs = finishedAtMs,
        metadataJson = metadata,
    )

    private fun group(
        runs: List<AgentRun>,
        doneLimit: Int = DONE_LIMIT,
    ) = groupAgentRuns(runs, doneLimit = doneLimit, attentionSinceMs = windowStart)

    @Test
    fun `failures and interrupted runs need a person`() {
        val groups = group(
            listOf(
                run(AgentRunStatus.failed, id = "a"),
                run(AgentRunStatus.process_lost, id = "b"),
                run(AgentRunStatus.awaiting_approval, id = "c"),
            )
        )

        assertEquals(listOf("a", "b", "c"), groups.attention.map { it.id })
        assertTrue(groups.active.isEmpty())
        assertTrue(groups.done.isEmpty())
    }

    @Test
    fun `a failure older than the window is history, not attention`() {
        val stale = run(
            AgentRunStatus.failed,
            id = "old",
            // finished_at is the moment a person last cared; updated_at may be newer.
            updatedAtMs = now,
            finishedAtMs = windowStart - 1,
        )
        val fresh = run(AgentRunStatus.failed, id = "new", finishedAtMs = windowStart + 1)

        val groups = group(listOf(fresh, stale))

        assertEquals(listOf("new"), groups.attention.map { it.id })
        assertEquals(listOf("old"), groups.done.map { it.id })
    }

    @Test
    fun `a failure exactly on the window boundary still counts`() {
        val boundary = run(AgentRunStatus.process_lost, id = "edge", finishedAtMs = windowStart)

        assertEquals(listOf("edge"), group(listOf(boundary)).attention.map { it.id })
    }

    @Test
    fun `running and queued are in progress, completed is history`() {
        val groups = group(
            listOf(
                run(AgentRunStatus.running, id = "a"),
                run(AgentRunStatus.queued, id = "b"),
                run(AgentRunStatus.succeeded, id = "c"),
                run(AgentRunStatus.cancelled, id = "d"),
            )
        )

        assertEquals(listOf("a", "b"), groups.active.map { it.id })
        assertEquals(listOf("c", "d"), groups.done.map { it.id })
        assertTrue(groups.attention.isEmpty())
    }

    @Test
    fun `history is capped while attention is never truncated`() {
        val many = (1..30).map { run(AgentRunStatus.succeeded, id = "s$it") }
        val attention = (1..30).map { run(AgentRunStatus.failed, id = "f$it") }

        val groups = group(many + attention, doneLimit = 20)

        assertEquals(30, groups.attention.size)
        assertEquals(20, groups.done.size)
        // Ledger order is newest-first; take() keeps the newest, not an arbitrary slice.
        assertEquals("s1", groups.done.first().id)
    }

    @Test
    fun `an unknown status name is treated as running, not dropped`() {
        val groups = group(
            listOf(
                run(AgentRunStatus.running, id = "a").copy(status = "some_future_status"),
            )
        )

        assertEquals(listOf("a"), groups.active.map { it.id })
    }

    @Test
    fun `summary prefers the identifying metadata key each path writes`() {
        assertEquals(
            "Nightly digest",
            agentRunSummary(run(AgentRunStatus.succeeded, metadata = """{"job_name":"Nightly digest"}""")),
        )
        assertEquals(
            "Researcher",
            agentRunSummary(
                run(
                    AgentRunStatus.running,
                    kind = AgentRunKind.SubAgent,
                    metadata = """{"label":"Researcher","parent_assistant_id":"x"}""",
                )
            ),
        )
    }

    @Test
    fun `summary falls back to domain id and survives malformed json`() {
        assertEquals(
            "job-42",
            agentRunSummary(run(AgentRunStatus.succeeded, domainId = "job-42", metadata = "not json")),
        )
        assertEquals(
            "job-42",
            agentRunSummary(run(AgentRunStatus.succeeded, domainId = "job-42", metadata = null)),
        )
        assertNull(agentRunSummary(run(AgentRunStatus.succeeded, domainId = "")))
    }

    @Test
    fun `a run parked on a question needs a person`() {
        val groups = group(listOf(run(AgentRunStatus.awaiting_answer, id = "ask")))

        assertEquals(listOf("ask"), groups.attention.map { it.id })
        assertTrue(groups.active.isEmpty())
    }

    @Test
    fun `an unanswered question stays in attention long past the failure window`() {
        val ancient = run(
            AgentRunStatus.awaiting_answer,
            id = "ask",
            updatedAtMs = windowStart - 30L * 24 * 60 * 60 * 1000,
        )
        val staleFailure = run(
            AgentRunStatus.failed,
            id = "old-failure",
            updatedAtMs = windowStart - 1,
        )

        val groups = group(listOf(ancient, staleFailure))

        assertEquals(listOf("ask"), groups.attention.map { it.id })
        assertEquals(listOf("old-failure"), groups.done.map { it.id })
    }

    @Test
    fun `only a live sub-agent or a queued cron job offers an action`() {
        assertTrue(isStoppable(run(AgentRunStatus.running, kind = AgentRunKind.SubAgent)))
        assertTrue(isStoppable(run(AgentRunStatus.queued, kind = AgentRunKind.Cron)))

        assertTrue(!isStoppable(run(AgentRunStatus.succeeded, kind = AgentRunKind.SubAgent)))
        assertTrue(!isStoppable(run(AgentRunStatus.running, kind = AgentRunKind.Telegram)))
        assertTrue(!isStoppable(run(AgentRunStatus.awaiting_answer, kind = AgentRunKind.Cron)))
    }
}
