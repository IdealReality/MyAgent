package me.rerere.myagent.data.ai

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Request headers are written to the on-disk log and to logcat by [RequestLoggingInterceptor].
 * The redaction used to be an exact-name list of four headers, so provider-specific credentials
 * (`x-goog-api-key`), custom `Authorization`-style headers and cookies went out in clear.
 */
class RequestLoggingInterceptorRedactionTest {

    private fun redact(vararg pairs: Pair<String, String>): Map<String, String> =
        redactSensitiveHeaders(
            headersOf(*pairs.flatMap { listOf(it.first, it.second) }.toTypedArray()),
        )

    @Test
    fun `provider credential headers are masked`() {
        val out = redact(
            "Authorization" to "Bearer sk-secret",
            "x-api-key" to "abc",
            "x-goog-api-key" to "google-secret",
            "X-Auth-Token" to "tok",
            "Cookie" to "session=1",
        )

        assertFalse(
            out.values.any { it.contains("secret") || it == "abc" || it == "tok" || it.contains("session") },
        )
        assertEquals(5, out.values.count { it == "██" })
    }

    @Test
    fun `ordinary headers stay readable`() {
        val out = redact(
            "Content-Type" to "application/json",
            "User-Agent" to "MyAgent",
            "anthropic-version" to "2023-06-01",
        )

        assertEquals("application/json", out["Content-Type"])
        assertEquals("MyAgent", out["User-Agent"])
        assertEquals("2023-06-01", out["anthropic-version"])
    }

    @Test fun `query credentials are redacted without changing the request URL`() {
        val url = "https://example.test/v1/models?page_size=20&key=secret&access_token=token".toHttpUrl()
        val out = redactSensitiveUrl(url)
        assertEquals("secret", url.queryParameter("key"))
        assertEquals("page_size=20", out.substringAfter('?').split('&').first())
        assertFalse(out.contains("secret"))
        assertFalse(out.contains("access_token=token"))
    }
}
