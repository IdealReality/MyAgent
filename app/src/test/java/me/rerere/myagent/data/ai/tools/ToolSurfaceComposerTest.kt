package me.rerere.myagent.data.ai.tools

import me.rerere.ai.core.Tool
import me.rerere.myagent.subagent.SubAgentSurface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The composer is the one place that decides "what the model sees" vs "what a plugin may call".
 * These tests drive it the way `ChatService` does — real [SubAgentSurface] freeze included — so
 * the collaboration that used to live inline in the service has a failing test when it breaks.
 */
class ToolSurfaceComposerTest {

    private fun tool(name: String): Tool = Tool(
        name = name,
        description = "tool $name",
        execute = { emptyList() },
    )

    private fun names(tools: List<Tool>) = tools.map { it.name }

    private fun identityFreeze(tools: List<Tool>) = tools

    @After
    fun tearDown() {
        SubAgentSurface.clearAll()
    }

    @Test
    fun `direct turn ships every plugin tool and keeps them out of the host pool`() {
        val builtin = listOf(tool("read_file"))
        val runtime = listOf(tool("trpg_dice"))
        val admin = listOf(tool("plugin_write"))

        val surface = ToolSurfaceComposer.compose(
            builtinTools = builtin,
            pluginRuntime = runtime,
            pluginAdmin = admin,
            useCatalog = false,
            cataloguedPluginNames = emptySet(),
            freeze = ::identityFreeze,
        )

        assertEquals(listOf("read_file", "trpg_dice", "plugin_write"), names(surface.tools))
        assertEquals(listOf("read_file"), names(surface.hostTools))
    }

    @Test
    fun `catalogued turn ships only the plugin schemas it activated`() {
        val builtin = listOf(
            tool("tool_search"),
            tool("tool_open"),
            tool("tool_close"),
            tool("trpg_dice"),
        )

        val surface = ToolSurfaceComposer.compose(
            builtinTools = builtin,
            pluginRuntime = listOf(tool("trpg_dice")),
            pluginAdmin = listOf(tool("plugin_write")),
            useCatalog = true,
            cataloguedPluginNames = setOf("trpg_dice"),
            freeze = ::identityFreeze,
        )

        // The authoring tool was not opened, so it must not cost a schema.
        assertEquals(
            listOf("tool_search", "tool_open", "tool_close", "trpg_dice"),
            names(surface.tools),
        )
        // ...and the activated plugin schema must not become callable from a plugin.
        assertEquals(listOf("tool_search", "tool_open", "tool_close"), names(surface.hostTools))
    }

    @Test
    fun `an activation landing mid-turn shows up on the next rebuild and still never in the host pool`() {
        val meta = listOf(tool("tool_search"), tool("tool_open"), tool("tool_close"))
        val runtime = listOf(tool("trpg_dice"))

        val stepOne = ToolSurfaceComposer.compose(
            builtinTools = meta,
            pluginRuntime = runtime,
            pluginAdmin = emptyList(),
            useCatalog = true,
            cataloguedPluginNames = emptySet(),
            freeze = ::identityFreeze,
        )
        assertEquals(listOf("tool_search", "tool_open", "tool_close"), names(stepOne.tools))

        // tool_open ran; the rebuild materializes the schema inside the built-in list.
        val stepTwo = ToolSurfaceComposer.compose(
            builtinTools = meta + tool("trpg_dice"),
            pluginRuntime = runtime,
            pluginAdmin = emptyList(),
            useCatalog = true,
            cataloguedPluginNames = setOf("trpg_dice"),
            freeze = ::identityFreeze,
        )

        assertEquals(listOf("tool_search", "tool_open", "tool_close", "trpg_dice"), names(stepTwo.tools))
        assertEquals(listOf("tool_search", "tool_open", "tool_close"), names(stepTwo.hostTools))
    }

    @Test
    fun `a plugin cannot shadow a built-in on a direct surface`() {
        val builtinRead = tool("read_file")
        val pluginRead = tool("read_file")

        val surface = ToolSurfaceComposer.compose(
            builtinTools = listOf(builtinRead),
            pluginRuntime = listOf(pluginRead),
            pluginAdmin = emptyList(),
            useCatalog = false,
            cataloguedPluginNames = emptySet(),
            freeze = ::identityFreeze,
        )

        assertEquals(1, surface.tools.size)
        assertSame(builtinRead, surface.tools.single())
        assertEquals(listOf("read_file"), names(surface.hostTools))
    }

    @Test
    fun `a narrowed sub-agent gets its allow-listed plugin tool and the headless floor still applies`() {
        val conversationId = Uuid.random()
        SubAgentSurface.freeze(
            conversationId = conversationId,
            assistant = null,
            requested = listOf("trpg_dice", "ask_user"),
        )

        val surface = ToolSurfaceComposer.compose(
            builtinTools = listOf(tool("tool_search"), tool("ask_user"), tool("trpg_dice")),
            pluginRuntime = listOf(tool("trpg_dice")),
            pluginAdmin = listOf(tool("plugin_write")),
            useCatalog = true,
            cataloguedPluginNames = setOf("trpg_dice"),
            freeze = { SubAgentSurface.apply(conversationId, it) },
        )

        // ask_user is refused headless, plugin_write was never allowed, tool_search was not
        // named — exactly the allow-list survives, and the host pool obeys it too.
        assertEquals(listOf("trpg_dice"), names(surface.tools))
        assertEquals(emptyList<String>(), names(surface.hostTools))
    }
}
