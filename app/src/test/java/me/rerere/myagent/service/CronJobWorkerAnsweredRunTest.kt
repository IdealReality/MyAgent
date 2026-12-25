package me.rerere.myagent.service

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.agentrun.AgentRun
import me.rerere.myagent.data.agentrun.AgentRunKind
import me.rerere.myagent.data.db.entity.ScheduledJobEntity
import me.rerere.myagent.data.db.entity.ScheduledJobRunEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A cron fire that parks on `ask_user` writes `outcome = awaiting_answer`. When the person
 * answers, the ledger row is closed by ChatService but the domain row used to stay
 * `awaiting_answer` forever: the history claimed "waiting for your answer" after the answer
 * arrived, `runs_so_far` never advanced, and — because `max_runs` is enforced against
 * `countSuccessful()` — the job kept firing past its cap.
 *
 * These are JVM tests over the real reconciliation driver with a list-backed
 * [CronAnsweredRunStore], so the ordered sequence (flip rows → re-count → update job → cancel the
 * enqueued fire) is what is asserted, not a mock's expectations.
 */
class CronJobWorkerAnsweredRunTest {

    private class FakeStore(
        var job: ScheduledJobEntity,
        initialRuns: List<ScheduledJobRunEntity>,
    ) : CronAnsweredRunStore {
        val runs = initialRuns.toMutableList()
        val updatedRunIds = mutableListOf<String>()
        var updateJobCalls = 0
        val cancelled = mutableListOf<String>()

        override suspend fun updateRun(row: ScheduledJobRunEntity) {
            updatedRunIds += row.id
            val index = runs.indexOfFirst { it.id == row.id }
            if (index >= 0) runs[index] = row
        }

        override suspend fun countSuccessful(jobId: String): Int =
            runs.count { it.outcome == ANSWERED_RUN_OUTCOME }

        override suspend fun updateJob(job: ScheduledJobEntity) {
            updateJobCalls++
            this.job = job
        }

        override fun cancelSchedule(jobId: String) {
            cancelled += jobId
        }
    }

    private fun job(
        maxRuns: Int? = null,
        runsSoFar: Int = 0,
        enabled: Boolean = true,
    ) = ScheduledJobEntity(
        id = "job-1",
        name = "morning digest",
        prompt = "digest",
        assistantId = "assistant-1",
        scheduleType = "cron",
        cronExpression = "0 7 * * *",
        createdAtMs = 1_000L,
        maxRuns = maxRuns,
        runsSoFar = runsSoFar,
        enabled = enabled,
    )

    private fun run(
        id: String,
        outcome: String,
        conversationId: String? = null,
        startedAtMs: Long = 2_000L,
        errorMessage: String? = null,
    ) = ScheduledJobRunEntity(
        id = id,
        jobId = "job-1",
        mode = "llm",
        scheduledAtMs = startedAtMs,
        startedAtMs = startedAtMs,
        finishedAtMs = startedAtMs + 100,
        outcome = outcome,
        conversationId = conversationId,
        errorMessage = errorMessage,
    )

    @Test
    fun `an answered parked run counts as a success for the job`() = runBlocking {
        val store = FakeStore(
            job = job(runsSoFar = 2),
            initialRuns = listOf(
                run(
                    "parked",
                    AWAITING_ANSWER_OUTCOME,
                    conversationId = "conv-1",
                    errorMessage = "ask_user_pending: waiting for the answer",
                ),
                run("older", ANSWERED_RUN_OUTCOME, conversationId = null, startedAtMs = 1_000L),
            ),
        )

        val result = reconcileAnsweredCronRuns(
            store = store,
            job = store.job,
            recentRuns = store.runs.toList(),
            answeredConversationIds = setOf("conv-1"),
        )

        assertEquals(1, result.flipped)
        assertEquals(listOf("parked"), store.updatedRunIds)
        assertEquals(ANSWERED_RUN_OUTCOME, store.runs.first { it.id == "parked" }.outcome)
        assertNull(
            "a resolved question is not an error any more",
            store.runs.first { it.id == "parked" }.errorMessage,
        )
        // 1 pre-existing success + the answered one, derived (never incremented from runsSoFar).
        assertEquals(2, result.job.runsSoFar)
        assertTrue(result.job.enabled)
        assertTrue("nothing to cancel: the job keeps its schedule", store.cancelled.isEmpty())
    }

