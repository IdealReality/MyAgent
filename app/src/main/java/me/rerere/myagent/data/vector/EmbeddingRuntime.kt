package me.rerere.myagent.data.vector

import android.content.Context
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.provider.ProviderSetting
import me.rerere.llamacpp.LlamaCppEmbedder
import me.rerere.llamacpp.LlamaMemoryGuard
import me.rerere.locallm.litert.LitertEmbeddingCatalog
import me.rerere.locallm.litert.LitertEmbeddingEncoder
import me.rerere.myagent.data.datastore.SettingsStore

/**
 * 「把一段文字压成向量」的接口。两个后端（llama.cpp 的 GGUF、LiteRT 的 `.litertlm`）都实现它，
 * 上层（记忆重排、向量库）只认这个形状。
 *
 * `isQuery` 必须区分查询侧与文档侧：EmbeddingGemma 是非对称训练的，两侧前缀不同；llama.cpp 的
 * GGUF 忽略这个参数。漏掉它不会报错，只会让排序悄悄变差，所以它在这里是必须实现的参数，
 * 不是一个可选提示。
 *
 * 返回的向量已 L2 归一化（[VectorCodec.normalize]），调用方可以直接点积。
 */
interface VectorEncoder {
    val ready: Boolean

    suspend fun load(path: String)

    suspend fun encode(text: String, isQuery: Boolean): FloatArray

    suspend fun unload()
}

/** llama.cpp 后端：一个 [LlamaCppEmbedder]，按需载入。 */
class LlamaCppVectorEncoder(
    private val embedder: LlamaCppEmbedder = LlamaCppEmbedder(),
    /**
     * 载入那一刻的真实可用内存，按需读取而不是构造时快照：编码器与进程同寿，构造时的数字到
     * 真正载入时早已过期。默认值给没有 Context 的调用方（JVM 单测、早于依赖图构造的重排器）
     * 读内核的 `MemAvailable`；App 依赖图会传入 ActivityManager 的 `availMem`，与
     * [me.rerere.locallm.MemoryGuard] 判断聊天模型时用的是同一个口径。
     */
    private val availableRamBytes: () -> Long = { LlamaMemoryGuard.processAvailableRamBytes() },
) : VectorEncoder {

    override val ready: Boolean get() = embedder.isLoaded

    /** 载入后模型自报的维度；未载入为 null。 */
    val dim: Int? get() = embedder.info?.dim

    override suspend fun load(path: String) {
        embedder.load(path, availableRamBytes = availableRamBytes())
    }

    override suspend fun encode(text: String, isQuery: Boolean): FloatArray =
        embedder.embedNormalized(text)

    override suspend fun unload() {
        embedder.unload()
    }
}

/**
 * LiteRT 后端。输入签名从目录表取：引擎会拒绝超过载入签名的文本，条目声明的 signature
 * 是那个文件实际带的长度。
 */
class LitertVectorEncoder(
    private val encoder: LitertEmbeddingEncoder = LitertEmbeddingEncoder(),
) : VectorEncoder {

    override val ready: Boolean get() = encoder.isReady

    override suspend fun load(path: String) {
        encoder.load(path, LitertEmbeddingCatalog.entryFor(path)?.signature)
    }

    override suspend fun encode(text: String, isQuery: Boolean): FloatArray =
        if (isQuery) encoder.encodeQuery(text) else encoder.encodeDocument(text)

    override suspend fun unload() = encoder.unload()
}

/** 一次编码的结果，连同它属于哪个语义空间（模型 + 维度）——检索要靠这两者判断可比性。 */
data class EmbeddingOutput(
    val vector: FloatArray,
    val dim: Int,
    val model: String,
    val backend: EmbeddingBackend,
)

/**
 * 进程内唯一的嵌入模型持有者。
 *
 * 为什么必须是单例：一个 GGUF 载入后是几百 MB 原生内存，而「记忆重排」和「向量库」都要编码。
 * 各自 `load` 一次就是一个机型上两份模型常驻，用户看到的是莫名其妙的 OOM / 被杀后台。
 *
 * 三种失败都要能解释，且都不能变成异常炸穿调用方：
 *  - 没有安装模型（[resolveModel] 为 null）
 *  - 设置里选的文件被删了（[EmbeddingModelFiles.pick] 自动回退到别的已装文件）
 *  - 载入失败（同一个文件在 [LOAD_RETRY_BACKOFF_MS] 内不重复尝试；一次失败的原生载入很贵的）
 *
 * 还有一种不是失败、但必须拒绝的情况：选中的 GGUF 是聊天模型（远大于任何嵌入模型）。自动挑选
 * 会跳过它们；手动选中的照旧解析到那个文件，由 [LlamaMemoryGuard] 在载入前给出可读的拒绝原因，
 * 不会把它塞进 2048 token 的嵌入上下文。
 */
