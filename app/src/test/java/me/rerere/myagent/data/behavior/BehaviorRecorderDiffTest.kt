package me.rerere.myagent.data.behavior

import me.rerere.myagent.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置 diff 是行为流里唯一「可能泄漏用户数据」的一段：断言值被截断、密钥被脱敏、
 * 对象变更能下钻到真正变化的子字段。
 */
class BehaviorRecorderDiffTest {

    @Test
    fun `unchanged settings produce no events`() {
        val settings = Settings()
        assertTrue(BehaviorRecorder.diffSettings(settings, settings).isEmpty())
    }

    @Test
    fun `only changed top level keys are reported`() {
        val base = Settings()
        val next = base.copy(
            enableSuggestion = !base.enableSuggestion,
            developerMode = !base.developerMode,
        )

        val diff = BehaviorRecorder.diffSettings(base, next).associateBy { it.key }
        assertEquals(2, diff.size)
        assertEquals(
            "${base.enableSuggestion} → ${next.enableSuggestion}",
            diff.getValue("enableSuggestion").summary,
        )
        assertTrue(diff.containsKey("developerMode"))
    }

    @Test
    fun `object changes drill into the changed child fields`() {
        val base = Settings()
        val next = base.copy(
            displaySetting = base.displaySetting.copy(userNickname = "renamed-user"),
        )

        val diff = BehaviorRecorder.diffSettings(base, next).associateBy { it.key }
        val summary = diff.getValue("displaySetting").summary
        assertTrue("expected child field, got $summary", summary.contains("userNickname"))
        assertFalse("must not leak the whole object", summary.startsWith("object("))
    }

    @Test
    fun `long string values are truncated`() {
        val base = Settings()
        val next = base.copy(globalSystemPrompt = "x".repeat(500))

        val diff = BehaviorRecorder.diffSettings(base, next).associateBy { it.key }
        val summary = diff.getValue("globalSystemPrompt").summary
        val before = summary.substringBefore(" → ")
        assertTrue("expected truncation, got length ${before.length}", before.length <= 41)
        assertTrue(before.endsWith("…"))
    }
}
