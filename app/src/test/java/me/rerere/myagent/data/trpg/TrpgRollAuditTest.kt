package me.rerere.myagent.data.trpg

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Coverage for [auditTrpgRollClaim]. False positives are the expensive failure here (every
 * ordinary message would grow a warning line), so the tests pin the three accepted shapes and
 * a few lookalikes that must stay silent.
 */
class TrpgRollAuditTest {

    @Test
    fun `a tool result silences the audit`() {
        assertNull(auditTrpgRollClaim("你掷出 63，失败。", hasDiceToolResult = true))
    }

    @Test
    fun `explicit die equals value is a claim`() {
        assertNotNull(auditTrpgRollClaim("d100=63，失败。", hasDiceToolResult = false))
        assertNotNull(auditTrpgRollClaim("D20 = 12 → 成功", hasDiceToolResult = false))
    }

    @Test
    fun `spoken roll with a level word is a claim`() {
        assertNotNull(auditTrpgRollClaim("掷出 63，困难成功。", hasDiceToolResult = false))
        assertNotNull(auditTrpgRollClaim("你掷出97：大失败。", hasDiceToolResult = false))
    }

    @Test
    fun `quoted reference line is a claim`() {
        assertNotNull(auditTrpgRollClaim("> 侦查 55 → 63 · 失败", hasDiceToolResult = false))
    }

    @Test
    fun `plain numbers and time ranges stay silent`() {
        assertNull(auditTrpgRollClaim("再过 20 → 30 分钟天就亮了。", hasDiceToolResult = false))
        assertNull(auditTrpgRollClaim("你还有 3 点生命。", hasDiceToolResult = false))
        assertNull(auditTrpgRollClaim("", hasDiceToolResult = false))
        assertNull(auditTrpgRollClaim("掷出 63 点伤害", hasDiceToolResult = false))
    }
}
