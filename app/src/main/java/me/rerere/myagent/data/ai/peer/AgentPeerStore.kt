package me.rerere.myagent.data.ai.peer

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/**
 * 设备条目的本地清单。
 *
 * 为什么独立一份 SharedPreferences 而不是塞进 PreferencesStore：
 *  - 条目里带通道表与指纹，属于「连接配置」而非「用户偏好」；
 *  - 独立文件便于整块导出 / 清空，出问题时删一个文件就能回到「没有任何外部设备」；
 *  - 不需要动 Settings 的序列化结构，旧备份仍能导入。
 *
 * 凭据本身不在这里：只保存 AgentSecretsStore 的键名（[AgentPeer.secretRef]）。
 */
class AgentPeerStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _peers = MutableStateFlow(load())

    /** UI 观察这份列表；写入后立即反映，不用重新读盘。 */
    val peers: StateFlow<List<AgentPeer>> = _peers.asStateFlow()

    fun list(): List<AgentPeer> = _peers.value

    fun get(id: Uuid): AgentPeer? = _peers.value.firstOrNull { it.id == id }

    fun getByMcpServer(mcpServerId: Uuid): AgentPeer? =
        _peers.value.firstOrNull { it.mcpServerId == mcpServerId }

    fun upsert(peer: AgentPeer) {
        val next = _peers.value.filterNot { it.id == peer.id } + peer
        persist(next)
    }

    fun remove(id: Uuid) {
        persist(_peers.value.filterNot { it.id == id })
    }

    /** 整块清空：只清条目，不碰密钥库里的 deviceKey（那是另一层，单独清）。 */
    fun clear() {
        prefs.edit { remove(KEY_LIST) }
        _peers.value = emptyList()
    }

    private fun persist(next: List<AgentPeer>) {
        val sorted = next.sortedBy { it.createdAtMs }
        prefs.edit { putString(KEY_LIST, json.encodeToString(sorted)) }
        _peers.value = sorted
    }

    private fun load(): List<AgentPeer> {
        val raw = prefs.getString(KEY_LIST, null) ?: return emptyList()
        return runCatching {
            json.decodeFromString<List<AgentPeer>>(raw).sortedBy { it.createdAtMs }
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val PREFS_NAME = "agent_peers"
        private const val KEY_LIST = "list"

        /**
         * 设备密钥在 AgentSecretsStore 里的键名。
         *
         * 注意键名规则：AgentSecretsStore.NAME_PATTERN 只允许 `[A-Za-z0-9_]{1,64}`，
         * 所以这里不能带点号或连字符 —— UUID 去掉 `-`，整体 47 字符，仍在 64 以内。
         */
        fun secretRefFor(peerId: Uuid): String =
            "peer_${peerId.toString().replace("-", "")}_devicekey"
    }
}
