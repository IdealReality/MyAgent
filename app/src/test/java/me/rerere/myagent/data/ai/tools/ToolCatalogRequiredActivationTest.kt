package me.rerere.myagent.data.ai.tools

import me.rerere.ai.core.Tool
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A narrowed sub-agent runs with a frozen allow-list. Its names can be catalog entries (a local
 * group outside the always-direct set, an MCP tool, a plugin tool), so the catalog has to
 * activate them up front or the child ends up with an empty tool surface.
 */
class ToolCatalogRequiredActivationTest {

    private fun fakeTool(name: String): Tool = Tool(
        name = name,
        description = "tool $name",
        execute = { emptyList() },
    )

    private fun catalogOf(vararg names: String) = ToolCatalog(
        names.map { ToolCatalogEntry(it, "summary for $it", ToolCatalogSource.PLUGIN, fakeTool(it)) },
    )

    @Test
    fun `required names become the whole active set`() {
        val catalog = catalogOf("read_file", "trpg_dice", "mcp__vps__file")
        val activation = ToolActivationState()
        activation.activate(catalog, listOf("read_file"))

        activation.activateRequired(catalog, listOf("trpg_dice", "mcp__vps__file"))

        assertEquals(setOf("trpg_dice", "mcp__vps__file"), activation.active())
    }

    @Test
    fun `unknown names are ignored instead of failing the surface`() {
        val catalog = catalogOf("trpg_dice")
        val activation = ToolActivationState()

        activation.activateRequired(catalog, listOf("trpg_dice", "ghost_tool"))

        assertEquals(setOf("trpg_dice"), activation.active())
    }

    @Test
    fun `an allow-list larger than the schema cap keeps the first names in order`() {
        val names = (1..25).map { "tool_$it" }
        val catalog = catalogOf(*names.toTypedArray())
        val activation = ToolActivationState()

        activation.activateRequired(catalog, names)

        val active = activation.active()
        assertEquals(TOOL_CATALOG_MAX_ACTIVE_SCHEMAS, active.size)
        assertEquals(names.take(TOOL_CATALOG_MAX_ACTIVE_SCHEMAS).toSet(), active)
    }

    @Test
    fun `required activation releases names that are not on the list`() {
        val catalog = catalogOf("read_file", "trpg_dice")
        val activation = ToolActivationState()
        activation.activate(catalog, listOf("read_file"))

        activation.activateRequired(catalog, listOf("trpg_dice"))

        assertEquals(setOf("trpg_dice"), activation.active())
    }
}
