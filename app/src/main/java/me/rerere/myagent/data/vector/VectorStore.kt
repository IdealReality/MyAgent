package me.rerere.myagent.data.vector

import java.io.ByteArrayOutputStream
import kotlin.math.min
import me.rerere.myagent.data.datastore.SettingsStore
import me.rerere.myagent.data.db.dao.VectorChunkDao
import me.rerere.myagent.data.db.entity.VectorChunkEntity
import me.rerere.myagent.data.repository.WorkspaceRepository

/**
 * 稠密向量库：索引构建、检索、统计。模型通过 `vector_*` 工具直接用它。
 *
 * ## 为什么是「全量扫描 + Kotlin 算点积」而不是 ANN 索引
 *
 * 手机上的向量库规模是「一个 workspace 的文档」——几千到几万个 chunk。一次查询扫完全表是
 * 十几毫秒的内存点积，而 HNSW/IVF 的索引文件、重建成本与召回率调参在那点收益面前都是负的。
 * 真到需要 ANN 的量级，先把数据搬去 server 更合理。
 *
 * ## 语义空间
 *
 * 行里存的 (model, dim) 是可比性的判据。换模型后旧行不会被删（用户没要求），但也不参与
 * 新查询的排序——拿 A 模型的向量和 B 模型的查询算余弦，结果看起来像随机排序。检索结果的
 * `stale_chunks` 就是这份差额，用来告诉模型「要重建」，而不是让它以为库里没东西。
 */
