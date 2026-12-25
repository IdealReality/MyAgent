package me.rerere.myagent.data.memory

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * 记忆引擎 v1 · 三工具（P2）。平移 omp memory-engine.js 的工具语义：
 *
 *  - memory_recall(query, layer?, k?)  → 混合检索命中块（向量召回 + BM25，按名次融合；来源层/路径/行号/摘要）；零命中时给"弃权"提示
 *  - memory_guide()                    → 自检段+记忆地图+会话目录（导航，不耗正文预算）
 *  - memory_write(file, content, mode) → 写 L3 文档（**需用户批准**，沿用 ColdMemoryTools 批准模式）
 *
 * 索引进程内重建（每次工具调用现算，规模上限 ~几千块毫秒级）；
 * 索引不可用时工具返回提示字符串，不抛错（omp 降级纪律）。
 */
object MemoryToolsV1 {

    private const val DEFAULT_K = 8
    private const val MAX_K = 20

    /** BM25 候选池下限：多取这些条给融合留名次空间（向量侧同理，见 recall 里的 k*3）。 */
    private const val VECTOR_CANDIDATE_FLOOR = 50

    /** 单次写入上限（字符）。 */
    private const val MEMORY_WRITE_MAX_CHARS = 8_000

    /** 单个文档总上限（字符）：超过说明该拆成多篇，而不是一篇无限长文。 */
    private const val MEMORY_DOC_MAX_CHARS = 64_000

    /**
     * 凭证形状。命中即拒绝写入：记忆会自动注入回模型，密钥一旦入库就会反复回放给 provider
     * 和日志，这一层是唯一可靠的拦截点（写入前，落盘之前）。
     */
    private fun findSecretShape(text: String): String? = SecretShapes.detect(text)

