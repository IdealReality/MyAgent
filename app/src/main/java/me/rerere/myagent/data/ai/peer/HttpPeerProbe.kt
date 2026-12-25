package me.rerere.myagent.data.ai.peer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 通道探测：只判断「能不能到达」，不发起业务请求。
 *
 * 与 DSHA 的 outbound probe 同一条纪律：一次 DNS + 一次无凭据 HEAD，
 * 收到任意 HTTP 状态码都算通（401/403/405 说明对端活着且在鉴权），
 * 只有连不上 / 超时才判不可用。
 */
class HttpPeerProbe(private val client: OkHttpClient) : PeerProbe {

    override suspend fun check(channel: PeerChannel): PeerProbeResult {
        // SSH 由执行时验证，额外握手只会拖慢首连
        if (channel.kind == PeerChannelKind.SSH) return PeerProbeResult(true, "ssh_deferred")
        return withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(probeUrl(channel))
                    .head()
                    .build()
                client.newCall(request).execute().use { response ->
                    PeerProbeResult(true, "http_${response.code}")
                }
            }.getOrElse { error ->
                PeerProbeResult(false, error.javaClass.simpleName)
            }
        }
    }

    /**
     * 把通道端点换成探活路径：
     *  - relay：`http://host:8449/mcp` → `http://host:8449/healthz`（relayd 有该端点）
     *  - 直连：agent-bridge 有 `/health`，MCP 端点是 `/mcp`
     */
    private fun probeUrl(channel: PeerChannel): String {
        val raw = channel.url.trim()
        val base = raw.substringBefore('?')
        return when {
            base.endsWith("/mcp") -> base.dropLast(4) + when (channel.kind) {
                PeerChannelKind.RELAY -> "/healthz"
                else -> "/health"
            }
            else -> base
        }
    }
}

/** relay 通道的请求头；deviceKey 不出本机，只在构造请求时进内存。 */
fun relayHeaders(
    channel: PeerChannel,
    deviceKey: String,
    fingerprint: String,
): Map<String, String> = buildMap {
    if (deviceKey.isNotBlank()) put("x-peer-key", deviceKey)
    if (fingerprint.isNotBlank()) put("x-peer-fingerprint", fingerprint)
    put("x-peer-target", channel.relayTarget.ifBlank { "mcp" })
}
