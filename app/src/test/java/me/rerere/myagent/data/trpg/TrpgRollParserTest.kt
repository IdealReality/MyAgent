package me.rerere.myagent.data.trpg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Coverage for [parseTrpgRoll]: the chat UI turns `trpg_dice` output into a card only when this
 * parser recognises it, so a false negative costs a card and a false positive would render wrong
 * numbers. Samples are copied verbatim from `app/src/main/assets/plugins/trpg/main.js`.
 */
class TrpgRollParserTest {

    @Test
    fun `coc plain roll keeps target level and picked number`() {
        val text = """
            [RNG:trpg_dice] CoC 7e 检定 · 侦查 · 目标 55
            十位 [5] 个位 [3] → 53
            结果：困难成功（极难≤11 困难≤27 普通≤55 大失败=100）
            来源：trpg_dice（点数已确定，叙事必须与之一致，禁止改写）
        """.trimIndent()

        val roll = parseTrpgRoll(text)!!
        assertEquals(TrpgSystem.COC7E, roll.system)
        assertEquals("侦查", roll.label)
        assertEquals(55, roll.target)
        assertEquals(53, roll.roll)
        assertEquals(TrpgOutcome.HARD_SUCCESS, roll.outcome)
        assertEquals("困难成功", roll.outcomeText)
    }

    @Test
    fun `coc bonus dice reads the picked value not the candidate list`() {
        val text = """
            [RNG:trpg_dice] CoC 7e 检定 · 聆听 · 目标 60
            奖励骰 +1：十位候选 [3, 8] 个位 [4] → [34, 84]
            取值 34（取最有利）
            结果：普通成功（极难≤12 困难≤30 普通≤60 大失败=100）
            来源：trpg_dice（点数已确定，叙事必须与之一致，禁止改写）
        """.trimIndent()

        val roll = parseTrpgRoll(text)!!
        assertEquals(34, roll.roll)
        assertEquals(TrpgOutcome.SUCCESS, roll.outcome)
        assertEquals(60, roll.target)
    }

    @Test
    fun `coc fumble is classified before failure`() {
        val text = """
            [RNG:trpg_dice] CoC 7e 检定 · 闪避 · 目标 40
            十位 [9] 个位 [7] → 97
            结果：大失败（极难≤8 困难≤20 普通≤40 大失败=96-100）
        """.trimIndent()

        val roll = parseTrpgRoll(text)!!
        assertEquals(97, roll.roll)
        assertEquals(TrpgOutcome.FUMBLE, roll.outcome)
    }

    @Test
    fun `dnd roll keeps dc total and verdict`() {
        val text = """
            [RNG:trpg_dice] DnD 5e 检定 · 攀爬 · DC 15 · 修正 +4
            d20 [12] 取 12 → 16 → 成功
            来源：trpg_dice（点数已确定，叙事必须与之一致，禁止改写）
        """.trimIndent()

        val roll = parseTrpgRoll(text)!!
        assertEquals(TrpgSystem.DND5E, roll.system)
        assertEquals("攀爬", roll.label)
        assertEquals(15, roll.dc)
        assertEquals(12, roll.roll)
        assertEquals(16, roll.total)
        assertEquals(TrpgOutcome.SUCCESS, roll.outcome)
    }

    @Test
    fun `generic single roll total`() {
        val text = """
            [RNG:trpg_dice] 3d6+2 · 伤害
            骰 [2, 5, 1] = 8 + 2 = 10
            来源：trpg_dice（点数已确定，叙事必须与之一致，禁止改写）
        """.trimIndent()

        val roll = parseTrpgRoll(text)!!
        assertEquals(TrpgSystem.GENERIC, roll.system)
        assertEquals("伤害", roll.label)
        assertEquals(10, roll.roll)
        assertEquals(TrpgOutcome.UNKNOWN, roll.outcome)
    }

    @Test
    fun `generic repeat keeps the grand total`() {
        val text = """
            [RNG:trpg_dice] 1d6 ×3 · 先攻
            结果 [3, 5, 2] 合计 10
            来源：trpg_dice（点数已确定，叙事必须与之一致，禁止改写）
        """.trimIndent()

        val roll = parseTrpgRoll(text)!!
        assertEquals(10, roll.total)
        assertEquals("先攻", roll.label)
    }

    @Test
    fun `unrelated or errored output is not a roll`() {
        assertNull(parseTrpgRoll(""))
        assertNull(parseTrpgRoll("""{"error":"无法解析骰子表达式 'abc'"}"""))
        assertNull(parseTrpgRoll("普通助手回复，没有掷骰。"))
    }

    @Test
    fun `near-miss header prefix is rejected`() {
        // The marker must be the literal tool tag, not any text mentioning RNG.
        assertNull(parseTrpgRoll("[RNG:trpg] CoC 7e 检定 · 侦查 · 目标 55"))
    }
}
