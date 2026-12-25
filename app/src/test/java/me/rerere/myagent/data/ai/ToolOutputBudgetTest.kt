package me.rerere.myagent.data.ai

import me.rerere.myagent.data.memory.ToolOutputPool
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two thresholds that used to be wrong in opposite directions:
 *  - the character budget sampled only the head of the text for BOTH ends, so a CJK header with
 *    an ASCII tail under-sized the tail by ~3x (and the mirror case over-sized it);
 *  - `linePreview` re-split the combined budget 60/40, overriding the ratio the caller passed
 *    (the agent path passes 60/40 so it looked equivalent; the memory engine's 500/300 was
 *    silently turned into 480/320).
 */
class ToolOutputBudgetTest {

    private val cjkLine = "日志条目：数据库连接超时，正在重试该请求"
    private val asciiLine = "2026-11-21T10:00:00.123 INFO worker-1 handled request payload ok"

    private fun mixedText(cjkLines: Int, asciiLines: Int): String =
        (1..cjkLines).joinToString("\n") { cjkLine } + "\n" +
            (1..asciiLines).joinToString("\n") { asciiLine }

    @Test
    fun `head samples the head and tail samples the tail`() {
        val text = mixedText(cjkLines = 200, asciiLines = 200)

        // Head region is CJK: ~1 character per token (plus the ASCII newlines).
        val headChars = charsForTokenBudget(text, tokens = 400, fromEnd = false)
        assertTrue("head chars=$headChars should be ~400", headChars in 400..460)

        // Tail region is ASCII: ~3 characters per token, so the tail sample buys ~3x the characters
        // the (CJK-dense) head sample gets for the same token budget.
        val tailChars = charsForTokenBudget(text, tokens = 400, fromEnd = true)
        assertTrue("tail chars=$tailChars should be ~1200", tailChars in 1_150..1_260)

        // Contrast: with the current implementation, sampling the same text from the head returns
        // far fewer characters than the tail sample, i.e. the direction flag materially changes
        // the budget. This is a property of the present code, not a replay of the previous version.
        val headSampled = charsForTokenBudget(text, tokens = 400, fromEnd = false)
        assertTrue(
            "head-sampled=$headSampled must be well below the tail's own sample ($tailChars)",
            headSampled < 600,
        )
    }

    @Test
    fun `line preview spends the caller's tail budget instead of re-splitting it`() {
        val text = mixedText(cjkLines = 80, asciiLines = 80)

        val preview = ToolOutputPool.smartPreview(
            fullText = text,
            headChars = 1_000,
            tailChars = 1_000,
            kind = ToolOutputPool.Kind.LOG,
        )
        val tail = preview.substringAfter("…\n")

        // 14 full ascii lines (67 chars + newline) fit in 1000 chars; the old double split gave
        // the tail 800 and produced ~750 chars, which fails this range.
        assertTrue("tail length=${tail.length} should use the full 1000-char tail budget", tail.length in 900..1_100)
        assertTrue("tail must keep the most recent lines", tail.trimEnd().endsWith(asciiLine))
    }
}
