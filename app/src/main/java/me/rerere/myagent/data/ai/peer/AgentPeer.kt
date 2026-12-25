package me.rerere.myagent.data.ai.peer

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/**
 * 一台「对端 Agent 主机」的条目。
 *
 * 与 [me.rerere.myagent.data.ai.mcp.McpServerConfig] 的分工：
 *  - McpServerConfig 描述「怎么连一个 MCP 端点」，参数写死在配置里；
 *  - AgentPeer 描述「是哪台机器」，连接参数分散在通道表里，由 [PeerChannelOrder]
 *    按固定顺序挑一条。
 *
 * 助手侧仍然只引用一个 Uuid（`assistant.mcpServers`），换通道不动助手配置。
 */
@Serializable
data class AgentPeer(
    val id: Uuid = Uuid.random(),
    /** 条目显示名，例如「omp · Windows 工作站」。 */
    val displayName: String = "",
    /** 模板来源，仅用于 UI 文案，不参与连接。 */
    val templateKey: String = "",
    val channels: List<PeerChannel> = emptyList(),
    val identity: PeerIdentity = PeerIdentity(),
    /**
     * AgentSecretsStore 的键名，形如 `peer.<uuid>.devicekey`。
     * 模型与日志只见到键名；值只在执行时本地解密。
     */
    val secretRef: String? = null,
    val enabled: Boolean = true,
    /** 该条目对应的 `McpServerConfig.id`，保证助手侧引用不断。 */
    val mcpServerId: Uuid? = null,
    val createdAtMs: Long = 0,
    val lastOkAtMs: Long = 0,
    val lastErrorCode: String = "",
)

@Serializable
enum class PeerChannelKind {
    /** 同 Wi-Fi / 同网段直连。 */
    @SerialName("lan") LAN,
    /** Tailscale 等 CGNAT 私网（100.64.0.0/10）。 */
    @SerialName("tailnet") TAILNET,
    /** 自建中继兜底，见 myagent-peer/relayd.mjs。 */
    @SerialName("relay") RELAY,
    /** 复用已保存的 SSH 主机跑 stdio 版 MCP。 */
    @SerialName("ssh") SSH,
}

@Serializable
data class PeerChannel(
    val kind: PeerChannelKind,
    /** HTTP/WS 端点；SSH 通道留空。 */
    val url: String = "",
    /** kind == SSH 时引用的 `ssh_hosts.name`。 */
    val sshHost: String = "",
    val sshCommand: String = "",
    val windowsShell: Boolean = false,
    /** relay 通道要带的目标名（对应 relayd 的 x-peer-target）。 */
    val relayTarget: String = "mcp",
    /** 该通道携带的凭据在 AgentSecretsStore 里的键名（deviceKey）。 */
    val secretRef: String? = null,
    /** 用户停用该通道：只影响是否参与，不影响先后。 */
    val disabled: Boolean = false,
    val lastProbeOkAtMs: Long = 0,
    val lastProbeCode: String = "",
)

@Serializable
data class PeerIdentity(
    /** 对端 deviceId，配对时由对端签发。 */
    val peerDeviceId: String = "",
    /** 对端公钥 / 设备指纹。首次配对钉住，之后不一致即拒绝。 */
    val fingerprint: String = "",
    val pinnedAtMs: Long = 0,
)

/**
 * 通道顺序：固定 LAN → tailnet → relay → SSH。
 *
 * 用户只能停用某条，不能调整先后 —— 两条通道同时可用时，走哪条必须是确定的，
 * 否则同一台机器在不同时刻会连到不同入口，排查无法复现。
 */
object PeerChannelOrder {

    val ORDER: List<PeerChannelKind> = listOf(
        PeerChannelKind.LAN,
        PeerChannelKind.TAILNET,
        PeerChannelKind.RELAY,
        PeerChannelKind.SSH,
    )

    fun ordered(peer: AgentPeer): List<PeerChannel> = ORDER.flatMap { kind ->
        peer.channels.filter { it.kind == kind && !it.disabled && it.usable() }
    }

    fun PeerChannel.usable(): Boolean = when (kind) {
        PeerChannelKind.SSH -> sshHost.isNotBlank() && sshCommand.isNotBlank()
        else -> url.isNotBlank()
    }
}

/** 通道选择结果。 */
sealed class PeerPick {
    data class Chosen(val channel: PeerChannel) : PeerPick()

    /** 没有可用通道，或全部探测失败；[code] 是最后一条通道的失败码。 */
    data class None(val code: String) : PeerPick()
}

/**
 * 一次调用只挑一条通道，失败**不换道重放**。
 *
 * 理由：MCP 工具调用有副作用（跑命令、写文件），同一个请求打到两台机器上
 * 是事故而不是重试。换道只能由用户手动触发。
 */
class PeerChannelPicker(private val probe: PeerProbe) {

    suspend fun pick(peer: AgentPeer): PeerPick {
        val candidates = PeerChannelOrder.ordered(peer)
        if (candidates.isEmpty()) return PeerPick.None("PEER_NO_CHANNEL")
        var lastCode = "PEER_NO_CHANNEL"
        for (channel in candidates) {
            val result = probe.check(channel)
            if (result.ok) return PeerPick.Chosen(channel)
            lastCode = result.code
        }
        return PeerPick.None(lastCode)
    }
}

data class PeerProbeResult(val ok: Boolean, val code: String)

/** 通道探测：只判断「能不能到达」，不发起业务请求。 */
fun interface PeerProbe {
    suspend fun check(channel: PeerChannel): PeerProbeResult
}