class EmbeddingRuntime(
    private val context: Context,
    /**
     * 远程 embedding 的 provider 配置从这里取（按 modelId 反查 baseUrl / apiKey）。
     * null 表示只支持本地文件：单测和纯 JVM 场景不构造 SettingsStore。
     */
    private val settingsStore: SettingsStore? = null,
) : VectorEncoder {

    private val mutex = Mutex()

    @Volatile
    private var delegate: VectorEncoder? = null

    @Volatile
    private var loadedPath: String = ""

    @Volatile
    private var loadedBackend: EmbeddingBackend? = null

    @Volatile
    private var failedPath: String = ""

    @Volatile
    private var failedAtMillis: Long = 0L

    override val ready: Boolean get() = delegate?.ready == true

    /** 当前已载入模型的维度；未载入为 null。 */
    val dim: Int?
        get() = when (val active = delegate) {
            is LlamaCppVectorEncoder -> active.dim
            // LiteRT 没有模型自报维度接口；用第一次 encode 的向量长度（见 [encode]）。
            else -> lastDim
        }

    @Volatile
    private var lastDim: Int? = null

    /** 已载入模型的名字（本地文件名或远程 modelId）；未载入为 "". */
    val modelName: String get() = if (ready) displayNameOf(loadedPath) else ""

    val backend: EmbeddingBackend? get() = if (ready) loadedBackend else null

    /**
     * 设置里指向的模型文件；空值表示「自动」，在已安装文件里按目录表顺序挑一个。
     * 解析不到任何已安装文件时返回 null。
     *
     * 自动挑选只在「能当嵌入模型用」的文件里挑：同一个 `local-models/llamacpp/` 目录也放聊天
     * 模型，一个 4GB 的对话 GGUF 永远不该被自动选中塞进 2048 token 的嵌入上下文
     * （[LlamaMemoryGuard.MAX_EMBEDDING_FILE_BYTES]）。手动指定的文件不在这里替换——用户确实
     * 指了它，载入时由 [LlamaMemoryGuard] 给出可读的拒绝原因，而不是悄悄换成另一个语义空间。
     */
    fun resolveModel(preferred: String): String? {
        if (preferred.startsWith(EmbeddingModelFiles.REMOTE_PREFIX)) {
            val modelId = preferred.removePrefix(EmbeddingModelFiles.REMOTE_PREFIX)
            if (modelId.isBlank()) return null
            return if (remoteSpecFor(modelId) != null) preferred else null
        }
        val installed = EmbeddingModelFiles.installedFiles(context)
        // 明确选中的文件照旧生效，即使它不满足下面的自动挑选规则：用户确实指了它，载入时由
        // LlamaMemoryGuard 给出可读的拒绝原因（太大 / 内存不够），而不是悄悄换成另一个语义空间。
        if (preferred.isNotBlank() && preferred in installed) {
            return EmbeddingModelFiles.fileFor(context, preferred)?.absolutePath
        }
        val chatModelFiles = chatModelFileNames()
        val name = EmbeddingModelFiles.pick(
            installedNames = installed.filter { isSelectableForAutomaticPick(it, chatModelFiles) },
            preferred = "",
        ) ?: return null
        return EmbeddingModelFiles.fileFor(context, name)?.absolutePath
    }

    /**
     * 自动挑选的候选规则：LiteRT 文件保持原样（它们的目录表就是全部候选），GGUF 必须同时
     * 满足两点——小到可能是一个嵌入模型，且没有注册成聊天模型。
     *
     * 第二点不是冗余：内置聊天目录里最小的 Qwen3 0.6B 只有 639MB，单看大小会通过上限，但它
     * 是对话模型，被自动选成嵌入模型同样是错的。聊天模型在设置里的登记就是唯一的身份信息，
     * 直接用它判断。磁盘上查不到的文件也排除——`pick` 只会从刚列出的名字里挑。
     */
    private fun isSelectableForAutomaticPick(
        fileName: String,
        chatModelFiles: Set<String>,
    ): Boolean = isSelectableEmbeddingFile(
        fileName = fileName,
        fileBytes = EmbeddingModelFiles.fileFor(context, fileName)?.length() ?: -1L,
        chatModelFiles = chatModelFiles,
    )

    /** 已注册为 llama.cpp 聊天模型的文件名（`modelId` 就是文件名，见设置页的登记逻辑）。 */
    private fun chatModelFileNames(): Set<String> =
        settingsStore?.settingsFlow?.value?.providers
            ?.filterIsInstance<ProviderSetting.LlamaCppLocal>()
            ?.flatMap { provider -> provider.models.map { it.modelId } }
            ?.toSet()
            .orEmpty()

    /**
     * 远程模型要从 provider 列表里找到能承载它的那一条。
     *
     * 只认 [ProviderSetting.OpenAI]：那是唯一一个 baseUrl 就是「一个 OpenAI 兼容端点」的形状，
     * 其余 provider（Google / Claude / Gemini）的地址语义不同，硬塞进去只会得到一个看不懂的 4xx。
     */
    private fun remoteSpecFor(modelId: String): RemoteSpec? {
        val providers = settingsStore?.settingsFlow?.value?.providers ?: return null
        for (provider in providers) {
            if (provider.models.none { it.modelId == modelId }) continue
            val openai = provider as? ProviderSetting.OpenAI ?: continue
            // baseUrl 在这台机器上是多行的（家里 / Tailscale / 公网）。全部收进来，
            // 编码时按顺序试：只取第一行的话，人不在那个网里就是一次静默失败。
            val urls = openai.baseUrl.lines()
                .map { it.trim().trimEnd('/') }
                .filter { it.isNotBlank() }
                .distinct()
            if (urls.isEmpty()) continue
            return RemoteSpec(urls, openai.apiKey)
        }
        return null
    }

    private data class RemoteSpec(val baseUrls: List<String>, val apiKey: String)

    override suspend fun load(path: String) {
        mutex.withLock {
            if (ready && loadedPath == path) return
            if (path == failedPath &&
                android.os.SystemClock.elapsedRealtime() - failedAtMillis < LOAD_RETRY_BACKOFF_MS
            ) {
                error("embedding model load recently failed: ${File(path).name}")
            }
            val remoteModelId = path.takeIf { it.startsWith(EmbeddingModelFiles.REMOTE_PREFIX) }
                ?.removePrefix(EmbeddingModelFiles.REMOTE_PREFIX)
            val backend: EmbeddingBackend
            val candidate: VectorEncoder
            if (remoteModelId != null) {
                val spec = remoteSpecFor(remoteModelId)
                    ?: error("no OpenAI-compatible provider hosts embedding model $remoteModelId")
                backend = EmbeddingBackend.REMOTE
                candidate = RemoteVectorEncoder(spec.baseUrls, spec.apiKey, remoteModelId)
            } else {
                backend = EmbeddingModelFiles.backendOf(File(path).name)
                    ?: error("not an embedding model file: ${File(path).name}")
                candidate = when (backend) {
                    // 真实可用内存从 ActivityManager 读，与 MemoryGuard 判断聊天模型同源；
                    // 每次载入都重新读，而不是构造 encoder 时取一次快照。
                    EmbeddingBackend.LLAMA_CPP -> LlamaCppVectorEncoder(
                        availableRamBytes = { LlamaMemoryGuard.availableRamBytes(context) },
                    )
                    EmbeddingBackend.LITERT -> LitertVectorEncoder()
                    EmbeddingBackend.REMOTE -> error("remote target lost its model id")
                }
            }
            try {
                candidate.load(path)
            } catch (t: Throwable) {
                failedPath = path
                failedAtMillis = android.os.SystemClock.elapsedRealtime()
                runCatching { delegate?.unload() }
                delegate = null
                loadedPath = ""
                loadedBackend = null
                throw t
            }
            // 只有新后端载入成功后才放掉旧的，避免一次失败的切换把可用的模型也丢掉。
            runCatching { delegate?.unload() }
            delegate = candidate
            loadedPath = path
            loadedBackend = backend
            lastDim = (candidate as? LlamaCppVectorEncoder)?.dim
            failedPath = ""
        }
    }

    /**
     * 编码也持 [mutex]：后端自己会串行化同一实例的调用，但换模型时 [load] 会卸载旧 delegate；
     * 不持锁的编码可能正好拿着一个正在被卸载的实例，得到一个「no model loaded」异常（对调用方
     * 表现为一次莫名其妙的降级）。锁顺序固定为 runtime → backend，与 [load]/[unload] 一致。
     */
    override suspend fun encode(text: String, isQuery: Boolean): FloatArray = mutex.withLock {
        val active = delegate ?: error("no embedding model is loaded")
        val vector = active.encode(text, isQuery)
        lastDim = vector.size
        VectorCodec.normalize(vector)
    }

    override suspend fun unload() {
        mutex.withLock {
            delegate?.unload()
            delegate = null
            loadedPath = ""
            loadedBackend = null
            lastDim = null
        }
    }

    /**
     * 解析 → 载入 → 编码，一步到位。任何一步不成立都返回 null，由调用方降级。
     *
     * 超过 [MAX_EMBED_CHARS] 的文本截断：嵌入模型自己的上下文本来就吃不下整本书，截断是
     * 明确的取舍（用户能看到的长度上限），不是静默丢数据。
     */
    suspend fun embedText(
        preferredModel: String,
        text: String,
        isQuery: Boolean,
    ): EmbeddingOutput? {
        val path = resolveModel(preferredModel) ?: return null
        if (!ready || loadedPath != path) {
            val loaded = runCatching { load(path) }
            if (loaded.isFailure) return null
        }
        val vector = runCatching {
            encode(text.take(MAX_EMBED_CHARS), isQuery)
        }.getOrNull() ?: return null
        return EmbeddingOutput(
            vector = vector,
            dim = vector.size,
            model = displayNameOf(path),
            backend = backendOfPath(path) ?: EmbeddingBackend.LLAMA_CPP,
        )
    }

    /** 只读状态，不触发载入。给 memory_guide / 设置页 / vector 工具报错时解释现状。 */
    fun status(preferredModel: String): String {
        val path = resolveModel(preferredModel)
            ?: return "no embedding model is installed (安装一个向量模型后才能编码)"
        val backend = backendOfPath(path)
        val state = when {
            ready && loadedPath == path ->
                "loaded, ${dim?.let { "$dim dims" } ?: "dimension unknown"}"

            isUnusableEmbeddingFile(path) ->
                "not usable as an embedding model: the file is missing, empty, or larger " +
                    "than ${LlamaMemoryGuard.MAX_EMBEDDING_FILE_BYTES / 1_000_000}MB (probably " +
                    "a chat model). Pick an embedding model."

            path == failedPath -> "load failed recently (${displayNameOf(failedPath)})"
            else -> "not loaded yet"
        }
        return "${displayNameOf(path)} (${backend?.name ?: "unknown backend"}) - $state"
    }

    /** 明确选中的聊天 GGUF 不会被自动替换，但状态必须说清它为什么不能用。 */
    private fun isUnusableEmbeddingFile(path: String): Boolean =
        backendOfPath(path) == EmbeddingBackend.LLAMA_CPP &&
            !LlamaMemoryGuard.isEmbeddingSized(File(path).length())

    companion object {
        /** 一次编码的输入上限（字符）。与记忆重排的截断口径一致。 */
        const val MAX_EMBED_CHARS: Int = 8000

        /** 本地路径取文件名，远程标识取 modelId——两处调用方都只要一个好读的名字。 */
        fun displayNameOf(path: String): String =
            if (path.startsWith(EmbeddingModelFiles.REMOTE_PREFIX)) {
                path.removePrefix(EmbeddingModelFiles.REMOTE_PREFIX)
            } else {
                File(path).name
            }

        /** 后端类型；远程标识没有文件扩展名，不能走 [EmbeddingModelFiles.backendOf]。 */
        fun backendOfPath(path: String): EmbeddingBackend? =
            if (path.startsWith(EmbeddingModelFiles.REMOTE_PREFIX)) {
                EmbeddingBackend.REMOTE
            } else {
                EmbeddingModelFiles.backendOf(File(path).name)
            }

        /**
         * 自动挑选的纯规则，测试与生产共用一个答案。
         *
         * LiteRT 文件总是候选：大小上限只针对 GGUF，而 `.litertlm` 目录本来就只装嵌入模型。
         * GGUF 必须同时满足「没有注册成聊天模型」与「小到可能是嵌入模型」——内置聊天目录里
         * 最小的 Qwen3 0.6B 只有 639MB，单看大小会通过 1 GiB 上限，但它同样不该被自动选为
         * 嵌入模型。磁盘上查不到（[fileBytes] 为负）的文件也排除。
         */
        internal fun isSelectableEmbeddingFile(
            fileName: String,
            fileBytes: Long,
            chatModelFiles: Set<String>,
        ): Boolean = when {
            EmbeddingModelFiles.backendOf(fileName) != EmbeddingBackend.LLAMA_CPP -> true
            fileName in chatModelFiles -> false
            else -> LlamaMemoryGuard.isEmbeddingSized(fileBytes)
        }

        /** 载入失败后的冷却。一次失败的 GGUF 载入会读几百 MB，重试要有节制。 */
        private const val LOAD_RETRY_BACKOFF_MS: Long = 30_000
    }
}
