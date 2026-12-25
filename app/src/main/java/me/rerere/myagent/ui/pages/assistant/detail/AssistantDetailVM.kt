package me.rerere.myagent.ui.pages.assistant.detail

import android.util.Log
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.myagent.data.ai.AssistantResolver
import me.rerere.myagent.data.datastore.Settings
import me.rerere.myagent.data.datastore.SettingsStore
import me.rerere.myagent.data.model.Folder
import me.rerere.myagent.data.db.entity.WorkspaceEntity
import me.rerere.myagent.data.files.FilesManager
import me.rerere.myagent.data.files.SkillManager
import me.rerere.myagent.data.files.SkillMetadata
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.data.model.Avatar
import me.rerere.myagent.data.model.Tag
import me.rerere.myagent.data.repository.FolderRepository
import me.rerere.myagent.data.repository.WorkspaceRepository
import me.rerere.myagent.subagent.SubAgentArchiveRules
import me.rerere.myagent.ui.pages.assistant.AssistantTagBinding
import kotlin.uuid.Uuid

private const val TAG = "AssistantDetailVM"

class AssistantDetailVM(
    private val id: String,
    private val settingsStore: SettingsStore,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val folderRepository: FolderRepository,
) : ViewModel() {
    private val assistantId = Uuid.parse(id)

    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _skills.value = skillManager.listSkills()
        }
    }

    val settings: StateFlow<Settings> =
        settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    val mcpServerConfigs = settingsStore
        .settingsFlow.map { settings ->
            settings.mcpServers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val assistant: StateFlow<Assistant> = settingsStore
        .settingsFlow
        .map { settings ->
            AssistantResolver.byId(settings, assistantId) ?: Assistant()
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = Assistant()
        )

    val providers = settingsStore
        .settingsFlow
        .map { settings ->
            settings.providers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val tags = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistantTags
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val workspaces: StateFlow<List<WorkspaceEntity>> = workspaceRepository
        .listFlow()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList(),
        )

    /** P2-24 (D7) — this assistant's conversation folders, for the archive picker. */
    val folders: StateFlow<List<Folder>> = folderRepository
        .getFoldersOfAssistant(assistantId)
        .stateIn(scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList())

    /**
     * P2-24 (D7) — the folder this assistant's sub-agent conversations are filed into, if any.
     * The same single slot the chat drawer's folder dialogs write.
     */
    val subAgentArchiveFolderId: StateFlow<Uuid?> = settingsStore
        .settingsFlow
        .map { settings ->
            SubAgentArchiveRules.targetFolderId(settings.subAgentArchiveFolders, assistantId.toString())
                ?.let { Uuid.parse(it) }
        }
        .stateIn(scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = null)

    /** P2-24 (D7) — set (or clear, with a null [folderId]) this assistant's archive folder. */
    fun setSubAgentArchiveFolder(folderId: Uuid?) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                val key = assistantId.toString()
                val next = settings.subAgentArchiveFolders.toMutableMap()
                if (folderId == null) next.remove(key) else next[key] = folderId.toString()
                settings.copy(subAgentArchiveFolders = next)
            }
        }
    }

    /**
     * 新建/勾选/移除标签。绑定与标签库必须一次提交：分两步写的时候，后跑的清理协程会在
     * 绑定落盘之前读到「这个新标签没人用」，把刚建的标签删掉（表现就是新建标签后标签消失）。
     * 见 [AssistantTagBinding]。
     */
    fun updateTags(tagIds: List<Uuid>, tags: List<Tag>) {
        viewModelScope.launch {
            settingsStore.update { current ->
                AssistantTagBinding.apply(
                    settings = current,
                    assistantId = assistantId,
                    tagIds = tagIds,
                    tags = tags,
                )
            }
            Log.d(TAG, "updateTags: ${tagIds.joinToString(",")}")
        }
    }

    fun update(assistant: Assistant) {
        viewModelScope.launch {
            val settings = settings.value
            settingsStore.update(
                settings = settings.copy(
                    assistants = settings.assistants.map {
                        if (it.id == assistant.id) {
                            checkAvatarDelete(old = it, new = assistant) // 删除旧头像
                            checkBackgroundDelete(old = it, new = assistant) // 删除旧背景
                            assistant
                        } else {
                            it
                        }
                    })
            )
        }
    }

    /**
     * Atomic transform-based update for the active assistant. Use this for any rapid
     * mutator (per-tool toggles, per-skill toggles, per-MCP toggles) where two taps in
     * quick succession would otherwise both snapshot the SAME stale Assistant from
     * `assistant.value` — last writer winning would silently drop the earlier toggle.
     *
     * The transform runs INSIDE [SettingsStore.update]'s mutex so concurrent calls
     * serialise; each transform sees the result of the previous one. Avatar / background
     * cleanup runs against the genuinely-prior assistant (read inside the lock).
     */
    fun updateAssistant(transform: (Assistant) -> Assistant) {
        viewModelScope.launch {
            settingsStore.update { current ->
                val prior = AssistantResolver.byId(current, assistantId)
                    ?: return@update current
                val next = transform(prior)
                checkAvatarDelete(old = prior, new = next)
                checkBackgroundDelete(old = prior, new = next)
                current.copy(
                    assistants = current.assistants.map {
                        if (it.id == assistantId) next else it
                    }
                )
            }
        }
    }

    fun checkAvatarDelete(old: Assistant, new: Assistant) {
        if (old.avatar is Avatar.Image && old.avatar != new.avatar) {
            filesManager.deleteChatFiles(listOf(old.avatar.url.toUri()))
        }
    }

    fun checkBackgroundDelete(old: Assistant, new: Assistant) {
        // Clean up any per-theme wallpapers that were removed or changed.
        val oldBackgrounds = setOf(old.background, old.darkBackground, old.lightBackground)
        val newBackgrounds = setOf(new.background, new.darkBackground, new.lightBackground)
        val removed = oldBackgrounds - newBackgrounds

        for (bg in removed) {
            if (bg == null) continue
            try {
                val uri = bg.toUri()
                if (uri.scheme == "content" || uri.scheme == "file") {
                    filesManager.deleteChatFiles(listOf(uri))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete background file: $bg", e)
            }
        }
    }
}
