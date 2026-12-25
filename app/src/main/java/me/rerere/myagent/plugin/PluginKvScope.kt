package me.rerere.myagent.plugin

/**
 * 插件 KV 的分区（namespace）。
 *
 * 起因：`trpg` 插件的角色卡/场景/钟是一份**全局**状态，而用户会开多个跑团助手（不同模组、
 * 不同故事），主助手还要继续做日常工作。不分区就会串台——一个助手把角色卡写到 3/12，
 * 另一个助手读到同一张卡。
 *
 * 格式：`<namespace>\u0001<key>`。分隔符用不可打印的 SOH，普通键名里不可能出现，所以
 * 「旧键 = 不含分隔符」这个判断是可靠的。未分区（namespace = null）时行为与加这个功能前
 * **逐字一致**，现有插件与现有数据都不受影响。
 */
object PluginKvScope {
    /** Start-of-heading：普通 key 不允许出现，用来区分「带分区」与「旧键」。 */
    const val SEPARATOR = '\u0001'

    /** 一个助手一份状态。其它插件想按会话分区，可以在这里加 `conversation:<id>`。 */
    fun assistant(assistantId: Any?): String? =
        assistantId?.toString()?.takeIf { it.isNotBlank() }?.let { "assistant:$it" }

    fun key(scope: String?, key: String): String =
        if (scope.isNullOrBlank()) key else "$scope$SEPARATOR$key"

    /** 把存储键还原成插件看到的短键；不属于该分区时返回 null。 */
    fun strip(scope: String?, storedKey: String): String? {
        if (scope.isNullOrBlank()) return storedKey.takeIf { SEPARATOR !in it }
        val prefix = "$scope$SEPARATOR"
        if (!storedKey.startsWith(prefix)) return null
        return storedKey.removePrefix(prefix)
    }

    fun namespaceOf(storedKey: String): String? =
        if (SEPARATOR in storedKey) storedKey.substringBefore(SEPARATOR) else null
}
