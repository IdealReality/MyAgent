package me.rerere.llamacpp

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The embedding loader's refusal envelope.
 *
 * Two things are pinned here, and they are the two halves of the same audit finding:
 *
 *  * the decision uses the caller's real free-RAM figure (there is no `Long.MAX_VALUE` default
 *    left to skip it with), and
 *  * the refusal happens before `native.loadModel` - measuring the model after it has been
 *    mapped would arrive after the allocation the guard exists to prevent.
 *
 * A third, separate rule is the size cap: a GGUF far larger than any embedding model is a chat
 * model, and it is refused on that ground even with 16 GB free rather than being crammed into the
 * fixed 2048-token embedding context.
 */
class LlamaCppEmbedderMemoryTest {

    private val tempFiles = mutableListOf<File>()

    @After
    fun cleanup() {
        tempFiles.forEach { it.delete() }
    }

    /** A sparse file of [bytes] - costs no real disk on NTFS/ext4, only a length. */
    private fun tempModel(bytes: Long): File {
        val file = File.createTempFile("embed-guard", ".gguf")
        RandomAccessFile(file, "rw").use { it.setLength(bytes) }
        tempFiles += file
        return file
    }

    private class RecordingNative : LlamaCppEmbedNative {
        var loadCalls = 0
        var createContextCalls = 0
        var lastNctx = -1
        val frees = mutableListOf<String>()
        private var nextHandle = 100L

        override fun loadModel(path: String): Long {
            loadCalls++
            return nextHandle++
        }

        override fun freeModel(handle: Long) {
            frees += "model:$handle"
        }

        override fun createEmbedContext(modelHandle: Long, nCtx: Int, nThreads: Int): Long {
            createContextCalls++
            lastNctx = nCtx
            return nextHandle++
        }

        override fun freeEmbedContext(handle: Long) {
            frees += "ctx:$handle"
        }

        override fun embedModelInfo(handle: Long): String =
            """{"dim":768,"pooling":"mean","has_encoder":true,"has_decoder":false,"n_ctx_train":8192}"""

        override fun embed(handle: Long, text: String): FloatArray = floatArrayOf(1f, 0f)
    }

    @Test
    fun `an oversized chat gguf is refused before native even with plenty of ram`() = runBlocking {
        val file = tempModel(LlamaMemoryGuard.MAX_EMBEDDING_FILE_BYTES + 1)
        val native = RecordingNative()
        val embedder = LlamaCppEmbedder(native)

        val error = runCatching {
            embedder.load(file.absolutePath, availableRamBytes = 16L * 1024 * 1024 * 1024)
        }.exceptionOrNull()

        assertTrue("expected a ModelTooLargeException, got $error", error is ModelTooLargeException)
        assertTrue(
            "the refusal must say why (chat model), was: ${error?.message}",
            error?.message.orEmpty().contains("embedding model"),
        )
        assertEquals("no native model may be loaded", 0, native.loadCalls)
        assertEquals("nothing may be created", 0, native.createContextCalls)
        assertTrue(native.frees.isEmpty())
        assertFalse(embedder.isLoaded)
    }

    @Test
    fun `insufficient ram is refused before native`() = runBlocking {
        val file = tempModel(32L * 1024 * 1024)
        val native = RecordingNative()
        val embedder = LlamaCppEmbedder(native)

        // 0.7 * 40 MB = 28 MB of budget against a 32 MB file.
        val error = runCatching {
            embedder.load(file.absolutePath, availableRamBytes = 40L * 1024 * 1024)
        }.exceptionOrNull()

        assertTrue("expected a ModelTooLargeException, got $error", error is ModelTooLargeException)
        assertTrue(
            "the refusal must carry the memory numbers, was: ${error?.message}",
            error?.message.orEmpty().contains("MB free"),
        )
        assertEquals(0, native.loadCalls)
    }

    @Test
    fun `the caller's figure is what the budget is computed from`() = runBlocking {
        val file = tempModel(32L * 1024 * 1024)
        val native = RecordingNative()
        val embedder = LlamaCppEmbedder(native)

        // 0.7 * 40 MB is below the file; 0.7 * 200 MB is above it. Same file, same encoder:
        // only the passed figure changes, which is what makes this a test of the plumbing.
        val refused = runCatching {
            embedder.load(file.absolutePath, availableRamBytes = 40L * 1024 * 1024)
        }.exceptionOrNull()
        assertTrue(refused is ModelTooLargeException)
        assertEquals(0, native.loadCalls)

        val info = embedder.load(file.absolutePath, availableRamBytes = 200L * 1024 * 1024)

        assertEquals(1, native.loadCalls)
        assertEquals(1, native.createContextCalls)
        assertEquals(LlamaCppEmbedder.DEFAULT_CONTEXT_TOKENS, native.lastNctx)
        assertEquals(768, info.dim)
        assertEquals("mean", info.pooling)
        assertEquals(8192, info.nCtxTrain)
        assertTrue(embedder.isLoaded)
    }

    @Test
    fun `an unreadable file is refused before native`() = runBlocking {
        val file = tempModel(0)
        val native = RecordingNative()

        val error = runCatching {
            LlamaCppEmbedder(native).load(
                file.absolutePath,
                availableRamBytes = 16L * 1024 * 1024 * 1024,
            )
        }.exceptionOrNull()

        assertTrue(error is ModelTooLargeException)
        assertEquals(0, native.loadCalls)
    }

    @Test
    fun `unload releases the context before the model`() = runBlocking {
        val file = tempModel(32L * 1024 * 1024)
        val native = RecordingNative()
        val embedder = LlamaCppEmbedder(native)
        embedder.load(file.absolutePath, availableRamBytes = 200L * 1024 * 1024)

        val vector = embedder.embed("hello")
        assertEquals(2, vector.size)

        embedder.unload()

        assertEquals(listOf("ctx:101", "model:100"), native.frees)
        assertFalse(embedder.isLoaded)
        assertNull(embedder.info)
    }

    @Test
    fun `the size cap is the documented boundary`() {
        assertFalse(LlamaMemoryGuard.isEmbeddingSized(0))
        assertTrue(LlamaMemoryGuard.isEmbeddingSized(1))
        assertTrue(LlamaMemoryGuard.isEmbeddingSized(LlamaMemoryGuard.MAX_EMBEDDING_FILE_BYTES))
        assertFalse(
            LlamaMemoryGuard.isEmbeddingSized(LlamaMemoryGuard.MAX_EMBEDDING_FILE_BYTES + 1),
        )
    }

    @Test
    fun `the pure refusal follows the free ram figure`() {
        // 32 MB file: 0.7 * 200 MB fits it, 0.7 * 40 MB does not.
        assertNull(LlamaMemoryGuard.embeddingRefusal("m.gguf", 32_000_000, 200_000_000))
        assertNotNull(LlamaMemoryGuard.embeddingRefusal("m.gguf", 32_000_000, 40_000_000))
        assertNotNull(
            LlamaMemoryGuard.embeddingRefusal(
                "chat.gguf",
                LlamaMemoryGuard.MAX_EMBEDDING_FILE_BYTES + 1,
                16_000_000_000,
            ),
        )
    }
}
