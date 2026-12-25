package me.rerere.myagent.data.memory

import android.content.Context
import kotlinx.serialization.json.Json
import me.rerere.ai.core.Tool
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.data.vector.EmbeddingBackend
import me.rerere.myagent.data.vector.EmbeddingModelFiles
import me.rerere.myagent.data.vector.EmbeddingRuntime
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 助手记忆引擎 v1 · 模块入口（P1+P2，v2 多作用域）。
 *
 * Koin 单例，持有全部 scope 的 [AssistantMemoryStore]（同 scope 共用同一实例）。
 * ChatService 用 [writer] 挂生命周期（L2 切段）、用 [injectL1Prompt] 组装注入段、
 * 用 [toolsFor] 注册检索三工具；ChatToolFactory（P2）同样走 [toolsFor]；
 * AutoLearnWorker（P3）用 [store] 读未整理段。
 *
 * scope 解析见 [MemoryScopeResolver]：每个助手有私有记忆 `a-<uuid>`，并可同时读取
 * `__global__` 共用记忆；自动积累只写私有层，共用层靠显式 memory_write(scope=shared)
 * 或记忆页编辑维护。
 */
class AssistantMemoryEngine(
    private val context: Context,
    /**
     * 进程内唯一的嵌入模型。记忆重排与向量库共用它：一个 GGUF 载入后是几百 MB 原生内存，
     * 两边各载一次就是两倍常驻，电话上直接表现为「用一会儿就被系统杀掉」。
     */
    private val embeddingRuntime: EmbeddingRuntime = EmbeddingRuntime(context),
    /**
     * 记忆的稠密检索。null 只在 JVM 单测里出现：没有 Room 的表时记忆退回 BM25。
     */
    private val vectorIndex: MemoryVectorIndex? = null,
) {
    companion object {
        private const val TAG = "AssistantMemoryEngine"

        /**
         * 载入失败后的冷却：这段时间内同一个文件不再尝试载入。
         *
         * 一次原生载入失败要读一遍模型头、分配上下文再回滚，几秒起步；每轮 memory_recall
         * 都重来一次会把「降级」变成明显的卡顿。一分钟足够覆盖一次用户在这期间改设置/换模型。
         */
        private const val LOAD_RETRY_BACKOFF_MS = 60_000L

        /** 记忆根：files/assistants/memory/。 */
        fun memoryRoot(context: Context): File = File(context.filesDir, "assistants/memory")
    }

    /** P2 三工具用的 Json（与 ChatToolFactory 注入的等价配置）。 */
    private val json: Json = Json { ignoreUnknownKeys = true }

    private val stores = ConcurrentHashMap<String, AssistantMemoryStore>()

    // P6 · 进程内索引缓存：scope 组合 -> (freshnessToken, index)。文件未变时直接复用，
    // 避免 memory_recall 每次全量重建；快照目录不计入令牌（快照写入不应作废索引）。
    private val indexCache = ConcurrentHashMap<String, Pair<String, MemoryIndex>>()

    /** scope -> store。scope 目录内文件读写全走 store；跨 scope 无共享状态。 */
    fun store(scopeId: String): AssistantMemoryStore =
        stores.computeIfAbsent(scopeId) { AssistantMemoryStore(memoryRoot(context)) }

    /** 助手 -> 读写 scope 集合（私有 + 可选共用）。 */
    fun scopesOf(assistant: Assistant): MemoryScopeResolver.MemoryScopes =
        MemoryScopeResolver.scopesOf(assistant)

    // ---------- 行为记忆（data/behavior） ----------

    /** 行为流与四层记忆同根：`<memoryRoot>/<scopeId>/behaviors/YYYY-MM.jsonl`。 */
    val behaviorStore: me.rerere.myagent.data.behavior.BehaviorStore by lazy {
        me.rerere.myagent.data.behavior.BehaviorStore(memoryRoot(context))
    }

    /** 该助手可读的行为流（私有 + 共用），按时间倒序。 */
    fun readBehaviors(
        assistant: Assistant,
        limit: Int,
    ): List<me.rerere.myagent.data.behavior.BehaviorHit> =
        behaviorStore.read(scopesOf(assistant).read, limit)

    /** 行为检索（behavior_recall 工具）。 */
    fun searchBehaviors(
        assistant: Assistant,
        query: String,
        limit: Int,
        sinceDays: Int? = null,
    ): List<me.rerere.myagent.data.behavior.BehaviorHit> =
        behaviorStore.search(scopesOf(assistant).read, query, limit, sinceDays)

    /**
     * 混合模式的常驻部分：最近 N 条行为压成几行（空串 = 不注入）。
     * 只在记忆开关开启时由 ChatService 追加在 L1 段之后。
     */
    fun injectBehaviorsPrompt(
        assistant: Assistant,
        limit: Int = me.rerere.myagent.data.behavior.BehaviorPrompt.DEFAULT_RECENT,
    ): String {
        if (!assistant.enableMemory) return ""
        return runCatching {
            me.rerere.myagent.data.behavior.BehaviorPrompt.build(readBehaviors(assistant, limit), limit)
        }.onFailure { MemLog.w(TAG, "injectBehaviorsPrompt failed: ${it.message}") }
            .getOrDefault("")
    }

    /** 助手 -> scopeId（写入作用域，兼容旧调用方）。 */
    fun scopeIdOf(assistant: Assistant): String =
        MemoryScopeResolver.scopeIdOf(assistant)

    /** 助手 -> EpisodeWriter（挂在 ChatService 生命周期上，永远写私有/写入作用域）。 */
    fun writer(assistant: Assistant): EpisodeWriter = EpisodeWriter(store(scopeIdOf(assistant)))

    /**
     * P6 · 多作用域检索索引（带 freshnessToken 缓存）：所有 scope 的文档合并成一个
     * BM25 语料，命中带 `scope` 标签。文件未变时复用同一实例。
     * 索引构建失败的降级纪律由调用方（MemoryToolsV1）负责。
     */
    fun index(scopeIds: List<String>): MemoryIndex {
        val ids = if (scopeIds.isEmpty()) listOf(AssistantMemoryStore.GLOBAL_SCOPE_ID) else scopeIds
        val cacheKey = ids.joinToString("|")
        val token = ids.joinToString("|") { MemoryFreshness.token(memoryRoot(context).resolve(it)) }
        indexCache[cacheKey]?.let { (t, idx) ->
            if (t == token) return idx
        }
        val docs = ids.flatMap { sid -> MemoryCatalog.buildDocs(store(sid), sid) }
        val built = MemoryIndex(docs)
        indexCache[cacheKey] = token to built
        return built
    }

    fun index(scopeId: String): MemoryIndex = index(listOf(scopeId))

    /**
     * 向量重排配置。由 ChatService 在每轮组装工具前刷新，设置页改完即生效；
     * 引擎是单例，不持有 SettingsStore 的订阅。
     */
    @Volatile
    private var embeddingPath: String = ""

    @Volatile
    private var embeddingEnabled: Boolean = false

    /**
     * 重排器只有一个：编码器是共享的 [EmbeddingRuntime]，换模型时由它自己换后端，
     * 重排器不用重建（重建只会多一份 LRU 缓存，模型还是同一份）。
     */
    private val reranker: MemoryVectorReranker by lazy { MemoryVectorReranker(embeddingRuntime) }

    /** 上一次重排用的 (后端, 文件)。换模型时清掉重排器的文档向量缓存。 */
    @Volatile
    private var rerankerKey: String = ""

    /** 载入失败的节流：同一次降级不要每轮 memory_recall 都重新吞一遍原生加载开销。 */
    private var failedKey: String = ""
    private var failedAtMillis: Long = 0

    /**
     * 向量召回/同步的失败冷却。
     *
     * 与 [failedKey] 分开：那里冷却的是「重排要用的编码器」，这里冷却的是「记忆集合的读写」。
     * 记忆同步失败（表坏了、模型文件被删）不该让每次 recall 先卡一次原生载入再退回 BM25。
     */
    private var vectorFailedKey: String = ""
    private var vectorFailedAtMillis: Long = 0

    private fun vectorCoolingDown(key: String): Boolean =
        key == vectorFailedKey &&
            android.os.SystemClock.elapsedRealtime() - vectorFailedAtMillis < LOAD_RETRY_BACKOFF_MS

    private fun markVectorFailure(key: String) {
        vectorFailedKey = key
        vectorFailedAtMillis = android.os.SystemClock.elapsedRealtime()
    }

    /** 首次成功重排的日志去重键（证明编码真的跑过；每轮都打就是噪音）。 */
    @Volatile
    private var loggedKey: String = ""

    fun setEmbeddingConfig(path: String, enabled: Boolean) {
        embeddingPath = path
        embeddingEnabled = enabled
    }

    /**
     * 记忆检索接向量重排。任何一步不成立（没装模型、没启用、载入失败、模型坏了）都退回
     * 纯 BM25 —— 检索不能因为「锦上添花的模型」而变成不可用。
     *
     * [embeddingPath] 为空表示「自动」：按 [EmbeddingModelFiles.pick] 在**已安装**的文件里
     * 按目录表顺序挑一个。设置页在没手动选过时显示的就是自动，之前这里直接判空返回，
     * 于是开关亮着、模型装着、检索却永远只走 BM25。
     *
     * 后端由文件扩展名决定：`.gguf` 走 llama.cpp，`.litertlm` 走 LiteRT。两种编码器不能
     * 互相载入对方的文件，混用只会得到一次静默的载入失败。
     */
    suspend fun rerankIfEnabled(
        query: String,
        candidates: List<MemoryHit>,
        limit: Int,
    ): List<MemoryHit> {
        if (!embeddingEnabled || candidates.isEmpty()) return candidates.take(limit)
        val path = resolveEmbeddingPath() ?: return candidates.take(limit)
        val backend = EmbeddingRuntime.backendOfPath(path) ?: return candidates.take(limit)
        val display = EmbeddingRuntime.displayNameOf(path)
        val key = "${backend.name}:$path"

        if (key == failedKey && android.os.SystemClock.elapsedRealtime() - failedAtMillis < LOAD_RETRY_BACKOFF_MS) {
            return candidates.take(limit)
        }

        val active = reranker
        if (rerankerKey.isNotEmpty() && rerankerKey != key) {
            // 共享编码器换了语义空间：旧缓存里的向量必须丢掉，否则同一段文本会拿旧模型的
            // 向量去和新查询比。
            runCatching { active.clearCache() }
        }
        rerankerKey = key

        if (!active.isReady || embeddingRuntime.modelName != display) {
            val loaded = runCatching { active.ensureLoaded(path) }
            if (loaded.isFailure) {
                failedKey = key
                failedAtMillis = android.os.SystemClock.elapsedRealtime()
                MemLog.w(
                    TAG,
                    "embedding model load failed (${backend.name}): " +
                        "${loaded.exceptionOrNull()?.message}",
                )
                return candidates.take(limit)
            }
            failedKey = ""
            MemLog.d(TAG, "embedding reranker ready: $display (${backend.name})")
        }
        val outcome = runCatching { active.rerankWithStatus(query, candidates, limit) }
            .onFailure { MemLog.w(TAG, "vector rerank failed: ${it.message}") }
            .getOrNull() ?: return candidates.take(limit)

        // 两种结局各只报一次，且必须分开：`rerank` 在编码失败/空向量/单候选时也正常返回
        // BM25，只报「走进来了」会把一次完整降级说成成功 —— 这正是「装了模型没效果」最难查的形态。
        val stateKey = "$key|${outcome.vectorContributed}"
        if (loggedKey != stateKey) {
            loggedKey = stateKey
            if (outcome.vectorContributed) {
                MemLog.d(TAG, "vector rerank applied: ${candidates.size} candidates -> $limit")
            } else {
                MemLog.d(TAG, "vector rerank fell back to BM25: no usable candidate vectors")
            }
        }
        return outcome.hits
    }

    /**
     * 设置里存的是文件名或 `remote:<modelId>`；空 = 自动，从已安装的文件里挑。
     *
     * 返回的是一条「编码目标」：本地是绝对路径，远程是那条伪路径。两者都直接喂给
     * [EmbeddingRuntime.load]，调用方不再需要知道目标是不是一个真实文件。
     */
    private fun resolveEmbeddingPath(): String? {
        val name = EmbeddingModelFiles.pick(
            installedNames = EmbeddingModelFiles.installedFiles(context),
            preferred = embeddingPath,
        ) ?: return null
        if (name.startsWith(EmbeddingModelFiles.REMOTE_PREFIX)) return name
        return EmbeddingModelFiles.fileFor(context, name)?.absolutePath
    }

    /**
     * 记忆引擎 v1（P2）：enableMemory 时返回 memory_recall / memory_guide / memory_write
     * 三工具；关闭时返回空。ChatService 两处工具面构建（首次生成 + regenerate）共用。
     */
    fun toolsFor(
        assistant: Assistant,
        promoteNoteToSkill: (suspend (String, String) -> Result<String>)? = null,
    ): List<Tool> =
        if (assistant.enableMemory) {
            buildList {
                addAll(MemoryToolsV1.build(json = json, engine = this@AssistantMemoryEngine, assistant = assistant))
                // 技能笔记：写/改/回填/复核/升级。升级需要落地成技能目录，所以接缝由调用方给；
                // 没给（无 Context 的测试/纯检索路径）时笔记工具仍然可用，只有 promote 会报错。
                add(
                    SkillNoteTools.build(
                        engine = this@AssistantMemoryEngine,
                        assistant = assistant,
                        promoteToSkill = promoteNoteToSkill ?: { _, _ ->
                            Result.failure(IllegalStateException("skill promotion is not wired in this context"))
                        },
                    )
                )
            }
        } else {
            emptyList()
        }

    /**
     * 组装 L1 注入段（零注入原则：只有 L1 + 固定提示行；正文一律工具按需取）。
     * 单作用域：一段 L1；多作用域：私有 L1 与共用 L1 各一段，标题明确来源。
     * L1 不存在时用默认骨架占位（autolearn 首次整理前 GUI 与模型都有稳定结构），
     * 仅在记忆开关开启时由 ChatService 调用。
     */
    fun injectL1Prompt(assistant: Assistant): String {
        return runCatching {
            val scopes = scopesOf(assistant)
            val hint = MemoryPrompts.toolHint(hasL1 = true)
            // 注入侧预算闸门：L1 是每轮固定开销，文件被手改/旧数据撑大时按上限截断。
            val cap = assistant.memoryL1MaxChars
            if (scopes.read.size == 1) {
                val sid = scopes.read.first()
                val l1 = MemoryPrompts.capL1(
                    store(sid).readL1(sid).ifBlank { MemoryPrompts.defaultL1Skeleton() },
                    cap,
                )
                MemoryPrompts.buildMemoryV1Prompt(l1, hint)
            } else {
                val selfId = scopes.read.firstOrNull {
                    it != AssistantMemoryStore.GLOBAL_SCOPE_ID
                } ?: scopes.read.first()
                val sharedId = AssistantMemoryStore.GLOBAL_SCOPE_ID
                val selfL1 = MemoryPrompts.capL1(
                    store(selfId).readL1(selfId).ifBlank { MemoryPrompts.defaultL1Skeleton() },
                    cap,
                )
                val sharedL1 = MemoryPrompts.capL1(store(sharedId).readL1(sharedId), cap)
                MemoryPrompts.buildScopedMemoryPrompt(
                    privateL1 = selfL1,
                    sharedL1 = sharedL1,
                    hint = hint,
                )
            }
        }.onFailure { MemLog.w(TAG, "injectL1Prompt failed: ${it.message}") }
            .getOrDefault("")
    }

    /** 供记忆页/guide 用：单个 scope 的四层统计。 */
    fun statsOf(scopeId: String): AssistantMemoryStore.Stats = store(scopeId).stats(scopeId)

    /**
     * 记忆的**向量召回**（真正的稠密检索，不是重排）。
     *
     * 与 [rerankIfEnabled] 的分工：重排用 BM25 候选做排序，召回由这里独立产生候选。任何一步
     * 不成立（开关关、没装模型、表不可用、编码失败）返回空列表，由调用方退回归一化前的 BM25
     * 结果——检索不能因为「锦上添花的模型」变成不可用。
     */
    suspend fun vectorRecallIfEnabled(
        query: String,
        scopeIds: List<String>,
        layer: String?,
        k: Int,
    ): List<MemoryHit> {
        if (!embeddingEnabled) return emptyList()
        val index = vectorIndex ?: return emptyList()
        val path = resolveEmbeddingPath() ?: return emptyList()
        val key = path
        if (vectorCoolingDown(key)) return emptyList()
        return runCatching { index.search(query, scopeIds, layer, k) }
            .onFailure {
                markVectorFailure(key)
                MemLog.w(TAG, "vector recall failed: ${it.message}")
            }
            .getOrDefault(emptyList())
    }

    /**
     * 把记忆文档增量同步进向量库（每个 scope 一个集合，`memory:<scopeId>`）。
     *
     * 每轮只推进有限个文档，剩余下一轮继续——调用方不需要关心进度，只需要每轮 recall 时
     * 调一次。返回 null 表示当前没有可用的向量索引/编码器。
     */
    suspend fun syncVectorIndex(
        scopeId: String,
        docs: List<IndexDoc>,
    ): MemoryVectorIndex.SyncReport? {
        if (!embeddingEnabled) return null
        val index = vectorIndex ?: return null
        val path = resolveEmbeddingPath() ?: return null
        val key = path
        if (vectorCoolingDown(key)) return null
        val report = runCatching { index.sync(scopeId, docs) }
            .onFailure {
                markVectorFailure(key)
                MemLog.w(TAG, "vector index sync failed (${scopeId}): ${it.message}")
            }
            .getOrNull() ?: return null
        // putChunks 返回 -1（编码器不可用）不抛异常，这里同样算一次失败并进入冷却，
        // 否则每轮 recall 都会重新尝试载入模型。
        if (!report.encoderAvailable) markVectorFailure(key) else vectorFailedKey = ""
        return report
    }

    /** 自检口：向量检索此刻是否真的在起作用。
     *
     * 只读状态、不触发载入——给 memory_guide 和排查用。三件事一起回答：开关开没开、
     * 解析到哪个文件（自动模式也在这里显出结果）、编码器是否已经载入。
     */
    fun embeddingStatus(): String {
        if (!embeddingEnabled) return "off (向量索引模型开关未打开，recall 走纯 BM25)"
        val path = resolveEmbeddingPath()
            ?: return "on, but no embedding model is installed — recall 走纯 BM25"
        val backend = EmbeddingRuntime.backendOfPath(path)
        val display = EmbeddingRuntime.displayNameOf(path)
        val loaded = embeddingRuntime.ready && embeddingRuntime.modelName == display
        return "on | $display (${backend?.name}) | " +
            if (loaded) {
                "encoder loaded; memory_recall fuses vector recall (collection memory:<scope>) with BM25"
            } else {
                "encoder not loaded yet (首次 recall 时载入)"
            }
    }
}
