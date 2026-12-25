package me.rerere.myagent.data.vector

import android.content.Context
import java.io.File
import me.rerere.llamacpp.LlamaCppEmbeddingCatalog
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.ModelInstall
import me.rerere.locallm.litert.LitertEmbeddingCatalog

/**
 * Where the embedding model files are - one answer, shared by both sides of the same coin.
 *
 * The download path writes through [ModelInstall.targetFile], the SAF import writes through it
 * too, and the embedding lookup reads, so all three have to agree on a directory. They are kept
 * in one place here rather than spelled out at each call site, because they did not agree once:
 * the lookup listed `local-models/` while everything else wrote to `local-models/llamacpp/`, so
 * an installed model was invisible and semantic search stayed silent no matter what the user did.
 *
 * ## Two directories now, not one
 *
 * The embedding backend used to be llama.cpp alone, so one directory was enough. It is now either
 * runtime, and the installed file is what decides which one runs:
 *
 *  * `local-models/litert/`  - `.litertlm`, run by LiteRT-LM ([LitertEmbeddingCatalog])
 *  * `local-models/llamacpp/` - `.gguf`, run by llama.cpp ([LlamaCppEmbeddingCatalog])
 *
 * Both are looked in, and the lookup is by name across both, because [pick] reasons about names
 * and the identity stored on every index row is a name. The *order* the directories are searched
 * does not matter as long as the file names are distinct - and they are, since no file can be
 * both a GGUF and a `.litertlm`.
 */
object EmbeddingModelFiles {

    /**
     * 伪装成文件名的远程模型标识：`remote:<modelId>`。
     *
     * 选它而不是新增一个设置字段，是因为「用哪个 embedding 模型」已经有唯一的存储位置
     * （`embeddingModelFile`），再加一个字段就有两个真相，同步迟早出错。远程端点本身
     * 从 provider 配置里按 modelId 反查，所以这个前缀只需要带模型名。
     */
    const val REMOTE_PREFIX = "remote:"

    /** `local-models/litert/` - where `.litertlm` embedding models live. */
    fun litertDir(baseDir: File): File = dir(baseDir, LocalRuntime.LiteRT)

    fun litertDir(context: Context): File = litertDir(ModelInstall.localModelsDir(context))

    /** The llama.cpp directory - kept for the download path, which writes GGUFs there. */
    fun dir(baseDir: File): File = dir(baseDir, LocalRuntime.LlamaCpp)

    /** The same directory, for the app's real base directory. */
    fun dir(context: Context): File = dir(ModelInstall.localModelsDir(context))

    fun dir(baseDir: File, runtime: LocalRuntime): File = ModelInstall.runtimeDir(baseDir, runtime)

    /** Every directory an embedding model may be installed in, for a given base (`local-models/`). */
    fun dirs(baseDir: File): List<File> =
        listOf(LocalRuntime.LiteRT, LocalRuntime.LlamaCpp).map { dir(baseDir, it) }

    fun dirs(context: Context): List<File> = dirs(ModelInstall.localModelsDir(context))

    /** The embedding-capable files present in every directory, by name, sorted. */
    fun installedFiles(baseDir: File, chatModelFiles: Set<String> = emptySet()): List<String> =
        dirs(baseDir).flatMap { dir -> installedFilesIn(dir).map { name -> dir to name } }
            .filter { (dir, name) ->
                EmbeddingRuntime.isSelectableEmbeddingFile(
                    name,
                    File(dir, name).length(),
                    chatModelFiles,
                )
            }
            .map { (_, name) -> name }
            .sorted()

    fun installedFiles(context: Context): List<String> = installedFiles(ModelInstall.localModelsDir(context))

    /**
     * Which runtime can load [fileName], or null when it is not an embedding file at all.
     *
     * The extension is the whole answer: a file cannot be both a GGUF and a `.litertlm`, and each
     * runtime's loader rejects the other's bytes.
     */
    fun backendOf(fileName: String): EmbeddingBackend? = when {
        fileName.startsWith(REMOTE_PREFIX) -> EmbeddingBackend.REMOTE
        fileName.endsWith(".gguf", ignoreCase = true) -> EmbeddingBackend.LLAMA_CPP
        fileName.endsWith(".litertlm", ignoreCase = true) -> EmbeddingBackend.LITERT
        else -> null
    }

    /**
     * The file a search should use, out of what is actually installed.
     *
     * [preferred] wins when it is installed; otherwise the curated order decides - llama.cpp
     * before LiteRT, because that is the order the picker offers them in and a phone with both
     * rungs installed should behave the same whether or not one of them was ever selected by
     * hand. A configured name whose file was deleted therefore falls back instead of leaving
     * semantic search permanently off.
     *
     * Pure (names in, name out) so the rule is testable without Android.
     */
    fun pick(installedNames: List<String>, preferred: String): String? {
        // 远程模型不在任何目录里，但它是一个明确的选择，不能被「已安装」这条规则筛掉。
        if (preferred.startsWith(REMOTE_PREFIX)) return preferred
        if (preferred.isNotBlank() && preferred in installedNames) return preferred
        val present = installedNames.toSet()
        LlamaCppEmbeddingCatalog.PICKER_ORDER
            .firstOrNull { it.file in present }?.let { return it.file }
        LitertEmbeddingCatalog.curatedOrder
            .firstOrNull { it in present }?.let { return it }
        return installedNames.firstOrNull { backendOf(it) != null }
    }

    /** The installed file [fileName] names, or null when it is not installed anywhere. */
    fun fileFor(baseDir: File, fileName: String): File? =
        dirs(baseDir).asSequence().map { File(it, fileName) }.firstOrNull { it.isFile }

    fun fileFor(context: Context, fileName: String): File? =
        fileFor(ModelInstall.localModelsDir(context), fileName)

    private fun installedFilesIn(dir: File): List<String> =
        dir.listFiles { file -> file.isFile && isEmbeddingFile(file.name) }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()

    /** The two extensions an embedding model can have; anything else in these directories is not one. */
    private fun isEmbeddingFile(name: String): Boolean =
        name.endsWith(".gguf", ignoreCase = true) || name.endsWith(".litertlm", ignoreCase = true)
}

/** The runtime that loads one embedding file. One enum so callers never match on a suffix. */
enum class EmbeddingBackend {
    /** `.gguf`, run by llama.cpp ([LlamaCppEmbeddingCatalog]). */
    LLAMA_CPP,

    /** `.litertlm`, run by LiteRT-LM ([LitertEmbeddingCatalog]). */
    LITERT,

    /** `remote:<modelId>`, encoded by an OpenAI-compatible HTTP endpoint. */
    REMOTE,
}
