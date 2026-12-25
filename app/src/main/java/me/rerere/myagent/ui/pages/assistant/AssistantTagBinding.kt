package me.rerere.myagent.ui.pages.assistant

import me.rerere.myagent.data.datastore.Settings
import me.rerere.myagent.data.model.Tag
import kotlin.uuid.Uuid

/**
 * 助手详情页的标签编辑：把「这个助手绑哪些标签」和「标签库有哪些标签」合成一次
 * settings transform。
 *
 * 拆成两次写入（先写标签库，再异步写助手绑定，最后异步清理未使用标签）会出两种事故：
 * 新建标签时清理协程在绑定落盘前就判断「没人用」，把刚建的标签整条删掉；并发写还会用
 * 各自读到的旧快照互相覆盖。transform 在 [me.rerere.myagent.data.datastore.SettingsStore.update]
 * 的锁内执行，绑定和标签库必然一起提交。
 */
internal object AssistantTagBinding {
    fun apply(
        settings: Settings,
        assistantId: Uuid,
        tagIds: List<Uuid>,
        tags: List<Tag>,
    ): Settings {
        val validTagIds = tags.mapTo(HashSet(tags.size)) { it.id }
        val boundTagIds = tagIds.filter { it in validTagIds }
        return settings.copy(
            assistants = settings.assistants.map { assistant ->
                if (assistant.id == assistantId) {
                    assistant.copy(tags = boundTagIds)
                } else {
                    assistant
                }
            },
            assistantTags = tags,
        )
    }
}