    @Test
    fun `reaching max_runs disables the job and cancels the enqueued fire`() = runBlocking {
        val store = FakeStore(
            job = job(maxRuns = 3, runsSoFar = 1),
            initialRuns = listOf(
                run("s1", ANSWERED_RUN_OUTCOME, startedAtMs = 900L),
                run("s2", ANSWERED_RUN_OUTCOME, startedAtMs = 950L),
                run("parked", AWAITING_ANSWER_OUTCOME, conversationId = "conv-1"),
            ),
        )

        val result = reconcileAnsweredCronRuns(
            store = store,
            job = store.job,
            recentRuns = store.runs.toList(),
            answeredConversationIds = setOf("conv-1"),
        )

        assertEquals(1, result.flipped)
        assertEquals(3, result.job.runsSoFar)
        assertFalse(result.job.enabled)
        // Without this the WorkManager request already enqueued fires once more past the cap.
        assertEquals(listOf("job-1"), store.cancelled)
        assertEquals(1, store.updateJobCalls)
    }

    @Test
    fun `a run parked on a different conversation is left alone`() = runBlocking {
        val store = FakeStore(
            job = job(),
            initialRuns = listOf(run("mine", AWAITING_ANSWER_OUTCOME, conversationId = "conv-1")),
        )

        val result = reconcileAnsweredCronRuns(
            store = store,
            job = store.job,
            recentRuns = store.runs.toList(),
            answeredConversationIds = setOf("some-other-conversation"),
        )

        assertEquals(0, result.flipped)
        assertEquals(AWAITING_ANSWER_OUTCOME, store.runs.single().outcome)
        assertEquals(0, store.updateJobCalls)
    }

    @Test
    fun `a successful run is never flipped twice or recounted`() = runBlocking {
        val store = FakeStore(
            job = job(runsSoFar = 1),
            initialRuns = listOf(run("done", ANSWERED_RUN_OUTCOME, conversationId = "conv-1")),
        )

        val result = reconcileAnsweredCronRuns(
            store = store,
            job = store.job,
            recentRuns = store.runs.toList(),
            answeredConversationIds = setOf("conv-1"),
        )

        assertEquals(0, result.flipped)
        assertTrue(store.updatedRunIds.isEmpty())
        assertEquals(1, result.job.runsSoFar)
    }

    @Test
    fun `only awaiting_answer rows are candidates`() {
        assertTrue(
            shouldMarkAnsweredRunSuccessful(
                run("parked", AWAITING_ANSWER_OUTCOME, conversationId = "conv-1"),
                setOf("conv-1"),
            )
        )
        assertFalse(
            "a failed fire is not a success just because the conversation was answered",
            shouldMarkAnsweredRunSuccessful(
                run("failed", "failed", conversationId = "conv-1"),
                setOf("conv-1"),
            )
        )
        assertFalse(
            "direct-mode rows carry no conversation",
            shouldMarkAnsweredRunSuccessful(
                run("direct", AWAITING_ANSWER_OUTCOME, conversationId = null),
                setOf("conv-1"),
            )
        )
    }

    @Test
    fun `progress is derived from the success count and never shrinks a capped job`() {
        val under = job(maxRuns = 5).afterAnsweredRunCounted(successCount = 2)
        assertEquals(2, under.runsSoFar)
        assertTrue(under.enabled)

        val atCap = job(maxRuns = 5, runsSoFar = 4).afterAnsweredRunCounted(successCount = 5)
        assertEquals(5, atCap.runsSoFar)
        assertFalse(atCap.enabled)

        // An already-disabled job stays disabled; a no-max job keeps its enabled flag.
        assertFalse(job(runsSoFar = 1, enabled = false).afterAnsweredRunCounted(3).enabled)
        assertTrue(job(maxRuns = null).afterAnsweredRunCounted(99).enabled)
    }

    @Test
    fun `cron ledger rows name the job in their domain id`() {
        fun ledger(kind: String, domainId: String) = AgentRun(
            id = "r",
            kind = kind,
            domainId = domainId,
            status = "succeeded",
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )

        assertEquals(
            "job-abc",
            cronJobIdOf(ledger(AgentRunKind.Cron.wire, "job-abc:1700000000000")),
        )
        assertNull(
            "only cron rows are this file's business",
            cronJobIdOf(ledger(AgentRunKind.Workflow.wire, "wf-1")),
        )
    }

    @Test
    fun `a pending ask_user envelope is what the fire-time check reports`() {
        fun askUser(output: String) = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "ask_user",
                    input = "{}",
                    output = listOf(UIMessagePart.Text(output)),
                )
            ),
        )

        assertTrue(
            parksOnQuestion(listOf(askUser("""{"status":"ask_user_pending"}"""))),
        )
        assertFalse(
            "an answered question (plain text output) no longer parks the run",
            parksOnQuestion(listOf(askUser("""{"answer":"yes"}"""))),
        )
        assertFalse(
            "some other tool's pending output is not an ask_user question",
            parksOnQuestion(
                listOf(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "call-2",
                                toolName = "post_notification",
                                input = "{}",
                                output = listOf(UIMessagePart.Text("ask_user_pending")),
                            )
                        ),
                    )
                )
            ),
        )
        assertFalse(parksOnQuestion(listOf(UIMessage.user("no tools here"))))
    }
}
