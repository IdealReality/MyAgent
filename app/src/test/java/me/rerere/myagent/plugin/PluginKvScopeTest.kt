package me.rerere.myagent.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

/**
 * Coverage for the per-assistant KV partition. The user-facing requirement is blunt: several
 * TRPG assistants, each with its own story, plus a daily-driver assistant that must not inherit
 * any of it. A leak here is silent (the other assistant just sees someone else's character sheet),
 * so both directions are pinned: isolation, and adopting the pre-upgrade global state exactly once.
 */
class PluginKvScopeTest {

    @Test
    fun `assistant scopes round trip`() {
        val scope = PluginKvScope.assistant("abc")
        assertEquals("assistant:abc", scope)
        val stored = PluginKvScope.key(scope, "trpg.scene")
        assertEquals("trpg.scene", PluginKvScope.strip(scope, stored))
        assertEquals(scope, PluginKvScope.namespaceOf(stored))
    }

    @Test
    fun `unscoped keys keep the old shape and never leak across scopes`() {
        assertNull(PluginKvScope.assistant(null))
        assertNull(PluginKvScope.assistant(""))
        assertEquals("trpg.scene", PluginKvScope.key(null, "trpg.scene"))
        assertEquals("trpg.scene", PluginKvScope.strip(null, "trpg.scene"))
        // 带分区的键在未分区视图里不可见，反之亦然。
        assertNull(PluginKvScope.strip(null, PluginKvScope.key("assistant:a", "k")))
        assertNull(PluginKvScope.strip("assistant:b", PluginKvScope.key("assistant:a", "k")))
        assertNull(PluginKvScope.namespaceOf("trpg.scene"))
    }

    @Test
    fun `store isolates two assistants and adopts legacy state once`() {
        val root = Files.createTempDirectory("plugin-store-scope").toFile()
        try {
            val store = PluginStore(root)
            val a = PluginKvScope.assistant("a")!!
            val b = PluginKvScope.assistant("b")!!

            store.kvSet("trpg", "trpg.scene", "{\"campaign\":\"A团\"}", a)
            store.kvSet("trpg", "trpg.scene", "{\"campaign\":\"B团\"}", b)
            assertEquals("{\"campaign\":\"A团\"}", store.kvGet("trpg", "trpg.scene", a))
            assertEquals("{\"campaign\":\"B团\"}", store.kvGet("trpg", "trpg.scene", b))
            // 未分区视图看不到任何助手的数据
            assertNull(store.kvGet("trpg", "trpg.scene"))

            // 升级前数据（无分区）只会被第一个认领的助手拿走。
            store.kvSet("trpg", "trpg.rolls", "[]")
            assertEquals(1, store.adoptUnscopedKv("trpg", a))
            assertEquals("[]", store.kvGet("trpg", "trpg.rolls", a))
            assertEquals(0, store.adoptUnscopedKv("trpg", b))
            assertNull(store.kvGet("trpg", "trpg.rolls", b))
            // 幂等：再认领一次也不会搬东西
            assertEquals(0, store.adoptUnscopedKv("trpg", a))
        } finally {
            root.deleteRecursively()
        }
    }
}
