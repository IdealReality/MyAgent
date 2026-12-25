package me.rerere.ai.util

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The retry classifiers in `GenerationLoop` decide "4xx = deterministic, never re-send" from
 * [HttpException.statusCode]. Provider error bodies carry no status of their own, so the HTTP
 * status has to be threaded in by the call site — these lock that contract so a future refactor
 * cannot silently go back to `statusCode == null` (which made every 400/401/403 retryable).
 */
class ErrorParserTest {
    private fun parse(json: String, statusCode: Int? = null) =
        Json.parseToJsonElement(json).parseErrorDetail(statusCode)

    @Test
    fun `nested error message keeps the supplied status`() {
        val exception = parse(
            """{"error":{"message":"invalid model id","type":"invalid_request_error"}}""",
            statusCode = 400,
        )
        assertEquals("invalid model id", exception.message)
        assertEquals(400, exception.statusCode)
    }

    @Test
    fun `top-level message keeps the supplied status`() {
        val exception = parse("""{"message":"unauthorized"}""", statusCode = 401)
        assertEquals("unauthorized", exception.message)
        assertEquals(401, exception.statusCode)
    }

    @Test
    fun `primitive body keeps the supplied status`() {
        val exception = parse(""""quota exhausted"""", statusCode = 429)
        assertEquals("quota exhausted", exception.message)
        assertEquals(429, exception.statusCode)
    }

    @Test
    fun `status is null when the caller has no HTTP status (in-stream error events)`() {
        val exception = parse("""{"error":{"message":"boom"}}""")
        assertNull(exception.statusCode)
    }

    @Test
    fun `empty array still yields a readable message`() {
        val exception = parse("[]", statusCode = 500)
        assertEquals("Unknown error: Empty JSON array", exception.message)
        assertEquals(500, exception.statusCode)
    }
}
