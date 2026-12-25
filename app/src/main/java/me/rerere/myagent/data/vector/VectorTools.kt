package me.rerere.myagent.data.vector

import java.util.Base64
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * 向量工具面：模型可以直接算向量、建库、做语义检索。
 *
 * 四个工具是同一件事的四步，不是四个互不相干的能力：
 *  - `vector_embed`   一段文字 → 一个归一化向量（模型自己拿去做相似度/聚类）
 *  - `vector_index`   文件/文本 → 切块 → 编码 → 落到 `/app-db` 的 `vector_chunk` 表
 *  - `vector_search`  查询 → 余弦排序 → 带来源的命中
 *  - `vector_collections`  看库里有什么、删单条来源、清空集合
 *
 * 所有失败都以「说明现状」的文本返回，不抛异常：没有装模型、没绑 workspace、文件不是文本，
 * 模型看到的是可执行的下一步（装模型 / 换路径 / 先抽文本），而不是一个栈。
 */
object VectorTools {

    private const val DEFAULT_K = 8
    private const val MAX_K = 30

    fun build(store: VectorStore, workspaceId: String?): List<Tool> = listOf(
        embedTool(store),
        indexTool(store, workspaceId),
        searchTool(store),
        collectionsTool(store),
    )

    private fun embedTool(store: VectorStore) = Tool(
        name = "vector_embed",
        description = """
            Compute the dense embedding vector of any text with the local embedding model.
            The vector is L2-normalised, so the similarity of two texts is just their dot product.

            Use it when you need vectors yourself: compare two pieces of text, cluster notes, or
            check whether a phrase is semantically close to another. For searching indexed files
            use vector_search instead - it does the same encoding plus ranking and provenance.

            Returns dim, model, and the vector as base64 little-endian float32 (default), a plain
            JSON array, or only an 8-number preview.
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("text", buildJsonObject {
                        put("type", "string")
                        put("description", "Text to embed (up to 8000 characters; longer input is truncated).")
                    })
                    put("format", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add("base64"); add("array"); add("preview")
                        })
                        put("description", "base64 (default, compact float32 little-endian), array (full JSON array), or preview (first 8 values).")
                    })
                },
                required = listOf("text"),
            )
        },
        needsApproval = { false },
        execute = { args ->
            val params = args.jsonObject
            val text = params["text"]?.jsonPrimitive?.contentOrNull
                ?: return@Tool listOf(UIMessagePart.Text("vector_embed: `text` is required"))
            val format = params["format"]?.jsonPrimitive?.contentOrNull ?: "base64"
            val embedded = runCatching { store.embed(text) }.getOrNull()
                ?: return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("error", "cannot embed text")
                            put("status", store.status())
                            put(
                                "hint",
                                "Install an embedding model in Settings > 向量索引模型, then retry."
                            )
                        }.toString()
                    )
                )
            val result = buildJsonObject {
                put("model", embedded.model)
                put("backend", embedded.backend.name)
                put("dim", embedded.dim)
                put("normalized", true)
                put("text_chars", minOf(text.length, EmbeddingRuntime.MAX_EMBED_CHARS))
                when (format) {
                    "array" -> putJsonArray("vector") { embedded.vector.forEach { add(it) } }
                    "preview" -> putJsonArray("vector_preview") {
                        embedded.vector.take(8).forEach { add(it) }
                    }
                    else -> {
                        put("encoding", "float32-little-endian-base64")
                        put("vector_base64", Base64.getEncoder().encodeToString(VectorCodec.encode(embedded.vector)))
                        putJsonArray("vector_preview") {
                            embedded.vector.take(8).forEach { add(it) }
                        }
                    }
                }
            }
            listOf(UIMessagePart.Text(result.toString()))
        },
    )

    private fun indexTool(store: VectorStore, workspaceId: String?) = Tool(
        name = "vector_index",
        description = """
            Build or refresh a dense vector index from files and/or inline text.
            Files are read from the assistant's bound workspace Rootfs (absolute paths, e.g.
            /workspace/docs). A directory is expanded into its text files. Documents are split into
            markdown-aware chunks, each chunk is embedded, and the rows are stored in the app
            database table `vector_chunk`.

            Re-indexing the same source is idempotent (old rows for that source are replaced), so
            this is also how you refresh a changed file. Binary files (pdf, docx, images) are
            skipped - extract their text first (e.g. pdftotext in workspace_shell) and index the
            result.

