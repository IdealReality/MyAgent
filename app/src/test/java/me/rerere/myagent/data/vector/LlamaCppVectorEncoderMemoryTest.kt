package me.rerere.myagent.data.vector

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import me.rerere.llamacpp.LlamaCppEmbedder
import me.rerere.llamacpp.LlamaCppEmbedNative
import me.rerere.llamacpp.ModelTooLargeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LlamaCppVectorEncoder] must hand the loader the *live* free-RAM figure.
 *
 * The regression this pins: the encoder used to call `embedder.load(path)` with the loader's
 * default `Long.MAX_VALUE`, which skipped the memory guard entirely. Here the provider is a
 * variable - one load sees 40 MB (refused before native), the next sees 200 MB (allowed) - so the
 * test fails if the value is ever snapshotted, ignored, or replaced by a magic constant.
 *
 * A successful decode is deliberately not asserted: app JVM unit tests run against the android.jar
 * stubs, so `org.json` returns defaults and the fact decoding fails there. The guard's decision is
 * what this test owns, and it happens before that point.
 */
class LlamaCppVectorEncoderMemoryTest {

    private class CountingNative : LlamaCppEmbedNative {
        var loadCalls = 0

        override fun loadModel(path: String): Long {
            loadCalls++
            return 1L
        }

        override fun freeModel(handle: Long) = Unit
        override fun createEmbedContext(modelHandle: Long, nCtx: Int, nThreads: Int): Long = 2L
        override fun freeEmbedContext(handle: Long) = Unit
        override fun embedModelInfo(handle: Long): String = "{}"
        override fun embed(handle: Long, text: String): FloatArray = FloatArray(0)
    }

    @Test
    fun `the available ram provider is read at load time and gates native loading`() = runBlocking {
        val file = File.createTempFile("embed-encoder", ".gguf")
        RandomAccessFile(file, "rw").use { it.setLength(32L * 1024 * 1024) }
        try {
            var freeRamBytes = 40L * 1024 * 1024
            val native = CountingNative()
            val encoder = LlamaCppVectorEncoder(
                embedder = LlamaCppEmbedder(native),
                availableRamBytes = { freeRamBytes },
            )

            // 0.7 * 40 MB is below the 32 MB file: refused, and nothing reached native.
            val refused = runCatching { encoder.load(file.absolutePath) }.exceptionOrNull()
            assertTrue("expected ModelTooLargeException, got $refused", refused is ModelTooLargeException)
            assertEquals(0, native.loadCalls)
            assertFalse(encoder.ready)

            // The same encoder now sees 200 MB free: the file fits and native loading starts.
            freeRamBytes = 200L * 1024 * 1024
            val afterRaisingRam = runCatching { encoder.load(file.absolutePath) }.exceptionOrNull()

            assertEquals(1, native.loadCalls)
            assertFalse(
                "the guard must not refuse once the caller reports enough RAM",
                afterRaisingRam is ModelTooLargeException,
            )
        } finally {
            file.delete()
        }
    }
}
