package me.rerere.myagent.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// Every conversation list query is "WHERE assistant_id = ? ORDER BY is_pinned DESC, update_at
// DESC", and the unfiltered list is the same minus the WHERE, so the two composites below cover
// both without a sort step. SQLite walks an ASC index backwards for an all-DESC ORDER BY, so no
// per-column direction is needed.
@Entity(
    indices = [
        Index(value = ["assistant_id", "is_pinned", "update_at"]),
        Index(value = ["is_pinned", "update_at"]),
    ]
)
data class ConversationEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("assistant_id", defaultValue = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
    val assistantId: String,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("nodes")
    val nodes: String,
    @ColumnInfo("create_at")
    val createAt: Long,
    @ColumnInfo("update_at")
    val updateAt: Long,
    @ColumnInfo("suggestions", defaultValue = "[]")
    val chatSuggestions: String,
    @ColumnInfo("is_pinned", defaultValue = "0")
    val isPinned: Boolean,
    @ColumnInfo("custom_system_prompt", defaultValue = "")
    val customSystemPrompt: String = "",
    @ColumnInfo("mode_injection_ids", defaultValue = "[]")
    val modeInjectionIds: String = "[]",
    @ColumnInfo("lorebook_ids", defaultValue = "[]")
    val lorebookIds: String = "[]",
    @ColumnInfo("workspace_cwd", defaultValue = "")
    val workspaceCwd: String = "",
    @ColumnInfo("folder_id", defaultValue = "")
    val folderId: String = "",
    @ColumnInfo("chat_model_id", defaultValue = "")
    val chatModelId: String = "",
    /**
     * 同桌/群聊参与者（JSON 数组的 UUID 字符串）。空数组 = 单助手会话。
     *
     * 存 JSON 而不是关系表：参与者的唯一消费方是「渲染某条消息用谁的助理」和「下一轮谁发言」，
     * 都是整表读出来的一次性判断；加一张 conversation_participant 表会让每次加载会话多一次
     * join，而这里永远不需要按参与者反查会话。
     */
    @ColumnInfo("participant_ids", defaultValue = "[]")
    val participantIds: String = "[]",
)
