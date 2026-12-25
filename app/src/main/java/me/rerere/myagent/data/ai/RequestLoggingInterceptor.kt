package me.rerere.myagent.data.ai

import me.rerere.common.android.LogEntry
import me.rerere.common.android.LogLevel
import me.rerere.common.android.Logging
import okhttp3.Interceptor
import okhttp3.Response
import okio.Buffer

class RequestLoggingInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        // Even with request logging off we still capture the request when it fails: the whole
        // point of opening the Logs screen is usually "this call broke", and a silent switch
        // means the evidence is gone by the time the user looks.
        val loggingEnabled = Logging.isRequestLoggingEnabled()

        val request = chain.request()
        val startTime = System.currentTimeMillis()

        val requestHeaders = request.headers.toMap()
        // Bodies carry prompts and tool output; only keep them when the user opted in.
        val requestBody = if (loggingEnabled) request.body?.let { body ->
            val buffer = Buffer()
            body.writeTo(buffer)
            buffer.readUtf8()
        } else null

        val response: Response
        var error: String? = null

        try {
            response = chain.proceed(request)
        } catch (e: Exception) {
            error = e.message
            Logging.logRequest(
                LogEntry.RequestLog(
                    tag = "HTTP",
                    url = redactSensitiveUrl(request.url),
                    method = request.method,
                    requestHeaders = requestHeaders,
                    requestBody = requestBody,
                    error = error,
                    level = LogLevel.ERROR,
                ),
                force = true,
            )
            throw e
        }

        val durationMs = System.currentTimeMillis() - startTime
        val responseHeaders = response.headers.toMap()

        val failed = response.code >= 400
        Logging.logRequest(
            LogEntry.RequestLog(
                tag = "HTTP",
                url = redactSensitiveUrl(request.url),
                method = request.method,
                requestHeaders = requestHeaders,
                requestBody = requestBody,
                responseCode = response.code,
                responseHeaders = responseHeaders,
                durationMs = durationMs,
                error = error,
                level = if (failed) LogLevel.ERROR else LogLevel.INFO,
            ),
            force = failed,
        )

        return response
    }

    private fun okhttp3.Headers.toMap(): Map<String, String> = redactSensitiveHeaders(this)
}

/**
 * Header names that carry credentials, matched by substring.
 *
 * The previous exact-name list covered four headers, so `x-goog-api-key`, `x-auth-token` and any
 * user-defined credential header were written in clear to both the on-disk log and logcat.
 */
private val SENSITIVE_HEADER_PARTS = listOf(
    "authorization", "api-key", "apikey", "token", "secret", "password", "cookie",
)

internal fun redactSensitiveUrl(url: okhttp3.HttpUrl): String = url.newBuilder().apply {
    for (name in url.queryParameterNames) {
        val lower = name.lowercase()
        if (SENSITIVE_QUERY_PARTS.any(lower::contains)) {
            setQueryParameter(name, "██")
        }
    }
}.build().toString()

private val SENSITIVE_QUERY_PARTS = listOf(
    "key", "token", "secret", "password", "passphrase", "signature", "credential",
)

internal fun redactSensitiveHeaders(headers: okhttp3.Headers): Map<String, String> =
    headers.names().associateWith { name ->
        val lower = name.lowercase()
        if (SENSITIVE_HEADER_PARTS.any(lower::contains)) "██" else headers[name] ?: ""
    }
