package me.rerere.myagent.data.trpg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coverage for [splitTrpgDialogue]. This runs on every assistant message of a TRPG assistant,
 * so the two failure modes matter equally: recognising nothing (cards never appear) and
 * recognising too much (ordinary prose gets chopped into fake NPC bubbles).
 */
class TrpgDialogueTest {

    @Test
    fun `npc lines and narration split in order`() {
        val text = """
            门轴发出干涩的响声。

            **管家莫里斯**：老爷吩咐过，地下室不许进。
            他的手一直按在门框上。

            **凯尔**：我只是看看。
        """.trimIndent()

        val blocks = splitTrpgDialogue(text)!!
        assertEquals(
            listOf(
                TrpgDialogueBlock.Narration("门轴发出干涩的响声。"),
                TrpgDialogueBlock.Line("管家莫里斯", "老爷吩咐过，地下室不许进。\n他的手一直按在门框上。"),
                TrpgDialogueBlock.Line("凯尔", "我只是看看。"),
            ),
            blocks,
        )
    }

    @Test
    fun `blank line ends a multi-line speech`() {
        val text = """
            **声音**：第一个问题。
            第二个问题。

            然后门开了。
        """.trimIndent()

        val blocks = splitTrpgDialogue(text)!!
        assertEquals(
            listOf(
                TrpgDialogueBlock.Line("声音", "第一个问题。\n第二个问题。"),
                TrpgDialogueBlock.Narration("然后门开了。"),
            ),
            blocks,
        )
    }

    @Test
    fun `plain markdown with no speaker line is not touched`() {
        assertNull(splitTrpgDialogue("这是一段普通回复，没有任何角色台词。"))
        assertNull(splitTrpgDialogue("**重点**：这是一条说明，不是台词。".replace("**重点**：", "**重点** ")))
        assertNull(splitTrpgDialogue(""))
    }

    @Test
    fun `ordinary bold colon prose is only split when it looks like a speaker line`() {
        // 一个真正的台词行才触发拆分；`**注意**：` 这种会被当台词（约定如此），
        // 所以调用方只在跑团助手上启用。
        val blocks = splitTrpgDialogue("**注意**：带好手电筒。")!!
        assertEquals(listOf(TrpgDialogueBlock.Line("注意", "带好手电筒。")), blocks)
    }

    @Test
    fun `speaker name length is bounded`() {
        val longName = "很".repeat(20)
        assertNull(splitTrpgDialogue("**$longName**：台词"))
    }

    @Test
    fun `half-width colon works too`() {
        val blocks = splitTrpgDialogue("**Narrator**: The door opens.")!!
        assertTrue(blocks.single() is TrpgDialogueBlock.Line)
        assertEquals("Narrator", (blocks.single() as TrpgDialogueBlock.Line).speaker)
    }
}
