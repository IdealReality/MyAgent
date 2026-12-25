package me.rerere.myagent.data.ai.tools

import me.rerere.ai.core.Tool

/**
 * The single owner of the two lists one turn hands out: **what the model sees** and **what a
 * plugin may call** (`ctx.tool(...)`).
 *
 * ## Why this exists
 *
 * These two lists used to be assembled in three places — `ChatService` built the model surface,
 * `GenerationLoop` appended plugin tools afterwards, and `PluginRegistry.setHostTools` got
 * whichever list the caller happened to pass. Three consequences, all real:
 *
 *  1. Plugin tools were invisible to `tool_search` on a catalogued turn (they were appended after
 *     the catalog had already been built), so a progressive surface silently lost capabilities.
 *  2. The host pool had to exclude plugin tools by hand, or a plugin could call another plugin's
 *     tools and the registry would drop the very tools it had just activated (its "a plugin may
 *     not shadow a built-in name" set is built from the host pool).
 *  3. Nothing forced "a plugin may not shadow a built-in" onto the model surface itself, so a
 *     duplicate name could reach the provider — which rejects the request.
 *
 * ## Contract
 *
 * - **Direct surface** (`useCatalog == false`): every built-in tool plus every plugin tool. A
 *   plugin tool whose name equals a built-in one is dropped (built-in wins), which matches the
 *   registry's own rule.
 * - **Catalogued surface** (`useCatalog == true`): the built-ins the caller assembled (the
 *   catalog already materialized whichever plugin tools the model activated) — nothing is
 *   appended, so a plugin schema costs tokens only after `tool_open`.
 * - `freeze` is applied to the finished, deduped model list. It is a parameter rather than a
 *   `SubAgentSurface` call so this file stays out of the sub-agent package; the caller passes
 *   its conversation's filter, and a narrowed sub-agent ends up with exactly its allow-list.
 * - **Host pool** is the built-ins after the same `freeze` filter, minus the plugin schemas that
 *   actually shipped in a catalogued turn. Direct-mode plugin tools never entered the built-in
 *   list, so they are absent by construction, and a narrowed sub-agent's pool cannot reach a
 *   tool its allow-list excluded.
 */
object ToolSurfaceComposer {

    data class Surface(val tools: List<Tool>, val hostTools: List<Tool>)

    /**
     * @param builtinTools the caller's assembled non-plugin surface. In a catalogued turn this
     *   already contains the `tool_search`/`tool_open`/`tool_close` meta tools and every schema
     *   activated so far — including activated plugin schemas.
     * @param pluginRuntime tools declared by loaded plugins (already filtered by assistant mode
     *   and the per-tool deny list).
     * @param pluginAdmin the always-on plugin authoring tools.
     * @param useCatalog whether this turn ships a progressive catalog.
     * @param cataloguedPluginNames plugin names the catalog materialized this turn. Only these
     *   are removed from the host pool: the pool is built from [builtinTools], so subtracting by
     *   name is precise for exactly this subset.
     * @param freeze the conversation's frozen-surface filter (identity when not a sub-agent).
     */
    fun compose(
        builtinTools: List<Tool>,
        pluginRuntime: List<Tool>,
        pluginAdmin: List<Tool>,
        useCatalog: Boolean,
        cataloguedPluginNames: Set<String>,
        freeze: (List<Tool>) -> List<Tool>,
    ): Surface {
        val builtinNames = HashSet<String>(builtinTools.size)
        builtinTools.mapTo(builtinNames) { it.name }
        val pluginTools = pluginRuntime + pluginAdmin
        val merged = buildList(builtinTools.size + pluginTools.size) {
            addAll(builtinTools)
            if (!useCatalog) {
                // Direct mode: plugin tools ride every request. A plugin name never shadows a
                // built-in one — same precedence the registry applies before it hands them over.
                addAll(pluginTools.filterNot { it.name in builtinNames })
            }
        }
        val tools = freeze(dedupeByToolName(merged))
        // The pool a plugin calls through obeys the same frozen surface as the model's list:
        // before this, the pool WAS the caller's post-freeze list, and a narrowed sub-agent
        // must not let a plugin reach a tool its allow-list excluded.
        val frozenBuiltins = if (cataloguedPluginNames.isEmpty()) {
            freeze(builtinTools)
        } else {
            freeze(builtinTools).filterNot { it.name in cataloguedPluginNames }
        }
        return Surface(tools = tools, hostTools = frozenBuiltins)
    }

    /**
     * Drop tool names that appear twice, keeping the first occurrence.
     *
     * The provider rejects a request that names the same tool twice, and two surface sources can
     * legitimately produce one name (a plugin declaring a tool the assistant also ships, a
     * catalogued tool whose group was just enabled). Built-ins are added first, so the first
     * occurrence — the app's own tool — wins. Returns the original list when there is nothing to
     * drop, so the common path allocates one set and no copy.
     */
    private fun dedupeByToolName(tools: List<Tool>): List<Tool> {
        if (tools.size < 2) return tools
        val seen = HashSet<String>(tools.size)
        val duplicate = tools.any { !seen.add(it.name) }
        return if (duplicate) tools.distinctBy { it.name } else tools
    }
}
