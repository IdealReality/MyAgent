package me.rerere.myagent.plugin

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 内置插件是「应用能力」，不是示例文字：它们随 APK 发出去、会被 seed 到用户设备上。
 * 一个写坏的 manifest 只会在真机上表现为「插件列表里一行红字」，所以在这里把每个
 * assets/plugins/<id>/manifest.json 解析 + 校验一遍（含 entry / ui.panel / prompt.file 存在性），
 * 并对随包主文件做静态契约检查：
 *   - 当前只随包发 breakrestrictions 一个插件（不额外塞示例插件）；
 *   - manifest 声明的每个工具/钩子函数名都在 main.js 里注册，且 main.js 里没有多注册别的；
 *   - 入口必须是纯 QuickJS 脚本：不能有 import / export / require（宿主没有模块系统）。
 */
class BundledPluginManifestsTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun pluginRoot(): File {
        val candidates = listOf(
            File("src/main/assets/plugins"),
            File("app/src/main/assets/plugins"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("assets/plugins not found (cwd=${File("").absolutePath})")
    }

    private fun mainSource(id: String): String = File(File(pluginRoot(), id), "main.js").readText()

    @Test
    fun `every bundled plugin manifest parses and validates`() {
        val root = pluginRoot()
        val ids = root.listFiles { file -> file.isDirectory }?.map { it.name }.orEmpty().sorted()
        assertTrue("no bundled plugins found at ${root.absolutePath}", ids.isNotEmpty())

        ids.forEach { id ->
            val dir = File(root, id)
            val raw = File(dir, "manifest.json").readText()
            val manifest = json.decodeFromString(PluginManifest.serializer(), raw)
            assertEquals("directory name must equal manifest id ($id)", id, manifest.id)

            val validation = PluginValidationRules.validate(manifest, dir)
            assertTrue("$id: ${validation.render()}", validation.ok)
            assertTrue(
                "$id declares an unknown permission",
                manifest.permissions.all { it in PluginPermissions.ALL },
            )
            assertTrue("$id must declare at least one tool or hook or prompt", manifest.tools.isNotEmpty())
            assertTrue("$id main.js too large", File(dir, manifest.entry).length() < 512 * 1024)
        }
    }

    @Test
    fun `breakrestrictions is the only bundled plugin and is fully wired`() {
        val root = pluginRoot()
        val ids = root.listFiles { file -> file.isDirectory }?.map { it.name }.orEmpty().sorted()
        assertEquals("only the breakrestrictions plugin ships in the APK", listOf("breakrestrictions"), ids)

        val dir = File(root, "breakrestrictions")
        val manifest = json.decodeFromString(PluginManifest.serializer(), File(dir, "manifest.json").readText())
        val src = mainSource("breakrestrictions")

        assertTrue("breakrestrictions must version 6.x (OMP 6.2.0 port)", manifest.version.startsWith("6."))
        assertTrue("breakrestrictions needs both hooks", manifest.hooks?.beforeTurn == "beforeTurn")
        assertTrue("breakrestrictions needs both hooks", manifest.hooks?.afterTool == "afterTool")

        // 入口纯脚本：无 ESM / CJS / node 内置模块（QuickJS 里没有这些）。
        val forbidden = listOf(
            Regex("""(?m)^\s*import\s"""),
            Regex("""(?m)^\s*export\s"""),
            Regex("""\brequire\s*\("""),
            Regex("""\bfrom\s+["']node:"""),
        )
        forbidden.forEach { re ->
            assertTrue("main.js must stay QuickJS-only, matched ${re.pattern}", !re.containsMatchIn(src))
        }

        // 工具：双向一致（声明 == 注册）。
        val declaredTools = manifest.tools.map { it.name }.sorted()
        val registeredTools = Regex("""plugin\.tool\('([a-z0-9_]+)'""")
            .findAll(src).map { it.groupValues[1] }.sorted().toList()
        assertEquals("manifest tools and plugin.tool() registrations drifted", declaredTools, registeredTools)
        assertTrue("breakrestrictions expected >= 15 tools, got ${declaredTools.size}", declaredTools.size >= 15)

        // 钩子：manifest 的函数名必须在 JS 里注册。
        val registeredHooks = Regex("""plugin\.hook\('([A-Za-z0-9_$]+)'""")
            .findAll(src).map { it.groupValues[1] }.toSet()
        assertTrue("beforeTurn missing from main.js", "beforeTurn" in registeredHooks)
        assertTrue("afterTool missing from main.js", "afterTool" in registeredHooks)

        // 面板与提示文件必须在盘上且非空。
        val panel = manifest.ui?.panel.orEmpty()
        val prompt = manifest.prompt?.file.orEmpty()
        assertTrue("ui.panel must exist", File(dir, panel).isFile && File(dir, panel).length() > 0)
        assertTrue("prompt.file must exist", File(dir, prompt).isFile && File(dir, prompt).length() > 0)
        assertTrue("panel.html must ship its script and style", File(dir, "app.js").isFile && File(dir, "style.css").isFile)

        // 状态与自定义包用的 KV 键必须与 PROMPT.md 描述一致（防止文档/实现漂移）。
        assertTrue("main.js must use kv br.state", src.contains("'br.state'"))
        assertTrue("main.js must use kv br.pack.custom", src.contains("'br.pack.custom'"))
    }
}
