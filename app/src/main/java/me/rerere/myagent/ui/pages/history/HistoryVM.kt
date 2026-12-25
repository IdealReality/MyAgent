package me.rerere.myagent.ui.pages.history

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.myagent.data.datastore.SettingsStore
import me.rerere.myagent.data.datastore.getCurrentAssistant
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.repository.ConversationRepository
import me.rerere.myagent.service.ChatService
import kotlin.uuid.Uuid

private const val TAG = "HistoryVM"

class HistoryVM(
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val chatService: ChatService,
) : ViewModel() {
    val assistant = settingsStore.settingsFlow
        .map { it.getCurrentAssistant() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val conversations = assistant.flatMapLatest { assistant ->
        conversationRepo.getConversationsOfAssistant(assistant?.id ?: Uuid.random())
    }.catch {
        Log.e(TAG, "Error: ${it.message}")
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * 移植自 rikkahub upstream 3733bac8f：删除走 ChatService 批量路径，
     * 带墓碑 + 停生成 + 丢 session，防止进行中的保存把删掉的会话写回；
     * 节点收藏由 ConversationRepository.deleteConversation 在同一事务里清掉。
     */
    fun deleteConversations(conversationIds: Collection<Uuid>) {
        viewModelScope.launch {
            chatService.deleteConversations(conversationIds)
        }
    }

    fun deleteAllConversations() {
        val assistant = assistant.value ?: return
        viewModelScope.launch {
            val ids = conversationRepo.getConversationsOfAssistant(assistant.id)
                .first()
                .map { it.id }
            chatService.deleteConversations(ids)
        }
    }

    fun togglePinStatus(conversationId: Uuid) {
        viewModelScope.launch {
            conversationRepo.togglePinStatus(conversationId)
        }
    }

    fun getPinnedConversations(): Flow<List<Conversation>> =
        conversationRepo.getPinnedConversations()
}
