package me.rerere.myagent.web

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.host
import io.ktor.server.plugins.origin
import io.ktor.server.response.respond
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.myagent.data.datastore.Settings
import me.rerere.myagent.utils.JsonInstant
import me.rerere.myagent.web.dto.WebAuthTokenResponse
import me.rerere.myagent.web.dto.ErrorResponse

/** A process-scoped credential, automatically issued only to a browser on this device. */
class LocalWebSession(
    token: String = ByteArray(32).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) },
) {
    private val tokenBytes = token.toByteArray(Charsets.UTF_8)

    fun accepts(token: String): Boolean =
        token.isNotEmpty() && MessageDigest.isEqual(token.toByteArray(Charsets.UTF_8), tokenBytes)

    suspend fun issue(call: ApplicationCall) {
        val host = call.request.host().substringBeforeLast(':').trim('[', ']')
        if (call.request.origin.remoteAddress !in LOOPBACK_ADDRESSES || host !in LOOPBACK_HOSTS ||
            call.request.headers["Sec-Fetch-Site"] == "cross-site") {
            call.respond(HttpStatusCode.Forbidden, ErrorResponse("Loopback session required", 403))
            return
        }
        call.respond(WebAuthTokenResponse(token = tokenBytes.toString(Charsets.UTF_8), expiresAt = 0L))
    }

    private companion object {
        val LOOPBACK_ADDRESSES = setOf("127.0.0.1", "::1", "localhost")
        val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1")
    }
}

/** Web settings contain only a credential-free view; no full Settings round trip is used. */
fun publicSettings(settings: Settings): String =
    sanitizeSettings(JsonInstant.encodeToJsonElement(Settings.serializer(), settings)).toString()

private fun sanitizeSettings(element: JsonElement, key: String? = null): JsonElement = when (element) {
    is JsonPrimitive -> if (key?.let(::isSensitiveSettingKey) == true) JsonPrimitive("") else element
    is JsonArray -> JsonArray(element.map { sanitizeSettings(it) })
    is JsonObject -> {
        // A whole-object sensitive key (mcpServers / webDavConfig / s3Config) must be
        // emptied here, not just its primitives: the primitive branch never runs for the
        // object itself, so child keys like "accessKeyId" (normalised "access_key_id",
        // not a suffix match) used to leak the S3 credential in cleartext.
        if (key != null && key in SENSITIVE_SETTINGS) {
            JsonObject(emptyMap())
        } else {
            JsonObject(element.mapValues { (childKey, value) -> sanitizeSettings(value, childKey) })
        }
    }
}

internal fun isSensitiveSettingKey(key: String): Boolean {
    if (key in SENSITIVE_SETTINGS) return true
    // Normalise both separator styles: "api_key" and "apiKey" must land on the same key.
    // A camelCase-only split misses real leaks — "webServerAccessPassword" used to pass
    // through unsanitised because the regex required a `_` or string start before "password".
    val normalized = key
        .replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), "_")
        .replace("-", "_")
        .lowercase()
    return SENSITIVE_KEY_REGEX.containsMatchIn(normalized) && !VAULT_REFERENCE_REGEX.containsMatchIn(normalized)
}

private val SENSITIVE_KEY_REGEX = Regex("(?:^|_)(password|passphrase|secret|token|apikey|api_key|accesskeyid|privatekey|private_key|key)$")
private val VAULT_REFERENCE_REGEX = Regex("(?:password|private_key|passphrase|stdin)_secret$")
private val SENSITIVE_SETTINGS = setOf("mcpServers", "webDavConfig", "s3Config", "webConsoleUrl")
