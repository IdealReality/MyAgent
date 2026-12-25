package me.rerere.llamacpp

import android.app.ActivityManager
import android.content.Context
import java.io.File
import me.rerere.locallm.MemoryGuard

/**
 * The one place a GGUF is measured before it is handed to the native engine.
 *
 * The embedding loader used to ask the native side for `weights_bytes` first, which means the
 * model had already been mmapped into the process by the time the memory budget was consulted:
 * the refusal arrived after the allocation it exists to prevent ("pass `Long.MAX_VALUE` to skip
 * the check" was the other half of the same hole). The file's own length is the figure that
 * matters for that decision and it is readable without touching native code, so every check here
 * runs before `native.loadModel`.
 *
 * The size ceiling is not a memory question. A GGUF far larger than any embedding model is a
 * chat model, and loading one into the fixed 2048-token embedding context is both useless (its
 * vectors were never trained for retrieval) and expensive. The automatic picker and the loader
 * share this rule, so a stale or hand-edited setting cannot force one through.
 */
object LlamaMemoryGuard {

    /**
     * Largest GGUF the embedding runtime will load.
     *
     * The catalog's largest entry is 639_150_592 bytes (Qwen3-Embedding 0.6B Q8), so 1 GiB
     * leaves room for a bigger hand-installed embedding model while refusing every chat GGUF
     * above that line outright. The curated chat catalog also has a 639 MB member (Qwen3 0.6B),
     * which is why size alone is not the whole selection rule: a file the app registered as a
     * chat model is excluded by identity as well (see `EmbeddingRuntime`'s automatic pick).
     */
    const val MAX_EMBEDDING_FILE_BYTES: Long = 1_073_741_824L

    /**
     * `ActivityManager.MemoryInfo.availMem` - the same figure [MemoryGuard.canLoad] reads, so the
     * embedding refusal and the chat/planner refusal agree on what "available" means.
     */
    fun availableRamBytes(context: Context): Long {
        val info = ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getMemoryInfo(info)
        return info.availMem
    }

    /**
     * Available RAM for callers with no `Context` (a JVM test, or an encoder constructed before
     * the app graph exists). Reads the kernel's `MemAvailable`, which is the source
     * `ActivityManager.availMem` is derived from; 0 when even that is unreadable, and 0 is
     * treated by [embeddingRefusal] as "nothing is known to be available" rather than as
     * unlimited.
     */
    fun processAvailableRamBytes(): Long = runCatching {
        val kibibytes = File("/proc/meminfo").useLines { lines ->
            lines.firstNotNullOfOrNull { line ->
                val prefix = "MemAvailable:"
                if (!line.startsWith(prefix)) {
                    null
                } else {
                    line.removePrefix(prefix).trim().substringBefore(' ').toLongOrNull()
                }
            }
        }
        kibibytes?.times(1024L)
    }.getOrNull() ?: 0L

    /** Whether a GGUF of [fileBytes] is small enough to be an embedding model at all. */
    fun isEmbeddingSized(fileBytes: Long): Boolean =
        fileBytes > 0 && fileBytes <= MAX_EMBEDDING_FILE_BYTES

    /**
     * Why [fileName] must not be loaded as an embedding model, or null when it may.
     *
     * Pure given the file's length and the free-RAM figure, so both refusal arms are
     * unit-testable without Android or native code, and the order is deliberate: "this is not an
     * embedding model" is the more actionable answer for a chat GGUF, and the one a user who
     * pointed the setting at their 4 GB conversation model needs to see.
     */
    fun embeddingRefusal(
        fileName: String,
        fileBytes: Long,
        availableRamBytes: Long,
    ): String? {
        if (fileBytes <= 0) {
            return "This model's file size could not be read, so it cannot be safely loaded."
        }
        if (fileBytes > MAX_EMBEDDING_FILE_BYTES) {
            return "$fileName is ${fileBytes / 1_000_000}MB, far too large to be an embedding " +
                "model (limit ${MAX_EMBEDDING_FILE_BYTES / 1_000_000}MB). It is probably a chat " +
                "model; pick an embedding model in Settings -> Vector index."
        }
        return when (val decision = MemoryGuard.decide(fileBytes, availableRamBytes)) {
            is MemoryGuard.Decision.TooLarge ->
                "This model needs about ${decision.requiredFreeBytes / 1_000_000}MB free " +
                    "but only ${decision.availMemBytes / 1_000_000}MB is available. " +
                    "Close other apps or pick a smaller model."

            MemoryGuard.Decision.Ok -> null
        }
    }

    /**
     * [embeddingRefusal] for a path, throwing the loader's usual [ModelTooLargeException].
     *
     * Callers invoke this before `native.loadModel`: measuring the loaded model would mean the
     * mapping the guard exists to prevent has already happened.
     */
    fun requireEmbeddingLoad(path: String, availableRamBytes: Long) {
        val file = File(path)
        embeddingRefusal(file.name, file.length(), availableRamBytes)?.let {
            throw ModelTooLargeException(it)
        }
    }
}
