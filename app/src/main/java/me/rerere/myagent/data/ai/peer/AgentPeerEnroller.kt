package me.rerere.myagent.data.ai.peer

import me.rerere.myagent.data.ai.mcp.McpCommonOptions
import me.rerere.myagent.data.ai.mcp.McpServerConfig
import kotlin.uuid.Uuid

/**
 * 把「一台对端机器」落成 MyAgent 现在就能连的东西。
 *
 * 为什么不新增一种 McpServerConfig 子类型：`McpServerConfig` 是 sealed class，
 * 加子类型会让设置页、MCP 控制工具里十几处 `when` 全部要求补分支，连锁改动太大。
 * 这里改成「生成一个普通的 StreamableHTTPServer」：中继通道本身就是 HTTP，
 * 差别只在三个请求头，而凭据通过 `secret:<name>` 引用，不落配置。
 *
 * 代价：换通道（LAN / tailnet / relay）目前是**手动**的 —— 由调用方传入不同的
 * url 重新生成。自动换道要等 `AgentPeer` 的通道表接进连接层。
 */
object AgentPeerEnroller {

    /** 允许用户只填主机名（`https://dsh.idealsociety.xyz`），自动补 MCP 路径。 */
    fun normalizeMcpUrl(input: String): String {
        val trimmed = input.trim().trimEnd('/')
        if (trimmed.isEmpty()) return trimmed
        return if (trimmed.endsWith("/mcp")) trimmed else "$trimmed/mcp"
    }

    /** 中继通道固定的三个请求头；key 只以 `secret:` 引用出现。 */
    fun relayHeaders(peerId: Uuid, fingerprint: String, target: String): List<Pair<String, String>> = listOf(
        "x-peer-target" to target.ifBlank { "mcp" },
        "x-peer-key" to "secret:${AgentPeerStore.secretRefFor(peerId)}",
        "x-peer-fingerprint" to fingerprint,
    )

    /**
     * 生成可直接放进 `settings.mcpServers` 的配置。
     *
     * @param endpoint 已归一化的 URL（用 [normalizeMcpUrl] 处理用户输入）
     */
    fun buildServer(
        peerId: Uuid,
        displayName: String,
        endpoint: String,
        fingerprint: String,
        target: String,
    ): McpServerConfig.StreamableHTTPServer = McpServerConfig.StreamableHTTPServer(
        commonOptions = McpCommonOptions(
            enable = true,
            name = displayName,
            headers = relayHeaders(peerId, fingerprint, target),
        ),
        url = normalizeMcpUrl(endpoint),
    )

    /** 建一条条目记录；deviceKey 由调用方另行写进 [me.rerere.myagent.data.secrets.AgentSecretsStore]。 */
    fun buildPeer(
        peerId: Uuid,
        displayName: String,
        endpoint: String,
        fingerprint: String,
        target: String,
        nowMs: Long = System.currentTimeMillis(),
    ): AgentPeer = AgentPeer(
        id = peerId,
        displayName = displayName,
        templateKey = "relay",
        channels = listOf(
            PeerChannel(
                kind = PeerChannelKind.RELAY,
                url = normalizeMcpUrl(endpoint),
                relayTarget = target.ifBlank { "mcp" },
                secretRef = AgentPeerStore.secretRefFor(peerId),
            ),
        ),
        identity = PeerIdentity(
            fingerprint = fingerprint,
            pinnedAtMs = nowMs,
        ),
        secretRef = AgentPeerStore.secretRefFor(peerId),
        enabled = true,
        createdAtMs = nowMs,
    )
}
