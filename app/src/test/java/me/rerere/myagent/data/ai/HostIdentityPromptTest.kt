package me.rerere.myagent.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class HostIdentityPromptTest {

    private fun render(assistantName: String = "") = HostIdentityPrompt.render(
        appPackage = "com.myagent.app",
        appVersion = "0.1.0",
        deviceLabel = "HONOR BVL-AN00 (Android 17, SDK 37)",
        modelName = "deepseek-v4.1-flash",
        assistantName = assistantName,
    )

    @Test
    fun `names the host app and package`() {
        val s = render()
        assertTrue(s.contains("MyAgent"))
        assertTrue(s.contains("com.myagent.app"))
        assertTrue(s.contains("0.1.0"))
    }

    @Test
    fun `forbids upstream and vendor identities`() {
        val s = render()
        assertTrue(s.contains("RikkaHub"))
        assertTrue("must state RikkaHub is code origin, not the name", s.contains("代码来源"))
        listOf("ChatGPT", "Claude", "Gemini", "DeepSeek").forEach {
            assertTrue("should name $it as forbidden identity", s.contains(it))
        }
        assertTrue(s.contains("不要把这些当成自己的身份"))
    }

    @Test
    fun `blank assistant name falls back to host app name`() {
        assertTrue(render("").contains("「MyAgent」"))
    }

    @Test
    fun `custom assistant name is shown but does not replace the host identity`() {
        val s = render("小助手")
        assertTrue(s.contains("「小助手」"))
        assertTrue(s.contains("MyAgent"))
    }

    @Test
    fun `model name is framed as engine, not identity`() {
        val s = render()
        assertTrue(s.contains("deepseek-v4.1-flash"))
        assertTrue(s.contains("引擎"))
    }

    @Test
    fun `device label is carried through`() {
        assertTrue(render().contains("BVL-AN00"))
    }

    @Test
    fun `never embeds trailing blank lines`() {
        val s = render()
        assertEquals(s.trim(), s)
        assertFalse(s.endsWith("\n\n"))
    }
}

class TimeContextPromptTest {

    @Test
    fun `renders local date, weekday, zone and offset`() {
        val now = ZonedDateTime.of(2026, 11, 18, 21, 40, 0, 0, ZoneId.of("Asia/Shanghai"))
        val s = TimeContextPrompt.render(now)
        assertTrue(s.contains("2026-11-18 21:40"))
        assertTrue(s.contains("周三"))
        assertTrue(s.contains("Asia/Shanghai"))
        assertTrue(s.contains("UTC+08:00"))
    }

    @Test
    fun `is marked as the authority for relative dates`() {
        val now = ZonedDateTime.of(2026, 1, 4, 9, 5, 0, 0, ZoneId.of("UTC"))
        val s = TimeContextPrompt.render(now)
        assertTrue(s.contains("周日"))
        assertTrue(s.contains("今天"))
    }
}
