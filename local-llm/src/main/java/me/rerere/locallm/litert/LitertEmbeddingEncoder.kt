package me.rerere.locallm.litert

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.EmbeddingOptions
import com.google.ai.edge.litertlm.InputData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One loaded `.litertlm` embedding model, exposed as plain encode calls.
 *
 * This is the LiteRT half of the same job [me.rerere.llamacpp.LlamaCppEmbedder] does for a GGUF:
 * load a file, turn one string into one vector, release it. It lives here rather than next to the
 * caller because the `com.google.ai.edge.litertlm` dependency is an `implementation` of this
 * module and is not on the app's compile classpath.
 *
 * Two things the GGUF path does not have to care about:
 *
 *  * **Instruction prefixes.** EmbeddingGemma is trained asymmetrically: a search query and the
 *    document it should match are encoded with different prefixes, and dropping them still
 *    returns well-formed vectors - just from the untrained side of the pair, which shows up as a
 *    worse ranking and never as an error. [encodeQuery] / [encodeDocument] keep the two apart.
 *  * **The engine is not thread-safe and every call is blocking native work**, so calls are
 *    serialised and pushed off the caller's dispatcher.
 *
 * GPU is deliberately not offered: on SM8750 the GPU delegate returns NaN for real CJK text
 * (2026-10-18, see [LitertEmbeddingCatalog]), and a NaN vector silently poisons every cosine it
 * touches. CPU is the only backend this class will use.
 */
class LitertEmbeddingEncoder {

    private val mutex = Mutex()

    @Volatile
    private var engine: EmbeddingEngine? = null

    @Volatile
    private var loadedPath: String = ""

    val isReady: Boolean get() = engine != null

    /**
     * Load [path], replacing whatever was loaded. [maxInputLength] is the model's input signature
     * in tokens; null lets the SDK use the file's own default.
     */
    suspend fun load(path: String, maxInputLength: Int? = null) {
        mutex.withLock {
            if (engine != null && loadedPath == path) return
            closeLocked()
            // 模态执行器：条目声明了 vision/audio 就显式给 CPU。
            //
            // 不靠「纯文本用不到视觉编码器，所以不用配」这个假设：生成路径
            // （LiteRtRuntime.tryLoadWithBackend）对多模态文件是显式指定 vision/audio backend
            // 的，而 EmbeddingEngine 把它们以字符串传给 native（null → ""），无从保证 native 在
            // 文件自带视觉编码器时会给空配置兜底。给 CPU 而不是 GPU，理由同本类头部：
            // 0.17.x 的 GPU delegate 在真实中文文本上返回过 NaN。
            val entry = LitertEmbeddingCatalog.entryFor(path)
            val built = withContext(Dispatchers.IO) {
                val config = EmbeddingEngineConfig(
                    modelPath = path,
                    backend = Backend.CPU(),
                    visionBackend = if (entry?.vision == true) Backend.CPU() else null,
                    audioBackend = if (entry?.audio == true) Backend.CPU() else null,
                    maxInputLength = maxInputLength,
                )
                // initialize() 失败时引擎已经握着一份原生状态，必须显式关掉再抛，否则每次
                // 换模型/重试都会留下一个几百 MB 的句柄。
                EmbeddingEngine(config).let { candidate ->
                    try {
                        candidate.initialize()
                    } catch (t: Throwable) {
                        runCatching { candidate.close() }
                        throw t
                    }
                    candidate
                }
            }
            engine = built
            loadedPath = path
        }
    }

    /** A search query, with the query-side instruction prefix. L2-normalised. */
    suspend fun encodeQuery(text: String): FloatArray {
        val prefix = LitertEmbeddingCatalog.entryFor(loadedPath)?.queryPrefix.orEmpty()
        return encode(prefix + text)
    }

    /** A stored document, with the document-side prefix. L2-normalised. */
    suspend fun encodeDocument(text: String): FloatArray {
        val prefix = LitertEmbeddingCatalog.entryFor(loadedPath)?.documentPrefix.orEmpty()
        return encode(prefix + text)
    }

    private suspend fun encode(text: String): FloatArray = mutex.withLock {
        val active = engine ?: error("no embedding model is loaded")
        val raw = withContext(Dispatchers.IO) {
            active.computeEmbedding(
                listOf(InputData.Text(text)),
                EmbeddingOptions(normalize = true),
            ).embedding
        }
        l2Normalize(raw)
    }

    suspend fun unload() {
        mutex.withLock { closeLocked() }
    }

    private fun closeLocked() {
        engine?.let { runCatching { it.close() } }
        engine = null
        loadedPath = ""
    }

    private fun l2Normalize(vector: FloatArray): FloatArray {
        var sum = 0.0
        for (v in vector) sum += v.toDouble() * v
        if (sum <= 0.0) return vector
        val inv = (1.0 / kotlin.math.sqrt(sum)).toFloat()
        for (i in vector.indices) vector[i] *= inv
        return vector
    }
}