            Limits per call: ${VectorStore.MAX_SOURCES_PER_CALL} sources,
            ${VectorStore.MAX_CHUNKS_PER_CALL} chunks, ${VectorStore.MAX_FILE_BYTES / 1024} KiB per file.
            Anything skipped is reported - index the rest in a follow-up call.
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("paths", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put("description", "Rootfs absolute paths (files or directories) to index.")
                    })
                    put("text", buildJsonObject {
                        put("type", "string")
                        put("description", "Inline text to index instead of / in addition to files.")
                    })
                    put("collection", buildJsonObject {
                        put("type", "string")
                        put("description", "Collection name (default \"${VectorStore.DEFAULT_COLLECTION}\"). Use one collection per topic/project.")
                    })
                    put("source_name", buildJsonObject {
                        put("type", "string")
                        put("description", "Name recorded for inline `text` (default: text:<timestamp>).")
                    })
                },
                required = emptyList(),
            )
        },
        needsApproval = { false },
        execute = { args ->
            val params = args.jsonObject
            val paths = params["paths"]?.let { element ->
                runCatching { element.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull } }
                    .getOrDefault(emptyList())
            }.orEmpty()
            val text = params["text"]?.jsonPrimitive?.contentOrNull
            val collection = params["collection"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() } ?: VectorStore.DEFAULT_COLLECTION
            val sourceName = params["source_name"]?.jsonPrimitive?.contentOrNull
            if (paths.isEmpty() && text.isNullOrBlank()) {
                return@Tool listOf(
                    UIMessagePart.Text("vector_index: pass `paths` and/or `text` (nothing to index)")
                )
            }
            val result = runCatching {
                store.index(
                    workspaceId = workspaceId,
                    collection = collection,
                    paths = paths,
                    text = text,
                    sourceName = sourceName,
                )
            }.getOrElse { e ->
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("error", e.message ?: e.javaClass.simpleName)
                            put("status", store.status())
                        }.toString()
                    )
                )
            }
            val payload = buildJsonObject {
                put("collection", result.collection)
                put("sources_indexed", result.sources)
                put("chunks_indexed", result.chunks)
                put("dim", result.dim)
                put("model", result.model)
                put("elapsed_ms", result.elapsedMs)
                if (result.skipped.isNotEmpty()) {
                    putJsonArray("skipped") { result.skipped.forEach { add(it) } }
                }
                if (result.chunks == 0) {
                    put("hint", "Nothing was indexed. Check the skipped list: paths must exist inside the workspace Rootfs and be text files.")
                } else {
                    put("table", "/app-db/my_agent 表 vector_chunk（collection=${result.collection}）")
                }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )

    private fun searchTool(store: VectorStore) = Tool(
        name = "vector_search",
        description = """
            Semantic search over the dense vector index (cosine similarity on chunk embeddings).
            Returns the best-matching chunks with their source path, chunk index, title and score.
            Unlike keyword search this matches meaning: "her bracelet" can find a passage that only
            says "腕环".

            The library is shared with memory: collections named `memory:<scope>` hold this
            assistant's memory blocks (L1-L4) next to any workspace files indexed with
            vector_index. Omit `collection` to search across both. Set `min_score` to filter weak
            matches (cosine is roughly 0..1 for real text; 0.2-0.4 is a sensible floor).
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("query", buildJsonObject {
                        put("type", "string")
                        put("description", "Natural-language query (Chinese or English).")
                    })
                    put("collection", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional collection name; omit to search all.")
                    })
                    put("k", buildJsonObject {
                        put("type", "integer")
                        put("description", "Max hits (default $DEFAULT_K, max $MAX_K).")
                    })
                    put("min_score", buildJsonObject {
                        put("type", "number")
                        put("description", "Optional minimum cosine similarity (e.g. 0.25).")
                    })
                },
                required = listOf("query"),
            )
        },
        needsApproval = { false },
        execute = { args ->
            val params = args.jsonObject
            val query = params["query"]?.jsonPrimitive?.contentOrNull
                ?: return@Tool listOf(UIMessagePart.Text("vector_search: `query` is required"))
            val collection = params["collection"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val k = (params["k"]?.jsonPrimitive?.intOrNull ?: DEFAULT_K).coerceIn(1, MAX_K)
            val minScore = params["min_score"]?.jsonPrimitive?.floatOrNull ?: 0f
            val result = runCatching { store.search(query, collection, k, minScore) }
                .getOrElse { e ->
                    return@Tool listOf(
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("error", e.message ?: e.javaClass.simpleName)
                                put("status", store.status())
                                put("hint", "Index something with vector_index first, or install an embedding model.")
                            }.toString()
                        )
                    )
                }
            val payload = buildJsonObject {
                put("model", result.model)
                put("dim", result.dim)
                put("scanned_chunks", result.queried)
                if (result.staleChunks > 0) {
                    put("stale_chunks", result.staleChunks)
                    put(
                        "stale_hint",
                        "These rows were embedded with a different model/dimension and were skipped. Re-run vector_index to rebuild them for the current model."
                    )
                }
                putJsonArray("hits") {
                    result.hits.forEach { hit ->
                        add(buildJsonObject {
                            put("collection", hit.collection)
                            put("source", hit.source)
                            put("chunk", hit.chunkIndex)
                            if (hit.title.isNotBlank()) put("title", hit.title)
                            put("score", hit.score)
                            put("text", hit.text)
                        })
                    }
                }
                if (result.hits.isEmpty()) {
                    put("hint", "No chunk passed the score floor. Try a lower min_score, another collection, or index the material first.")
                }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )

    private fun collectionsTool(store: VectorStore) = Tool(
        name = "vector_collections",
        description = """
            Inspect or prune the vector library.
            action=list (default): collections with chunk/source counts, dimension and model, plus
            the current embedding model. action=sources: list indexed sources of one collection.
            action=delete_source: remove one source (file path or text name) from a collection.
            action=clear_collection / action=clear_all: delete rows (destructive; requires approval).
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add("list"); add("sources"); add("delete_source")
                            add("clear_collection"); add("clear_all")
                        })
                        put("description", "What to do (default list).")
                    })
                    put("collection", buildJsonObject {
                        put("type", "string")
                        put("description", "Collection for sources / delete_source / clear_collection.")
                    })
                    put("source", buildJsonObject {
                        put("type", "string")
                        put("description", "Source identifier for delete_source (as returned by vector_search).")
                    })
                },
                required = emptyList(),
            )
        },
        needsApproval = { args ->
            val action = runCatching {
                args.jsonObject["action"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            action == "clear_all" || action == "clear_collection" || action == "delete_source"
        },
        execute = { args ->
            val params = args.jsonObject
            val action = params["action"]?.jsonPrimitive?.contentOrNull ?: "list"
            val collection = params["collection"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val source = params["source"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

            val payload = runCatching {
                when (action) {
                    "sources" -> {
                        if (collection == null) error("`collection` is required for action=sources")
                        val rows = store.sources(collection)
                        buildJsonObject {
                            put("collection", collection)
                            putJsonArray("sources") {
                                rows.forEach { row ->
                                    add(buildJsonObject {
                                        put("source", row.source)
                                        put("kind", row.sourceKind)
                                        put("chunks", row.chunks)
                                        put("dim", row.dim)
                                        put("model", row.model)
                                        put("updated_at", row.updatedAt)
                                    })
                                }
                            }
                        }
                    }

                    "delete_source" -> {
                        if (collection == null || source == null) {
                            error("`collection` and `source` are required for action=delete_source")
                        }
                        val deleted = store.deleteSource(collection, source)
                        buildJsonObject {
                            put("collection", collection)
                            put("source", source)
                            put("deleted_chunks", deleted)
                        }
                    }

                    "clear_collection" -> {
                        if (collection == null) error("`collection` is required for action=clear_collection")
                        val deleted = store.clearCollection(collection)
                        buildJsonObject {
                            put("collection", collection)
                            put("deleted_chunks", deleted)
                        }
                    }

                    "clear_all" -> {
                        val deleted = store.clearAll()
                        buildJsonObject { put("deleted_chunks", deleted) }
                    }

                    else -> {
                        // 先把需要 IO/编码的数据全部取出来：JSON builder 的 lambda 里不适合
                        // 挂起，而且一次查询只该发生一次。
                        val currentModel = store.currentModelName() ?: ""
                        val status = store.status()
                        val stats = store.collections()
                        buildJsonObject {
                            put("current_model", currentModel)
                            put("status", status)
                            putJsonArray("collections") {
                                stats.forEach { entry ->
                                    add(buildJsonObject {
                                        put("collection", entry.name)
                                        put("chunks", entry.chunks)
                                        put("sources", entry.sources)
                                        put(
                                            "dim",
                                            if (entry.minDim == entry.maxDim) entry.minDim else -1
                                        )
                                        if (entry.minDim != entry.maxDim) {
                                            put("dim_range", "${entry.minDim}-${entry.maxDim}")
                                        }
                                        put("model", entry.model)
                                        put("updated_at", entry.updatedAt)
                                    })
                                }
                            }
                            put(
                                "hint",
                                "Search only compares rows from the current model and dimension; other rows stay until re-indexed."
                            )
                        }
                    }
                }
            }.getOrElse { e ->
                buildJsonObject { put("error", e.message ?: e.javaClass.simpleName) }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )
}