    fun build(
        json: Json,
        engine: AssistantMemoryEngine,
        assistant: me.rerere.myagent.data.model.Assistant,
    ): List<Tool> {
        val scopes = engine.scopesOf(assistant)
        val readScopeIds = scopes.read
        val writeScopeId = scopes.write
        val sharedLabel = MemoryScopeResolver.scopeLabel(me.rerere.myagent.data.memory.AssistantMemoryStore.GLOBAL_SCOPE_ID)

        // P6 · 命中展示预算：单块上限 + 总预算（对齐 omp 的块级返回，而不是 200 字摘要）。
        val PER_HIT_CHARS = 900
        val TOTAL_CHARS = 4200

        fun renderHits(hits: List<MemoryHit>): String = buildString {
            if (hits.isEmpty()) {
                append("No memory hits. Either the memory has no related content, or the query has no verbatim anchor into it.")
                append(" Use memory_guide() to browse what exists, or rephrase with distinctive words.")
            } else {
                appendLine("Found ${hits.size} memory hits:")
                var used = 0
                hits.forEachIndexed { i, h ->
                    if (used >= TOTAL_CHARS) {
                        appendLine("[$i] layer=${h.layer} scope=${h.scope} path=${h.path}:L${h.startLine} — omitted (output budget reached; re-query with a narrower layer or smaller k)")
                        return@forEachIndexed
                    }
                    val remaining = TOTAL_CHARS - used
                    val body = h.text.ifBlank { h.snippet }
                    val clipped = body.take(minOf(PER_HIT_CHARS, remaining))
                    used += clipped.length
                    appendLine("[$i] layer=${h.layer} scope=${h.scope} path=${h.path}:L${h.startLine}-${h.startLine + body.lines().size - 1} score=%.3f".format(h.score))
                    appendLine("    title: ${h.title.take(80)}")
                    appendLine(clipped)
                    if (body.length > clipped.length) appendLine("    …(clipped; full text: read ${h.path} near line ${h.startLine})")
                }
            }
        }

        return listOf(
            Tool(
                name = "memory_recall",
                description = """
                Search this assistant's persistent memory (L1 summary / L2 episode archive / L3 knowledge docs / N skill notes / L4 session catalog).
                Retrieval is hybrid: dense-vector recall over the same memory blocks (collection `memory:<scope>`,
                fused with BM25 by reciprocal rank) plus keyword BM25. Both the assistant's private layer and the
                shared layer (used by all assistants) are searched; every hit is tagged with `scope=self` or `scope=shared`.
                Returns ranked hits with layer, file path, line number and a snippet.

                Use it when the user refers to earlier work, a past decision, a preference, or anything you
                would otherwise have to guess. Chinese and English both fine; a paraphrase works now that
                vector recall contributes candidates, but distinctive words still improve precision.
                """.trimIndent(),
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("query", buildJsonObject {
                                put("type", "string")
                                put("description", "Search keywords (Chinese or English)")
                            })
                            put("layer", buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray {
                                    add("L1"); add("L2"); add("L3"); add("N"); add("L4")
                                })
                                put("description", "Optional layer filter (default: all layers); N = skill notes (reusable how-to notes the agent wrote itself)")
                            })
                            put("k", buildJsonObject {
                                put("type", "integer")
                                put("description", "Max hits to return (default 8, max 20)")
                            })
                        },
                        required = listOf("query")
                    )
                },
                needsApproval = { false },
                execute = {
                    val params = it.jsonObject
                    val query = params["query"]?.jsonPrimitive?.contentOrNull
                        ?: return@Tool listOf(UIMessagePart.Text("memory_recall: query is required"))
                    val layer = params["layer"]?.jsonPrimitive?.contentOrNull
                    val k = (params["k"]?.jsonPrimitive?.intOrNull ?: DEFAULT_K).coerceIn(1, MAX_K)
                    val result = runCatching {
                        // P6：引擎级缓存索引（freshnessToken 命中时零重建）
                        val index = engine.index(readScopeIds)
                        // 先把记忆文档增量同步进向量库（每轮限量）。首次建库会跨多轮完成，
                        // 期间向量侧可能少几条——BM25 那一路始终是全量的。
                        index.docs.groupBy { it.scopeId }.forEach { (scopeId, docs) ->
                            if (scopeId.isNotBlank()) engine.syncVectorIndex(scopeId, docs)
                        }
                        // 先多取一圈候选，融合才有排序空间。
                        val candidates = index.search(
                            query,
                            layer = layer,
                            limit = maxOf(k, VECTOR_CANDIDATE_FLOOR),
                        )
                        // 真正的稠密召回：与 BM25 独立产生候选，不是拿 BM25 结果重排。
                        val vector = engine.vectorRecallIfEnabled(query, readScopeIds, layer, k * 3)
                        if (vector.isEmpty()) {
                            // 向量库还空 / 编码器不可用：退回原语义（BM25 + 可选重排）。
                            engine.rerankIfEnabled(query, candidates, k)
                        } else {
                            MemoryFusion.fuse(candidates, vector, k)
                        }
                    }.getOrElse { e ->
                        return@Tool listOf(
                            UIMessagePart.Text("memory_recall: index unavailable (${e.javaClass.simpleName}); falling back to memory_guide().")
                        )
                    }
                    listOf(UIMessagePart.Text(renderHits(result)))
                },
            ),
            Tool(
                name = "memory_guide",
                description = """
                Navigate this assistant's memory: stats, memory map (what exists per layer),
                and the recent-session catalog (L4). Read-only and cheap.

                Call it first when you don't know what the memory contains or where to look.
                """.trimIndent(),
                parameters = { InputSchema.Obj(properties = buildJsonObject {}, required = emptyList()) },
                needsApproval = { false },
                execute = {
                    val text = runCatching {
                        buildString {
                            appendLine("=== Memory guide ===")
                            readScopeIds.forEach { sid ->
                                val label = MemoryScopeResolver.scopeLabel(sid)
                                val s = engine.store(sid).stats(sid)
                                appendLine(
                                    "[$label] episodes(L2): ${s.episodeCount} (${s.unlearnedCount} unlearned) | " +
                                        "docs(L3): ${s.docsCount} | notes(N): ${engine.store(sid).listNoteFiles(sid).size} | sessions(L4): ${s.sessionCount} | L1 chars: ${s.l1Chars}"
                                )
                            }
                            appendLine()
                            appendLine("Layers: L1_summary.md (auto-injected) | episodes/YYYY-MM.jsonl (verbatim archive) | docs/*.md (knowledge) | notes/*.md (skill notes, layer=N) | sessions_index.json (session catalog)")
                            appendLine("Vector recall: ${engine.embeddingStatus()}")
                            appendLine("Scopes: self = this assistant only | shared = every assistant (write with memory_write(..., scope=\"shared\"))")
                            appendLine()
                            val selfId = readScopeIds.firstOrNull { it != me.rerere.myagent.data.memory.AssistantMemoryStore.GLOBAL_SCOPE_ID }
                                ?: readScopeIds.first()
                            val idx = engine.store(selfId).readSessionsIndex(selfId)
                            if (idx.sessions.isNotEmpty()) {
                                appendLine("Recent sessions (self):")
                                idx.sessions.take(10).forEach { s ->
                                    appendLine("- ${s.title.ifBlank { s.firstPrompt.take(50) }} | ${s.turns} turns | ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(s.endTs))}")
                                }
                            } else {
                                appendLine("No sessions recorded yet.")
                            }
                        }
                    }.getOrElse { "memory_guide: unavailable (${it.javaClass.simpleName})" }
                    listOf(UIMessagePart.Text(text))
                },
            ),
            Tool(
                name = "memory_write",
                description = """
                Persist durable knowledge into this assistant's L3 knowledge base (docs/*.md).

                Write things worth keeping across conversations: user preferences, project facts,
                conventions, how-tos. Use mode=append for journals/logs, mode=overwrite to rewrite a doc,
                mode=edit to replace one text occurrence. See memory_guide for what docs exist.

                scope="self" (default) writes to this assistant only. scope="shared" writes to the memory
                every assistant can read — use it ONLY for knowledge that is universally true (user identity,
                device conventions, long-term agreements), never for one conversation's private details.
                """.trimIndent(),
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("file", buildJsonObject {
                                put("type", "string")
                                put("description", "Markdown file name (single segment, .md suffix, e.g. user-preferences.md)")
                            })
                            put("scope", buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray { add("self"); add("shared") })
                                put("description", "self (default, this assistant only) / shared (all assistants)")
                            })
                            put("content", buildJsonObject {
                                put("type", "string")
                                put("description", "Content to write (max 8000 chars; credential-shaped text such as private keys, API tokens or password assignments is refused)")
                            })
                            put("mode", buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray { add("append"); add("overwrite"); add("edit") })
                                put("description", "append (default) / overwrite / edit (replace oldText with content)")
                            })
                            put("oldText", buildJsonObject {
                                put("type", "string")
                                put("description", "Required for mode=edit: the exact text to replace")
                            })
                        },
                        required = listOf("file", "content")
                    )
                },
                // 用户批准（DESIGN 1.2：沿用 ColdMemoryTools 批准模式）
                needsApproval = { true },
                execute = {
                    val params = it.jsonObject
                    val file = params["file"]?.jsonPrimitive?.contentOrNull
                        ?: return@Tool listOf(UIMessagePart.Text("memory_write: file is required"))
                    val content = params["content"]?.jsonPrimitive?.contentOrNull
                        ?: return@Tool listOf(UIMessagePart.Text("memory_write: content is required"))
                    val mode = params["mode"]?.jsonPrimitive?.contentOrNull ?: "append"
                    val oldText = params["oldText"]?.jsonPrimitive?.contentOrNull
                    val scopeParam = params["scope"]?.jsonPrimitive?.contentOrNull ?: "self"
                    val targetScopeId = if (scopeParam == sharedLabel) {
                        me.rerere.myagent.data.memory.AssistantMemoryStore.GLOBAL_SCOPE_ID
                    } else {
                        writeScopeId
                    }
                    val targetStore = engine.store(targetScopeId)

                    // 文件名校验（对齐 ColdMemoryRules 严格性：单段 + .md + 无 ..）
                    val name = file.trim()
                    val invalid = name.isEmpty() || name == "." || name == ".." ||
                        name.contains('/') || name.contains('\\') || name.contains("..") ||
                        !name.endsWith(".md", ignoreCase = true)
                    if (invalid) {
                        return@Tool listOf(
                            UIMessagePart.Text("memory_write: invalid file name '$name' (single segment, .md only, no path separators)")
                        )
                    }
                    // 加固（对齐 omp learn 的纪律）：
                    //  - 单次写入上限：一段 JSON 或整页正文不该进 L3；
                    //  - 凭证形状直接拒绝：一旦落盘，之后每次 memory_recall 都会把它回放给模型；
                    //  - 原子写：先 .tmp 再 rename，进程被杀不留半截文档；
                    //  - append 去重：同样的内容重复追加只留一份。
                    if (content.length > MEMORY_WRITE_MAX_CHARS) {
                        return@Tool listOf(
                            UIMessagePart.Text(
                                "memory_write: content too large (${content.length} chars > $MEMORY_WRITE_MAX_CHARS). " +
                                    "Store the durable conclusion only; put long material in a workspace file instead."
                            )
                        )
                    }
                    findSecretShape(content)?.let { shape ->
                        return@Tool listOf(
                            UIMessagePart.Text(
                                "memory_write: refused — content looks like a credential ($shape). " +
                                    "Remove the secret value (keep at most a pointer such as 'token stored in <place>') and retry."
                            )
                        )
                    }
                    val result = runCatching {
                        val target = java.io.File(targetStore.docsDir(targetScopeId), name)
                        val existing = if (target.exists()) {
                            runCatching { target.readText() }.getOrDefault("")
                        } else {
                            ""
                        }
                        val next: String = when (mode) {
                            "overwrite" -> content
                            "edit" -> {
                                val old = oldText
                                    ?: error("oldText is required for mode=edit")
                                if (!existing.contains(old)) error("oldText not found in $name")
                                existing.replaceFirst(old, content)
                            }
                            else -> {
                                if (content.isNotBlank() && existing.contains(content.trim())) {
                                    return@Tool listOf(
                                        UIMessagePart.Text("memory_write: skipped — identical content already present in docs/$name")
                                    )
                                }
                                buildString {
                                    if (existing.isNotEmpty()) {
                                        append(existing)
                                        if (!existing.endsWith("\n")) appendLine()
                                    }
                                    append(content)
                                }
                            }
                        }
                        if (next.length > MEMORY_DOC_MAX_CHARS) {
                            error("document would exceed $MEMORY_DOC_MAX_CHARS chars; split it into several files")
                        }
                        targetStore.writeDocAtomic(targetScopeId, name, next)
                        "memory_write: ok scope=$scopeParam file=docs/$name mode=$mode bytes=${next.toByteArray(Charsets.UTF_8).size}"
                    }.getOrElse { "memory_write: failed (${it.message})" }
                    listOf(UIMessagePart.Text(result))
                },
            ),
            Tool(
                name = "behavior_recall",
                description = """
                Recall what you or the user actually DID before — not what was said.

                Covers: tool calls you made (name, key argument, success/failure), settings the user
                changed (which key, old → new), and pages they visited. Newest first.

                Use it when the task depends on prior actions ("我上次改的那个文件", "之前那轮你跑了什么命令").
                The 3 most recent behaviors are already injected into every turn; this tool goes deeper.
                Read-only.
                """.trimIndent(),
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("query", buildJsonObject {
                                put("type", "string")
                                put("description", "Keywords matched against action / target / detail (empty = latest)")
                            })
                            put("source", buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray { add("agent"); add("ui") })
                                put("description", "agent = your tool calls, ui = the user's settings/page actions")
                            })
                            put("since_days", buildJsonObject {
                                put("type", "integer")
                                put("description", "Only behaviors newer than N days (optional)")
                            })
                            put("k", buildJsonObject {
                                put("type", "integer")
                                put("description", "Max results, 1-30 (default 10)")
                            })
                        },
                        required = emptyList()
                    )
                },
                needsApproval = { false },
                execute = {
                    val params = it.jsonObject
                    val query = params["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val source = params["source"]?.jsonPrimitive?.contentOrNull
                    val sinceDays = params["since_days"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    val k = (params["k"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 10).coerceIn(1, 30)
                    val hits = runCatching {
                        engine.searchBehaviors(
                            assistant = assistant,
                            query = query,
                            limit = (k * 2).coerceAtMost(60),
                            sinceDays = sinceDays,
                        )
                    }.getOrElse { e ->
                        return@Tool listOf(
                            UIMessagePart.Text("behavior_recall: unavailable (${e.javaClass.simpleName})")
                        )
                    }
                    val filtered = if (source == "agent" || source == "ui") {
                        hits.filter { it.event.source == source }
                    } else {
                        hits
                    }.take(k)
                    if (filtered.isEmpty()) {
                        val hint = if (query.isBlank()) "" else " for '$query'"
                        return@Tool listOf(UIMessagePart.Text("behavior_recall: no matching behaviors$hint"))
                    }
                    val text = buildString {
                        appendLine("=== Behaviors (${filtered.size}) ===")
                        filtered.forEach { appendLine(me.rerere.myagent.data.behavior.BehaviorPrompt.detailLine(it)) }
                        appendLine()
                        appendLine("Remove a wrong entry from the assistant's memory page (行为 tab).")
                    }
                    listOf(UIMessagePart.Text(text))
                },
            ),
        )
    }
}
