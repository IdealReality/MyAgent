package me.rerere.myagent.data.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务边界折叠的判定表。
 *
 * 重点是 2026-11-19 加的那条硬边界：omp 的 CONTINUATION_GUARD 让「用户每轮只回一个数字」
 * 的长交互永不折叠（实测一条 79 轮跑团会话累积到 4.65M 字符 / 60 万 token），所以此处
 * 允许「连续续跑 ≥ [TaskBoundary.CONTINUATION_FOLD_MAX_ROUNDS] 且上一答复已收尾」时折叠。
 * 每条用例都断言具体 reason，不只看布尔值——否则把判据改坏也能绿。
 */
class TaskBoundaryTest {

    private val finishedReply =
        "这一步做完了。状态卡已更新，幕文件已落盘，判定账与快照对齐，下一步等选项。"

    private val unfinishedReply =
        "这一步还没写完，我接下来先去读状态卡，稍后再补上判定账与快照对齐的说明，然后继续推进。"

    private fun prompts(n: Int) = List(n) { "1" }

    @Test
    fun `short reply is not a new task`() {
        assertFalse(TaskBoundary.looksLikeNewTask("1"))
        assertFalse(TaskBoundary.looksLikeNewTask("2"))
        assertFalse(TaskBoundary.looksLikeNewTask("继续"))
    }

    @Test
    fun `long task prompt is a new task`() {
        assertTrue(
            TaskBoundary.looksLikeNewTask(
                "帮我重置明日方舟同人文trpg进度到55，包括判定和剧情，参照着原文来",
            ),
        )
    }

    @Test
    fun `continuation below cap does not fold`() {
        val decision = TaskBoundary.shouldFold(
            priorUserPrompts = prompts(19),
            lastReply = finishedReply,
            newTaskPrompt = "1",
            priorTokensEstimate = 200_000,
            continuationRounds = TaskBoundary.CONTINUATION_FOLD_MAX_ROUNDS - 1,
        )
        assertFalse(decision.shouldFold)
        assertEquals("continuation-or-short", decision.reason)
    }

    @Test
    fun `continuation at cap folds with a distinctive reason`() {
        val rounds = TaskBoundary.CONTINUATION_FOLD_MAX_ROUNDS
        val decision = TaskBoundary.shouldFold(
            priorUserPrompts = prompts(rounds),
            lastReply = finishedReply,
            newTaskPrompt = "2",
            priorTokensEstimate = 200_000,
            continuationRounds = rounds,
        )
        assertTrue(decision.shouldFold)
        assertEquals("continuation-run-limit($rounds)", decision.reason)
    }

    @Test
    fun `continuation at cap is blocked while the reply is unfinished`() {
        val rounds = TaskBoundary.CONTINUATION_FOLD_MAX_ROUNDS
        val decision = TaskBoundary.shouldFold(
            priorUserPrompts = prompts(rounds),
            lastReply = unfinishedReply,
            newTaskPrompt = "2",
            priorTokensEstimate = 200_000,
            continuationRounds = rounds,
        )
        assertFalse(decision.shouldFold)
        assertEquals("reply-not-finished", decision.reason)
    }

    @Test
    fun `continuation at cap is blocked on a small context`() {
        val rounds = TaskBoundary.CONTINUATION_FOLD_MAX_ROUNDS
        val decision = TaskBoundary.shouldFold(
            priorUserPrompts = prompts(rounds),
            lastReply = finishedReply,
            newTaskPrompt = "2",
            priorTokensEstimate = 1_000,
            continuationRounds = rounds,
        )
        assertFalse(decision.shouldFold)
        assertEquals("context-too-small", decision.reason)
    }

    @Test
    fun `new task keeps the original path`() {
        val decision = TaskBoundary.shouldFold(
            priorUserPrompts = listOf("帮我重置明日方舟同人文trpg进度到55，包括判定和剧情"),
            lastReply = finishedReply,
            newTaskPrompt = "帮我核对第 56 步的判定账，看看负荷上限有没有算错",
            priorTokensEstimate = 8_000,
            continuationRounds = 0,
        )
        assertTrue(decision.shouldFold)
        assertEquals("new-task+finished+enough-context", decision.reason)
    }

    @Test
    fun `digest stays inside its budget`() {
        val digest = TaskBoundary.buildDigest(
            priorUserPrompts = prompts(30),
            lastReply = finishedReply.repeat(40),
            conversationId = "test-conversation",
        )
        assertTrue(digest.length <= TaskBoundary.DIGEST_MAX_CHARS)
        assertTrue(digest.contains("任务边界摘要"))
    }
}
