package me.rerere.myagent.data.vector

import me.rerere.llamacpp.LlamaCppEmbeddingCatalog
import me.rerere.locallm.litert.LitertEmbeddingCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「用哪个已安装的向量模型」的判定表。
 *
 * 这几个用例挡的是本次修掉的实际故障：设置里没手动选文件时（自动）语义检索从来不会被
 * 启用，以及 `.litertlm` 被当成 GGUF 交给 llama.cpp 载入。规则是纯函数，可以在 JVM 上
 * 直接钉住，不必上设备。
 */
class EmbeddingModelFilesPickTest {

    private val curatedGguf: String = LlamaCppEmbeddingCatalog.PICKER_ORDER.first().file
    private val curatedLitert: String = LitertEmbeddingCatalog.curatedOrder.first()

    @Test
    fun `an explicitly selected file wins when it is installed`() {
        val installed = listOf("b.gguf", curatedGguf)

        assertEquals("b.gguf", EmbeddingModelFiles.pick(installed, preferred = "b.gguf"))
    }

    @Test
    fun `automatic picks the curated gguf before the curated litert file`() {
        val installed = listOf(curatedLitert, curatedGguf)

        assertEquals(curatedGguf, EmbeddingModelFiles.pick(installed, preferred = ""))
    }

    @Test
    fun `a selected file that is no longer installed falls back instead of disabling search`() {
        val installed = listOf(curatedGguf)

        assertEquals(curatedGguf, EmbeddingModelFiles.pick(installed, preferred = "deleted.gguf"))
    }

    @Test
    fun `a non-curated installed file is still usable`() {
        val installed = listOf("my-own-embed.gguf")

        assertEquals("my-own-embed.gguf", EmbeddingModelFiles.pick(installed, preferred = ""))
    }

    @Test
    fun `nothing installed means no file`() {
        assertNull(EmbeddingModelFiles.pick(emptyList(), preferred = ""))
    }

    @Test
    fun `the extension decides the runtime`() {
        assertEquals(EmbeddingBackend.LLAMA_CPP, EmbeddingModelFiles.backendOf("a.GGUF"))
        assertEquals(EmbeddingBackend.LITERT, EmbeddingModelFiles.backendOf("a.litertlm"))
        assertNull(EmbeddingModelFiles.backendOf("a.bin"))
    }
}
