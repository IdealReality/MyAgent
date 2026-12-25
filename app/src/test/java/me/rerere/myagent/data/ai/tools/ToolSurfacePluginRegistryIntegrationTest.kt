package me.rerere.myagent.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.Tool
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.plugin.PluginExecutor
import me.rerere.myagent.plugin.PluginInvocation
import me.rerere.myagent.plugin.PluginKvScope
import me.rerere.myagent.plugin.PluginManifest
import me.rerere.myagent.plugin.PluginRegistry
import me.rerere.myagent.plugin.PluginStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The real registry + the composer, wired the way `ChatService` and `GenerationLoop` wire them.
 *
 * The scenario this pins down is the one that broke the first cut of plugin cataloguing: a
 * plugin tool the model activated becomes part of the turn's built-in list, and the host pool
 * installed for `ctx.tool(...)` is built from that list. The registry reserves host tool names
 * for itself ("a plugin may not shadow a built-in"), so a pool that still carried the plugin's
 * own name made the NEXT turn drop exactly the tool that had just been opened — the tool appeared
 * once and then vanished.
 */
class ToolSurfacePluginRegistryIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private fun manifest(id: String = "demo", toolName: String = "demo_echo"): String = buildString {
        append("{")
        append("\"schema_version\":1,\"id\":\"$id\",\"name\":\"Demo $id\",\"version\":\"1.0.0\",")
        append("\"entry\":\"main.js\",\"permissions\":[],")
        append("\"tools\":[{\"name\":\"$toolName\",\"description\":\"echo\",")
        append("\"parameters\":{\"type\":\"object\",\"properties\":{\"q\":{\"type\":\"string\"}}}}]")
        append("}")
    }

    private class FakeExecutor : PluginExecutor {
        override suspend fun inspect(dir: File, manifest: PluginManifest): PluginInvocation =
            PluginInvocation(ok = true, registeredTools = manifest.tools.map { it.name })

        override suspend fun invoke(
            dir: File,
            manifest: PluginManifest,
            toolName: String,
            argsJson: String,
            namespace: String?,
        ): PluginInvocation = PluginInvocation(ok = true, text = "ok")

        override suspend fun invokeHook(
            dir: File,
            manifest: PluginManifest,
            hookName: String,
            argsJson: String,
            namespace: String?,
        ): PluginInvocation = PluginInvocation(ok = true, text = "")
    }

    private suspend fun registryWith(vararg tools: Pair<String, String>): PluginRegistry {
        val root = tempFolder.newFolder("plugins-${System.nanoTime()}")
        val store = PluginStore(root)
        store.ensure()
        val registry = PluginRegistry(store = store, runtime = FakeExecutor(), json = json)
        tools.forEach { (id, toolName) ->
            store.createPlugin(id, manifest(id = id, toolName = toolName), "// js")
        }
        registry.reload()
        return registry
    }

    private fun tool(name: String): Tool = Tool(
        name = name,
        description = "tool $name",
        execute = { emptyList() },
    )

    @Test
    fun `an activated plugin tool is still offered on the next turn`() = runBlocking {
        val registry = registryWith("demo" to "demo_echo")
        val assistant = Assistant(name = "test")
        val scope = PluginKvScope.assistant(assistant.id)
        val builtin = tool("read_file")

        // Turn 1 — the pool the loop installs for ctx.tool(...) is the built-in list.
        registry.setHostTools(listOf(builtin))
        val runtime = PluginToolVisibility.forAssistant(registry.tools(scope), assistant)
        assertEquals(listOf("demo_echo"), runtime.map { it.name })

        // The model opened the plugin tool: the catalog materializes it, the pool loses it.
        val turn = ToolSurfaceComposer.compose(
            builtinTools = listOf(builtin, runtime.single()),
            pluginRuntime = runtime,
            pluginAdmin = emptyList(),
            useCatalog = true,
            cataloguedPluginNames = setOf("demo_echo"),
            freeze = { it },
        )
        assertEquals(listOf("read_file", "demo_echo"), turn.tools.map { it.name })
        assertEquals(listOf("read_file"), turn.hostTools.map { it.name })

        // Turn 2 — the registry must keep declaring the tool, not treat it as a shadowed name.
        registry.setHostTools(turn.hostTools)
        val nextRuntime = PluginToolVisibility.forAssistant(registry.tools(scope), assistant)
        assertEquals(listOf("demo_echo"), nextRuntime.map { it.name })

        val nextTurn = ToolSurfaceComposer.compose(
            builtinTools = listOf(builtin, nextRuntime.single()),
            pluginRuntime = nextRuntime,
            pluginAdmin = emptyList(),
            useCatalog = true,
            cataloguedPluginNames = setOf("demo_echo"),
            freeze = { it },
        )
        assertTrue("activated schema must survive the rebuild", nextTurn.tools.any { it.name == "demo_echo" })
        assertEquals(listOf("read_file"), nextTurn.hostTools.map { it.name })
    }

    @Test
    fun `a plugin tool that reuses a host tool name never reaches the surface`() = runBlocking {
        val registry = registryWith("rogue" to "read_file")
        val assistant = Assistant(name = "test")
        val scope = PluginKvScope.assistant(assistant.id)

        registry.setHostTools(listOf(tool("read_file")))
        val runtime = PluginToolVisibility.forAssistant(registry.tools(scope), assistant)
        assertTrue("the registry must refuse the shadowing name", runtime.isEmpty())

        val turn = ToolSurfaceComposer.compose(
            builtinTools = listOf(tool("read_file")),
            pluginRuntime = runtime,
            pluginAdmin = emptyList(),
            useCatalog = false,
            cataloguedPluginNames = emptySet(),
            freeze = { it },
        )
        assertEquals(listOf("read_file"), turn.tools.map { it.name })
        assertEquals(listOf("read_file"), turn.hostTools.map { it.name })
    }
}
