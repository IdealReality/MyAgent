package me.rerere.myagent.data.trpg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coverage for [TrpgStateReader.parse] — the sheet panel's only data source. The KV file stores
 * stringified JSON per key, so a regression here shows up as a blank panel rather than a crash;
 * these tests pin the double-decode plus the two `facts` shapes the plugin has ever written.
 */
class TrpgStateReaderTest {

    private fun kv(scene: String, sheets: String, rolls: String): String = """
        {
          "trpg.scene": ${scene.jsonString()},
          "trpg.sheets": ${sheets.jsonString()},
          "trpg.rolls": ${rolls.jsonString()},
          "rng.counter": "17"
        }
    """.trimIndent()

    private fun String.jsonString(): String =
        "\"" + replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    @Test
    fun `scene clocks sheets and rolls are decoded`() {
        val text = kv(
            scene = """{"campaign":"暗夜之门","act":2,"location":"地下室","time":"03:20","npcs":["管家莫里斯"],"clues":["墙上的血字"],"facts":[{"n":1,"text":"门锁被撬"},{"n":2,"text":"电话线被剪"}],"clocks":{"仪式":{"value":3,"max":6}}}""",
            sheets = """{"凯尔":{"system":"coc7e","hp":{"cur":9,"max":12},"mp":{"cur":8,"max":10},"san":{"cur":42,"max":60},"luck":55,"status":["轻伤"],"items":["手电筒","左轮"],"notes":"左臂有旧疤","skills":{"侦查":55,"倾听":40}}}""",
            rolls = """[{"system":"coc7e","label":"侦查","target":55,"roll":37,"level":"困难成功","at":1700000000000}]""",
        )

        val snapshot = TrpgStateReader.parse(text)!!
        val scene = snapshot.scene!!
        assertEquals("暗夜之门", scene.campaign)
        assertEquals(2, scene.act)
        assertEquals("地下室", scene.location)
        assertEquals(listOf("管家莫里斯"), scene.npcs)
        assertEquals(listOf("墙上的血字"), scene.clues)
        assertEquals(listOf("门锁被撬", "电话线被剪"), scene.facts)

        assertEquals(1, snapshot.clocks.size)
        val clock = snapshot.clocks.first()
        assertEquals("仪式", clock.name)
        assertEquals(3, clock.value)
        assertEquals(6, clock.max)
        assertTrue(clock.ratio > 0.49f && clock.ratio < 0.51f)

        val sheet = snapshot.sheets.single()
        assertEquals("凯尔", sheet.name)
        assertEquals(TrpgBar(cur = 9, max = 12), sheet.hp)
        assertEquals(TrpgBar(cur = 42, max = 60), sheet.san)
        assertEquals(55, sheet.luck)
        assertEquals(listOf("轻伤"), sheet.status)
        assertEquals(listOf("手电筒", "左轮"), sheet.items)
        assertEquals(listOf("侦查" to 55, "倾听" to 40), sheet.skills)

        val roll = snapshot.rolls.single()
        assertEquals("困难成功", roll.level)
        assertEquals(37, roll.roll)
        assertEquals(55, roll.target)
    }

    @Test
    fun `legacy string facts are still readable`() {
        val text = kv(
            scene = """{"campaign":"旧档","facts":["第一条","第二条"]}""",
            sheets = "{}",
            rolls = "[]",
        )
        assertEquals(listOf("第一条", "第二条"), TrpgStateReader.parse(text)!!.scene!!.facts)
    }

    @Test
    fun `empty kv is an empty snapshot not a failure`() {
        val snapshot = TrpgStateReader.parse("{}")!!
        assertTrue(snapshot.isEmpty)
    }

    @Test
    fun `broken payload fails closed`() {
        assertNull(TrpgStateReader.parse("not json"))
        // Outer envelope valid, one inner payload broken: that field disappears, the rest survives.
        val text = """{"trpg.scene":"{oops","trpg.sheets":"{\"凯尔\":{\"hp\":{\"cur\":3,\"max\":3}}}"}"""
        val snapshot = TrpgStateReader.parse(text)!!
        assertNull(snapshot.scene)
        assertEquals(3, snapshot.sheets.single().hp!!.cur)
    }

    @Test
    fun `namespaced snapshots only see their own partition`() {
        val text = """
            {
              "assistant:A\u0001trpg.scene": "{\"campaign\":\"A团\"}",
              "assistant:B\u0001trpg.scene": "{\"campaign\":\"B团\"}"
            }
        """.trimIndent()
        assertEquals("A团", TrpgStateReader.parse(text, "assistant:A")!!.scene!!.campaign)
        assertEquals("B团", TrpgStateReader.parse(text, "assistant:B")!!.scene!!.campaign)
        assertTrue(TrpgStateReader.parse(text, "assistant:C")!!.isEmpty)
        // 未分区视图不应该看到任何一个助手的数据。
        assertTrue(TrpgStateReader.parse(text, null)!!.isEmpty)
    }

    @Test
    fun `missing file yields null`() {
        assertNull(TrpgStateReader.read(java.io.File(System.getProperty("java.io.tmpdir"), "no-such-dir-${System.nanoTime()}")))
    }
}
