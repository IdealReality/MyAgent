package me.rerere.myagent.data.vector

import me.rerere.llamacpp.LlamaMemoryGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which installed files the automatic embedding pick may land on.
 *
 * The chat models and the embedding models share `local-models/llamacpp/`, so "there is a GGUF in
 * the directory" is not the same question as "there is an embedding model installed". This is the
 * rule that separates them: a file the app has registered as a chat model is never an automatic
 * candidate, and a GGUF past the embedding size cap is refused on its own (a chat model is not
 * made into a 2048-token embedding model just because the phone has RAM to spare).
 */
class EmbeddingSelectionPolicyTest {

    @Test
    fun `a registered chat gguf is never auto-picked even when it is small`() {
        // The catalog's smallest chat model: 639 MB, i.e. under the size cap, which is why the
        // registration has to be part of the rule rather than size alone.
        assertFalse(
            EmbeddingRuntime.isSelectableEmbeddingFile(
                fileName = "Qwen3-0.6B-Q8_0.gguf",
                fileBytes = 639_446_688L,
                chatModelFiles = setOf("Qwen3-0.6B-Q8_0.gguf"),
            ),
        )
    }

    @Test
    fun `an oversized hand-copied gguf is never auto-picked`() {
        assertFalse(
            EmbeddingRuntime.isSelectableEmbeddingFile(
                fileName = "someone-chat-7b.gguf",
                fileBytes = LlamaMemoryGuard.MAX_EMBEDDING_FILE_BYTES + 1,
                chatModelFiles = emptySet(),
            ),
        )
    }

    @Test
    fun `an embedding-sized unregistered gguf stays a candidate`() {
        assertTrue(
            EmbeddingRuntime.isSelectableEmbeddingFile(
                fileName = "bge-small-zh-v1.5-q8_0.gguf",
                fileBytes = 26_472_640L,
                chatModelFiles = emptySet(),
            ),
        )
        // The boundary itself is still allowed; the cap refuses only strictly larger files.
        assertTrue(
            EmbeddingRuntime.isSelectableEmbeddingFile(
                fileName = "custom-embed.gguf",
                fileBytes = LlamaMemoryGuard.MAX_EMBEDDING_FILE_BYTES,
                chatModelFiles = emptySet(),
            ),
        )
    }

    @Test
    fun `litert files are not subject to the gguf size cap`() {
        assertTrue(
            EmbeddingRuntime.isSelectableEmbeddingFile(
                fileName = "Qwen2.5-1.5B_multi-prefill-seq_q8_ekv4096.litertlm",
                fileBytes = 1_600_000_000L,
                chatModelFiles = emptySet(),
            ),
        )
    }

    @Test
    fun `a file that is not on disk is not a candidate`() {
        assertFalse(
            EmbeddingRuntime.isSelectableEmbeddingFile(
                fileName = "deleted.gguf",
                fileBytes = -1L,
                chatModelFiles = emptySet(),
            ),
        )
    }
}
