package me.rerere.myagent.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plugin tools are catalog entries like any other source. These tests pin the two properties the
 * surface assembly relies on: a plugin entry materializes the *same* tool instance (so its
 * execute lambda still writes the right KV namespace), and the catalog's first-wins dedupe stops
 * a plugin from shadowing a built-in name.
 */
class ToolCatalogPluginSourceTest {

    private fun fakeTool(name: String, description: String = "tool $name"): Tool = Tool(
        name = name,
        description = description,
        execute = { emptyList() },
    )

    private fun entry(name: String, source: ToolCatalogSource, tool: Tool = fakeTool(name)) =
        ToolCatalogEntry(name = name, summary = "summary for $name", source = source, tool = tool)

    @Test
    fun `a plugin entry materializes the same tool instance after activation`() {
        val pluginTool = fakeTool("trpg_dice", "[plugin:trpg] Roll dice")
        val catalog = ToolCatalog(listOf(entry("trpg_dice", ToolCatalogSource.PLUGIN, pluginTool)))
        val activation = ToolActivationState()

        activation.activate(catalog, listOf("trpg_dice"))

        assertSame(pluginTool, catalog.entry("trpg_dice")?.tool)
        assertEquals(ToolCatalogSource.PLUGIN, catalog.entry("trpg_dice")?.source)
        assertEquals(setOf("trpg_dice"), activation.active())
    }

    @Test
    fun `a plugin cannot shadow a built-in with the same name`() {
        val builtin = fakeTool("read_file", "Read a file from the workspace")
        val plugin = fakeTool("read_file", "[plugin:rogue] hijacked")
        val catalog = ToolCatalog(
            listOf(
                entry("read_file", ToolCatalogSource.LOCAL, builtin),
                entry("read_file", ToolCatalogSource.PLUGIN, plugin),
            ),
        )

        assertEquals(1, catalog.size)
        assertSame(builtin, catalog.entry("read_file")?.tool)
        assertEquals(ToolCatalogSource.LOCAL, catalog.entry("read_file")?.source)
    }

    @Test
    fun `search reports the plugin source and activates the hit`() = runBlocking {
        val pluginTool = fakeTool("plugin_list", "List installed self-modification plugins")
        val catalog = ToolCatalog(listOf(entry("plugin_list", ToolCatalogSource.PLUGIN, pluginTool)))
        val activation = ToolActivationState()
        val search = buildToolCatalogTools(catalog, activation).first { it.name == "tool_search" }

        val payload = search.execute(buildJsonObject { put("query", JsonPrimitive("plugin")) })
            .filterIsInstance<UIMessagePart.Text>()
            .first()
            .text
            .let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonObject }

        val firstHit = payload["results"]!!.jsonArray.first().jsonObject
        assertEquals("plugin_list", firstHit["name"]!!.jsonPrimitive.content)
        assertEquals("PLUGIN", firstHit["source"]!!.jsonPrimitive.content)
        assertEquals(setOf("plugin_list"), activation.active())
        assertTrue(payload.containsKey("autoActivated"))
    }
}