class VectorStore(
    private val dao: VectorChunkDao,
    private val runtime: EmbeddingRuntime,
    private val workspaceRepository: WorkspaceRepository,
    private val settingsStore: SettingsStore,
) {

    data class IndexResult(
        val collection: String,
        val sources: Int,
        val chunks: Int,
        val dim: Int,
        val model: String,
        val skipped: List<String>,
        val elapsedMs: Long,
    )

    data class Hit(
        val collection: String,
        val source: String,
        val chunkIndex: Int,
        val title: String,
        val text: String,
        val score: Float,
    )

    data class SearchResult(
        val hits: List<Hit>,
        val queried: Int,
        /** 同集合里属于别的模型/维度的行数；>0 说明这部分内容不在当前语义空间里。 */
        val staleChunks: Int,
        val model: String,
        val dim: Int,
        val collections: List<String>,
    )

    data class CollectionStats(
        val name: String,
        val chunks: Int,
        val sources: Int,
        val minDim: Int,
        val maxDim: Int,
        val model: String,
        val updatedAt: Long,
    )

    data class SourceStats(
        val source: String,
        val sourceKind: String,
        val chunks: Int,
        val dim: Int,
        val model: String,
        val updatedAt: Long,
    )

    /** 设置里选的模型文件名（空 = 自动）。 */
    fun preferredModel(): String = settingsStore.settingsFlow.value.embeddingModelFile

    fun currentModelName(): String? =
        runtime.resolveModel(preferredModel())?.let { EmbeddingRuntime.displayNameOf(it) }

    fun status(): String = runtime.status(preferredModel())

    // ---------------------------------------------------------------- 编码

    suspend fun embed(text: String): EmbeddingOutput? =
        runtime.embedText(preferredModel(), text, isQuery = false)

    suspend fun embedQuery(text: String): EmbeddingOutput? =
        runtime.embedText(preferredModel(), text, isQuery = true)

    // ---------------------------------------------------------------- 索引

    /**
     * 把 [paths]（Rootfs 绝对路径，文件或目录）和/或 [text] 编码进 [collection]。
     *
     * [paths] 里的目录会展开成其中的文本文件；单次调用有文件数与块数上限，超出部分写进
     * `skipped` 而不是假装索引成功。同一来源重复索引会先删旧行（幂等）。
     */
    suspend fun index(
        workspaceId: String?,
        collection: String,
        paths: List<String>,
        text: String?,
        sourceName: String?,
    ): IndexResult {
        val started = System.currentTimeMillis()
        val preferred = preferredModel()
        val modelPath = runtime.resolveModel(preferred)
            ?: error("no embedding model is installed; install one in Settings > 向量索引模型 first")
        val modelName = EmbeddingRuntime.displayNameOf(modelPath)
        val skipped = ArrayList<String>()
        var dim = 0
        var sources = 0
        var chunks = 0

        // 先确认能编码：一次失败的原生载入不该在展开文件之后才发现。
        val probe = runtime.embedText(preferred, "dimension probe", isQuery = false)
            ?: error("embedding model could not be loaded: ${runtime.status(preferred)}")
        dim = probe.dim

        suspend fun indexOne(source: String, kind: String, body: String) {
            if (body.isBlank()) {
                skipped.add("$source (empty)")
                return
            }
            val pieces = TextChunker.chunk(body)
            if (pieces.isEmpty()) {
                skipped.add("$source (no text)")
                return
            }
            val rows = ArrayList<VectorChunkEntity>(pieces.size)
            var budgetHit = false
            for (piece in pieces) {
                if (chunks + rows.size >= MAX_CHUNKS_PER_CALL) {
                    // Do not write a partial source. replaceSource deletes every existing chunk
                    // of this source first, so persisting a truncated set would silently replace
                    // a complete index with a prefix of it — the rest of the file becomes
                    // unfindable until a later call (if there is one) re-indexes it.
                    skipped.add("$source (chunk budget reached; existing index kept)")
                    budgetHit = true
                    break
                }
                val embedded = runtime.embedText(preferred, piece.text, isQuery = false) ?: run {
                    skipped.add("$source (embedding failed at chunk ${piece.index})")
                    return
                }
                if (embedded.dim != dim) {
                    skipped.add("$source (dimension changed mid-index: ${embedded.dim} vs $dim)")
                    return
                }
                rows.add(
                    VectorChunkEntity(
                        collection = collection,
                        source = source,
                        sourceKind = kind,
                        chunkIndex = piece.index,
                        title = piece.title,
                        text = piece.text,
                        embedding = VectorCodec.encode(embedded.vector),
                        dim = embedded.dim,
                        model = modelName,
                        createdAt = System.currentTimeMillis(),
                    )
                )
            }
            if (rows.isEmpty() || budgetHit) return
            dao.replaceSource(collection, source, rows)
            sources++
            chunks += rows.size
        }

        if (!text.isNullOrBlank()) {
            val name = sourceName?.takeIf { it.isNotBlank() } ?: "text:${System.currentTimeMillis()}"
            indexOne(name, SOURCE_KIND_TEXT, text)
        }

        for (path in paths.filter { it.isNotBlank() }) {
            val files = runCatching { expandPath(workspaceId, path, skipped) }
                .getOrElse { e ->
                    skipped.add("$path (${e.message ?: e.javaClass.simpleName})")
                    emptyList()
                }
            for (file in files) {
                if (sources >= MAX_SOURCES_PER_CALL) {
                    skipped.add("$path (source budget reached; index the rest in a second call)")
                    break
                }
                if (chunks >= MAX_CHUNKS_PER_CALL) {
                    skipped.add("$path (chunk budget reached; index the rest in a second call)")
                    break
                }
                val body = runCatching { readText(workspaceId, file) }
                    .getOrElse { e ->
                        skipped.add("$file (${e.message ?: e.javaClass.simpleName})")
                        null
                    } ?: continue
                indexOne(file, SOURCE_KIND_FILE, body)
            }
        }

        return IndexResult(
            collection = collection,
            sources = sources,
            chunks = chunks,
            dim = dim,
            model = modelName,
            skipped = skipped,
            elapsedMs = System.currentTimeMillis() - started,
        )
    }

    /** 展开一条输入路径：文件本身，或目录树里的文本文件。上限 [MAX_SOURCES_PER_CALL]。 */
    private suspend fun expandPath(
        workspaceId: String?,
        path: String,
        skipped: MutableList<String>,
    ): List<String> {
        if (workspaceId.isNullOrBlank()) {
            skipped.add("$path (no workspace is bound to this assistant, so paths cannot be read)")
            return emptyList()
        }
        if (path.contains("..")) {
            skipped.add("$path (paths must not contain '..')")
            return emptyList()
        }
        val size = runCatching { workspaceRepository.rootfsFileSize(workspaceId, path) }.getOrNull()
        if (size != null && size > 0) {
            if (size > MAX_FILE_BYTES) {
                skipped.add("$path ($size bytes > ${MAX_FILE_BYTES / 1024} KiB per-file cap)")
                return emptyList()
            }
            if (!isIndexableName(path)) {
                skipped.add("$path (not a text file type)")
                return emptyList()
            }
            return listOf(path)
        }
        val tree = workspaceRepository.readFolderTree(workspaceId, path)
        if (tree.truncated) {
            skipped.add("$path (directory listing truncated; only the first entries were considered)")
        }
        return tree.entries
            .asSequence()
            .filter { !it.isDirectory }
            .filter { isIndexableName(it.path) }
            .filter { it.sizeBytes in 1..MAX_FILE_BYTES }
            .map { it.path }
            .take(MAX_SOURCES_PER_CALL)
            .toList()
    }

    private suspend fun readText(workspaceId: String?, path: String): String {
        if (workspaceId.isNullOrBlank()) error("no workspace is bound")
        val size = workspaceRepository.rootfsFileSize(workspaceId, path)
        require(size <= MAX_FILE_BYTES) { "file is too large ($size bytes)" }
        val out = ByteArrayOutputStream(min(size, MAX_FILE_BYTES).toInt().coerceAtLeast(16))
        workspaceRepository.exportRootfsFile(workspaceId, path, out)
        val bytes = out.toByteArray()
        require(bytes.none { it == 0.toByte() }) { "binary file (contains NUL bytes)" }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun isIndexableName(path: String): Boolean =
        path.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS

    // ---------------------------------------------------------------- 块级写入（记忆）

    /** 一个已切好的块。记忆同步按文档推进，块由调用方切（[TextChunker] / [MemoryChunker] 均可）。 */
    data class Chunk(val title: String, val text: String)

    /**
     * 把一整条来源（一个记忆文档）的块写进 [collection]，幂等覆盖。
     *
     * 与 [index] 的区别：调用方已经切好块，并且以「一个来源」为单位推进进度——记忆同步一次
     * 只处理有限个文档，剩下的下一轮继续。编码失败时返回 -1 且**不写**任何行，避免把一条
     * 来源换成半残的版本（旧内容还在，只是这次没刷新）。
     *
     * @return 写入的块数；-1 表示当前没有可用编码器或编码中途失败。
     */
    suspend fun putChunks(
        collection: String,
        source: String,
        sourceKind: String,
        chunks: List<Chunk>,
    ): Int {
        if (chunks.isEmpty()) return 0
        val preferred = preferredModel()
        val modelName = runtime.resolveModel(preferred)
            ?.let { EmbeddingRuntime.displayNameOf(it) } ?: return -1
        val rows = ArrayList<VectorChunkEntity>(chunks.size)
        var dim = 0
        for (chunk in chunks) {
            val embedded = runtime.embedText(preferred, chunk.text, isQuery = false) ?: return -1
            if (rows.isNotEmpty() && embedded.dim != dim) return -1
            dim = embedded.dim
            rows.add(
                VectorChunkEntity(
                    collection = collection,
                    source = source,
                    sourceKind = sourceKind,
                    chunkIndex = rows.size,
                    title = chunk.title,
                    text = chunk.text,
                    embedding = VectorCodec.encode(embedded.vector),
                    dim = embedded.dim,
                    model = modelName,
                    createdAt = System.currentTimeMillis(),
                )
            )
        }
        dao.replaceSource(collection, source, rows)
        return rows.size
    }

    // ---------------------------------------------------------------- 检索

    suspend fun search(
        query: String,
        collection: String?,
        k: Int,
        minScore: Float,
    ): SearchResult = scanAndRank(query, k, minScore, collection = collection, prefix = null)

    /**
     * 在一族集合里检索（`collection LIKE prefix%`）。
     *
     * 记忆块按 `memory:<scopeId>` 分集合存，一个助手可能同时读私有与共用两个 scope。逐集合
     * 各查一次会把查询向量重算 N 遍；前缀扫描只编码一次，再在 Kotlin 里按集合名过滤。
     */
    suspend fun searchInPrefix(
        prefix: String,
        query: String,
        k: Int,
        minScore: Float = 0f,
    ): SearchResult = scanAndRank(query, k, minScore, collection = null, prefix = prefix)

    private suspend fun scanAndRank(
        query: String,
        k: Int,
        minScore: Float,
        collection: String?,
        prefix: String?,
    ): SearchResult {
        val embedded = embedQuery(query)
            ?: error("cannot embed the query: ${status()}")
        val top = ArrayList<Hit>(k + 1)
        var offset = 0
        var scanned = 0

        while (true) {
            val page = if (prefix != null) {
                dao.pageInPrefix(
                    prefix = prefix,
                    model = embedded.model,
                    dim = embedded.dim,
                    limit = SCAN_PAGE_SIZE,
                    offset = offset,
                )
            } else {
                dao.page(
                    collection = collection,
                    model = embedded.model,
                    dim = embedded.dim,
                    limit = SCAN_PAGE_SIZE,
                    offset = offset,
                )
            }
            if (page.isEmpty()) break
            for (row in page) {
                scanned++
                // 脏行（列里的 dim 与 blob 长度不一致）不该让整次检索失败：跳过它，
                // 其余行照常排序。写入端保证两者一致，这里是读取端的最后一道闸。
                val score = VectorRanking.score(embedded.vector, row) ?: continue
                if (score < minScore) continue
                top.add(
                    Hit(
                        collection = row.collection,
                        source = row.source,
                        chunkIndex = row.chunkIndex,
                        title = row.title,
                        text = row.text,
                        score = score,
                    )
                )
                if (top.size > k * 4) {
                    // 控制内存：只留当前最高的 k 条（跨页累积后仍是全局 top-k）。
                    top.sortByDescending { it.score }
                    while (top.size > k) top.removeAt(top.size - 1)
                }
            }
            if (page.size < SCAN_PAGE_SIZE) break
            offset += SCAN_PAGE_SIZE
        }

        val ranked = top.sortedByDescending { it.score }.take(k)
        val total = if (prefix != null) dao.countInPrefix(prefix) else dao.countInCollection(collection)
        val comparable = if (prefix != null) {
            dao.countInPrefixForScan(prefix, embedded.model, embedded.dim)
        } else {
            dao.countForScan(collection, embedded.model, embedded.dim)
        }
        return SearchResult(
            hits = ranked,
            queried = scanned,
            staleChunks = (total - comparable).coerceAtLeast(0),
            model = embedded.model,
            dim = embedded.dim,
            collections = ranked.map { it.collection }.distinct(),
        )
    }

    // ---------------------------------------------------------------- 管理

    suspend fun collections(): List<CollectionStats> =
        dao.collectionStats().map {
            CollectionStats(
                name = it.collection,
                chunks = it.chunks,
                sources = it.sources,
                minDim = it.minDim,
                maxDim = it.maxDim,
                model = it.model,
                updatedAt = it.updatedAt,
            )
        }

    suspend fun sources(collection: String, limit: Int = 100): List<SourceStats> =
        dao.sources(collection, limit).map {
            SourceStats(
                source = it.source,
                sourceKind = it.sourceKind,
                chunks = it.chunks,
                dim = it.dim,
                model = it.model,
                updatedAt = it.updatedAt,
            )
        }

    suspend fun deleteSource(collection: String, source: String): Int =
        dao.deleteSource(collection, source)

    suspend fun clearCollection(collection: String): Int = dao.clearCollection(collection)

    suspend fun clearAll(): Int = dao.clearAll()

    companion object {
        const val DEFAULT_COLLECTION = "default"

        /** 单个文件的上限。超过这个体量的文本更像数据而不是知识文档。 */
        const val MAX_FILE_BYTES: Long = 1_000_000L

        /**
         * 一次工具调用最多索引多少条来源（文件/文本）。
         *
         * 这个上限是「一次工具调用的墙钟预算」换算出来的，不是数据库能力：手机上编码一块
         * 约几十毫秒，800 块已经在几十秒量级，再多就会撞上 turn 预算，让模型看到一次
         * 半途而废的调用。超出部分宁可让下一次调用继续，也不要让它超时。
         */
        const val MAX_SOURCES_PER_CALL: Int = 50

        /** 一次工具调用最多写入多少块。 */
        const val MAX_CHUNKS_PER_CALL: Int = 800

        private const val SCAN_PAGE_SIZE = 256

        const val SOURCE_KIND_FILE = "file"
        const val SOURCE_KIND_TEXT = "text"

        /** 会被索引的扩展名。二进制格式（pdf/docx/图片）不在其中：它们要先抽出文本。 */
        val TEXT_EXTENSIONS: Set<String> = setOf(
            "txt", "md", "markdown", "json", "jsonl", "csv", "tsv", "log",
            "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "rs", "go",
            "c", "h", "cc", "cpp", "hpp", "cs", "rb", "php", "swift", "lua",
            "sh", "bash", "zsh", "fish", "ps1", "bat",
            "yml", "yaml", "toml", "ini", "conf", "properties", "sql",
            "html", "htm", "css", "scss", "xml", "tex", "rst", "org",
        )
    }
}
