package me.rerere.myagent.ui.pages.assistant.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.myagent.R
import me.rerere.ai.provider.ModelType
import me.rerere.myagent.data.memory.AssistantMemoryEngine
import me.rerere.myagent.data.memory.EpisodeSegment
import me.rerere.myagent.data.memory.MemoryPrompts
import me.rerere.myagent.data.memory.MemorySnapshot
import me.rerere.myagent.data.memory.NoteStatus
import me.rerere.myagent.data.memory.SkillNote
import me.rerere.myagent.data.memory.SkillNoteRules
import me.rerere.myagent.data.memory.SkillNoteStore
import me.rerere.myagent.data.memory.TaskBoundary
import me.rerere.myagent.ui.components.ai.ModelSelector
import me.rerere.myagent.ui.components.nav.BackButton
import me.rerere.myagent.data.files.SkillManager
import me.rerere.myagent.ui.components.ui.CardGroup
import me.rerere.myagent.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 记忆引擎 v1 · 助手记忆页（P5 五区重建）：
 *
 *  1. 总览：四层统计 + L1 摘要查看/编辑
 *  2. 原话流：L2 段落（时间/标题/回合/答复节选），只读
 *  3. 知识库：L3 docs 目录的 Markdown 文档列表，可查看/删除
 *  4. 快照：快照列表 + 恢复
 *  5. 设置：记忆开关/全局共享/autolearn 模型角色
 *
 * 旧热记录编辑器（memory_tool create/edit/delete）随 P1 停用一并移除；
 * 冷记忆（coldMemoryEnabled 区块）保留——它是 L3 的工作区入口，与 memory_write
 * 并行存在，后续版本再收编。
 */
@Composable
fun AssistantMemoryPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = { parametersOf(id) }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val providers by vm.providers.collectAsStateWithLifecycle()
    val engine = koinInject<AssistantMemoryEngine>()
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    val scopes = engine.scopesOf(assistant)
    var activeScope by remember(assistant.id, scopes.read) { mutableStateOf(scopes.write) }
    val scopeId = activeScope.takeIf { it in scopes.read } ?: scopes.write
    val store = engine.store(scopeId)

    // 数据（keyed 刷新：切助手/切 scope/手动 reload token 变化时重算）
    var reloadKey by remember(assistant.id, assistant.useGlobalMemory, assistant.useSharedMemory, scopeId) {
        mutableIntStateOf(0)
    }
    var stats by remember(scopeId, reloadKey) { mutableStateOf(store.stats(scopeId)) }
    var episodes by remember(scopeId, reloadKey) { mutableStateOf(store.readAllEpisodes(scopeId)) }
    var docs by remember(scopeId, reloadKey) {
        mutableStateOf(
            store.docsDir(scopeId)
                .listFiles { f -> f.isFile && f.name.endsWith(".md", ignoreCase = true) }
                ?.map { it.name to it.length() }
                ?.sortedBy { it.first }
                ?: emptyList()
        )
    }
    var snapshots by remember(scopeId, reloadKey) { mutableStateOf(MemorySnapshot.list(store, scopeId)) }
    // 行为流：私有 + 共用合并展示（每行自带 scope 标签），不走 activeScope 过滤。
    var behaviors by remember(assistant.id, reloadKey) {
        mutableStateOf(engine.readBehaviors(assistant, 200))
    }
    var l1Text by remember(scopeId, reloadKey) {
        mutableStateOf(store.readL1(scopeId).ifBlank { MemoryPrompts.defaultL1Skeleton() })
    }

    // 技能笔记：与记忆同 scope，切 scope / reload 时重读。
    val notesStore = SkillNoteStore(store)
    var notes by remember(scopeId, reloadKey) { mutableStateOf(notesStore.list(scopeId)) }
    val skillManager = koinInject<SkillManager>()

    var tab by remember { mutableIntStateOf(0) }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.assistant_page_tab_memory)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
        ) {
            // 作用域切换：私有（本助手） / 共用（所有助手）
            if (scopes.read.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val privateId = scopes.read.firstOrNull { it != me.rerere.myagent.data.memory.AssistantMemoryStore.GLOBAL_SCOPE_ID }
                        ?: scopes.write
                    FilterChip(
                        selected = scopeId == privateId,
                        onClick = { activeScope = privateId },
                        label = { Text(stringResource(R.string.assistant_memory_page_scope_private)) },
                    )
                    FilterChip(
                        selected = scopeId == me.rerere.myagent.data.memory.AssistantMemoryStore.GLOBAL_SCOPE_ID,
                        onClick = { activeScope = me.rerere.myagent.data.memory.AssistantMemoryStore.GLOBAL_SCOPE_ID },
                        label = { Text(stringResource(R.string.assistant_memory_page_scope_shared)) },
                    )
                }
                if (scopeId == me.rerere.myagent.data.memory.AssistantMemoryStore.GLOBAL_SCOPE_ID) {
                    Text(
                        text = "共用记忆对所有助手可见；在这里的修改会影响所有开启共用记忆的助手。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }

            // 六区 Tab（FilterChip 横排；6 个在窄屏会溢出，所以整排可横向滚动）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val tabLabels = listOf(
                    stringResource(R.string.memory_tab_overview),
                    stringResource(R.string.memory_tab_episodes),
                    stringResource(R.string.memory_tab_docs),
                    stringResource(R.string.memory_tab_snapshots),
                    stringResource(R.string.memory_tab_behaviors),
                    "笔记",
                    stringResource(R.string.memory_tab_settings),
                )
                tabLabels.forEachIndexed { i, label ->
                    FilterChip(
                        selected = tab == i,
                        onClick = { tab = i },
                        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }

            when (tab) {
                0 -> MemoryOverviewTab(
                    stats = stats,
                    l1Text = l1Text,
                    onEditL1 = { newText ->
                        scope.launch(Dispatchers.IO) {
                            store.writeL1(scopeId, newText)
                            stats = store.stats(scopeId)
                            l1Text = newText
                        }
                    },
                )
                1 -> MemoryEpisodesTab(episodes = episodes)
                2 -> MemoryDocsTab(
                    docs = docs,
                    onDelete = { name ->
                        scope.launch(Dispatchers.IO) {
                            java.io.File(store.docsDir(scopeId), name).delete()
                            docs = store.docsDir(scopeId)
                                .listFiles { f -> f.isFile && f.name.endsWith(".md", ignoreCase = true) }
                                ?.map { it.name to it.length() }
                                ?.sortedBy { it.first } ?: emptyList()
                            stats = store.stats(scopeId)
                        }
                    },
                )
                3 -> MemorySnapshotsTab(
                    snapshots = snapshots,
                    onRestore = { snap ->
                        scope.launch(Dispatchers.IO) {
                            MemorySnapshot.restore(store, scopeId, snap.dir)
                            l1Text = store.readL1(scopeId).ifBlank { MemoryPrompts.defaultL1Skeleton() }
                            stats = store.stats(scopeId)
                            episodes = store.readAllEpisodes(scopeId)
                        }
                    },
                )
                4 -> MemoryBehaviorsTab(
                    behaviors = behaviors,
                    onDelete = { hit ->
                        scope.launch(Dispatchers.IO) {
                            engine.behaviorStore.delete(hit.scope, hit.event.id)
                            behaviors = engine.readBehaviors(assistant, 200)
                        }
                    },
                    onClear = {
                        scope.launch(Dispatchers.IO) {
                            engine.scopesOf(assistant).read.forEach { engine.behaviorStore.clear(it) }
                            behaviors = engine.readBehaviors(assistant, 200)
                        }
                    },
                )
            }
            if (tab == 5) {
                MemoryNotesTab(
                    notes = notes,
                    onSave = { note ->
                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                if (notesStore.exists(scopeId, note.id)) {
                                    notesStore.write(scopeId, note, upsert = true)
                                } else {
                                    notesStore.create(scopeId, note)
                                }
                            }
                            notes = notesStore.list(scopeId)
                            stats = store.stats(scopeId)
                        }
                    },
                    onFeedback = { note, worked ->
                        scope.launch(Dispatchers.IO) {
                            val updated = SkillNoteRules.applyFeedback(note, worked, System.currentTimeMillis(), "手动验证")
                            runCatching { notesStore.write(scopeId, updated, upsert = true) }
                            notes = notesStore.list(scopeId)
                        }
                    },
                    onDeprecate = { note ->
                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                notesStore.write(
                                    scopeId,
                                    note.copy(
                                        status = NoteStatus.DEPRECATED,
                                        confidence = minOf(note.confidence, 10),
                                        updatedAt = System.currentTimeMillis(),
                                    ),
                                    upsert = true,
                                )
                            }
                            notes = notesStore.list(scopeId)
                        }
                    },
                    onPromote = { note ->
                        scope.launch(Dispatchers.IO) {
                            val skillName = note.id.lowercase()
                            runCatching {
                                skillManager.saveSkill(
                                    skillName,
                                    SkillNoteRules.toSkillMarkdown(note, skillName),
                                ) ?: error("saveSkill returned null")
                            }.onSuccess {
                                notesStore.write(
                                    scopeId,
                                    note.copy(
                                        promotedSkill = skillName,
                                        status = NoteStatus.VERIFIED,
                                        confidence = maxOf(note.confidence, 85),
                                        updatedAt = System.currentTimeMillis(),
                                        verifiedAt = System.currentTimeMillis(),
                                    ),
                                    upsert = true,
                                )
                            }
                            notes = notesStore.list(scopeId)
                        }
                    },
                    onDelete = { note ->
                        scope.launch(Dispatchers.IO) {
                            notesStore.delete(scopeId, note.id)
                            notes = notesStore.list(scopeId)
                            stats = store.stats(scopeId)
                        }
                    },
                )
            }
            if (tab == 6) {
                MemorySettingsSection(
                    assistant = assistant,
                    providers = providers,
                    onUpdateAssistant = { vm.update(it) },
                )
            }
        }
    }
}

@Composable
private fun MemoryOverviewTab(
    stats: AssistantMemoryEngineStats,
    l1Text: String,
    onEditL1: (String) -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CardGroup {
            item(headlineContent = { Text(stringResource(R.string.assistant_memory_page_stat_summary)) }, supportingContent = { Text(stringResource(R.string.assistant_memory_page_stat_summary_desc, stats.l1Chars)) })
            item(headlineContent = { Text(stringResource(R.string.assistant_memory_page_stat_episodes)) }, supportingContent = { Text(stringResource(R.string.assistant_memory_page_stat_episodes_desc, stats.episodeCount, stats.unlearnedCount)) })
            item(headlineContent = { Text(stringResource(R.string.assistant_memory_page_stat_docs)) }, supportingContent = { Text(stringResource(R.string.assistant_memory_page_stat_docs_desc, stats.docsCount)) })
            item(headlineContent = { Text(stringResource(R.string.assistant_memory_page_stat_sessions)) }, supportingContent = { Text(stringResource(R.string.assistant_memory_page_stat_sessions_desc, stats.sessionCount)) })
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CustomColors.cardColorsOnSurfaceContainer,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.assistant_memory_page_summary_body), style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = {
                        draft = l1Text
                        editing = true
                    }) { Text(stringResource(R.string.edit)) }
                }
                Text(
                    text = l1Text,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 12,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    if (editing) {
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(stringResource(R.string.assistant_memory_page_edit_summary)) },
            text = {
                TextField(
                    value = draft,
                    onValueChange = { draft = it },
                    minLines = 8,
                    maxLines = 16,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onEditL1(draft)
                    editing = false
                }) { Text(stringResource(R.string.assistant_page_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { editing = false }) { Text(stringResource(R.string.assistant_page_cancel)) }
            },
        )
    }
}

private typealias AssistantMemoryEngineStats = me.rerere.myagent.data.memory.AssistantMemoryStore.Stats

@Composable
private fun MemoryEpisodesTab(episodes: List<EpisodeSegment>) {
    if (episodes.isEmpty()) {
        EmptyHint(text = "暂无原话流段落；对话结束后自动落段")
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        items(episodes, key = { it.id }) { e ->
            Card(modifier = Modifier.fillMaxWidth(), colors = CustomColors.cardColorsOnSurfaceContainer) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = fmtTime(e.startTs) + " · " + fmtTime(e.endTs) + " · " + e.turns + " 回合",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = e.title.ifBlank { e.firstQuery.take(60) },
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (e.firstQuery.isNotBlank()) {
                        Text(
                            text = "问: " + e.firstQuery.take(120),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (e.replyExcerpt.isNotBlank()) {
                        Text(
                            text = "答: " + e.replyExcerpt.take(160),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 3, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (e.gist.isNotBlank()) {
                        Text(
                            text = "要点: " + e.gist,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryDocsTab(
    docs: List<Pair<String, Long>>,
    onDelete: (String) -> Unit,
) {
    if (docs.isEmpty()) {
        EmptyHint(text = "暂无知识文档；模型可用 memory_write 写入")
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        items(docs, key = { it.first }) { (name, size) ->
            Card(modifier = Modifier.fillMaxWidth(), colors = CustomColors.cardColorsOnSurfaceContainer) {
                Row(
                    Modifier.padding(12.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "$size 字节",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { onDelete(name) }) {
                        Icon(HugeIcons.Delete01, contentDescription = stringResource(R.string.assistant_page_delete))
                    }
                }
            }
        }
    }
}

@Composable
private fun MemorySnapshotsTab(
    snapshots: List<MemorySnapshot.SnapshotInfo>,
    onRestore: (MemorySnapshot.SnapshotInfo) -> Unit,
) {
    if (snapshots.isEmpty()) {
        EmptyHint(text = "暂无快照；归纳摘要前自动创建")
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        items(snapshots, key = { it.timestamp }) { s ->
            Card(modifier = Modifier.fillMaxWidth(), colors = CustomColors.cardColorsOnSurfaceContainer) {
                Row(
                    Modifier.padding(12.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(fmtTime(s.timestamp), style = MaterialTheme.typography.titleSmall)
                        Text(
                            "manifest ${s.fileCount} 字节",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { onRestore(s) }) { Text(stringResource(R.string.assistant_memory_page_restore)) }
                }
            }
        }
    }
}

@Composable
private fun MemorySettingsSection(
    assistant: me.rerere.myagent.data.model.Assistant,
    providers: List<me.rerere.ai.provider.ProviderSetting>,
    onUpdateAssistant: (me.rerere.myagent.data.model.Assistant) -> Unit,
) {
    var l1Dialog by remember { mutableStateOf(false) }
    var snapDialog by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CardGroup {
            item(
                headlineContent = { Text(stringResource(R.string.assistant_page_memory)) },
                supportingContent = { Text(stringResource(R.string.memory_engine_enable_desc)) },
                trailingContent = {
                    Switch(
                        checked = assistant.enableMemory,
                        onCheckedChange = { onUpdateAssistant(assistant.copy(enableMemory = it)) },
                    )
                },
            )
            item(
                headlineContent = { Text(stringResource(R.string.assistant_page_global_memory)) },
                supportingContent = { Text(stringResource(R.string.assistant_page_global_memory_desc)) },
                trailingContent = {
                    Switch(
                        checked = assistant.useGlobalMemory,
                        onCheckedChange = { onUpdateAssistant(assistant.copy(useGlobalMemory = it)) },
                        enabled = assistant.enableMemory,
                    )
                },
            )
            item(
                headlineContent = { Text(stringResource(R.string.assistant_memory_page_scope_shared)) },
                supportingContent = {
                    Text(stringResource(R.string.assistant_memory_page_shared_desc))
                },
                trailingContent = {
                    Switch(
                        checked = assistant.useSharedMemory,
                        onCheckedChange = { onUpdateAssistant(assistant.copy(useSharedMemory = it)) },
                        enabled = assistant.enableMemory && !assistant.useGlobalMemory,
                    )
                },
            )
        }
        if (assistant.enableMemory) {
            CardGroup {
                // P6 · memory 模型角色（ModelSelector 与 chatModel 同组件；null=跟随全局）
                item(
                    headlineContent = { Text(stringResource(R.string.memory_engine_model_title)) },
                    supportingContent = {
                        Column {
                            Text(stringResource(R.string.memory_engine_model_desc))
                            ModelSelector(
                                modelId = assistant.memoryModelId,
                                providers = providers,
                                type = ModelType.CHAT,
                                onSelect = { onUpdateAssistant(assistant.copy(memoryModelId = it.id)) },
                            )
                        }
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.memory_engine_autolearn_switch)) },
                    supportingContent = { Text(stringResource(R.string.memory_engine_autolearn_desc)) },
                    trailingContent = {
                        Switch(
                            checked = assistant.autoLearnEnabled,
                            onCheckedChange = { onUpdateAssistant(assistant.copy(autoLearnEnabled = it)) },
                        )
                    },
                )
            }
            CardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.memory_engine_l1_limit)) },
                    supportingContent = { Text(stringResource(R.string.memory_engine_l1_limit_desc)) },
                    trailingContent = { Text(assistant.memoryL1MaxChars.toString()) },
                    onClick = { l1Dialog = true },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.memory_engine_snapshot_keep)) },
                    supportingContent = { Text(stringResource(R.string.memory_engine_snapshot_keep_desc)) },
                    trailingContent = { Text(assistant.memorySnapshotKeep.toString()) },
                    onClick = { snapDialog = true },
                )
            }
            CardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.memory_engine_ccr_switch)) },
                    supportingContent = { Text(stringResource(R.string.memory_engine_ccr_desc)) },
                    trailingContent = {
                        Switch(
                            checked = assistant.memoryCcrEnabled,
                            onCheckedChange = { onUpdateAssistant(assistant.copy(memoryCcrEnabled = it)) },
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.memory_engine_boundary_title)) },
                    supportingContent = { Text(stringResource(R.string.memory_engine_boundary_desc)) },
                )
            }
        }
    }

    if (l1Dialog) {
        NumberEditDialog(
            title = stringResource(R.string.memory_engine_l1_limit),
            initial = assistant.memoryL1MaxChars,
            min = 500, max = 8000,
            onConfirm = { onUpdateAssistant(assistant.copy(memoryL1MaxChars = it)) },
            onDismiss = { l1Dialog = false },
        )
    }
    if (snapDialog) {
        NumberEditDialog(
            title = stringResource(R.string.memory_engine_snapshot_keep),
            initial = assistant.memorySnapshotKeep,
            min = 1, max = 50,
            onConfirm = { onUpdateAssistant(assistant.copy(memorySnapshotKeep = it)) },
            onDismiss = { snapDialog = false },
        )
    }
}

@Composable
private fun MemoryBehaviorsTab(
    behaviors: List<me.rerere.myagent.data.behavior.BehaviorHit>,
    onDelete: (me.rerere.myagent.data.behavior.BehaviorHit) -> Unit,
    onClear: () -> Unit,
) {
    var confirmClear by remember { mutableStateOf(false) }

    if (behaviors.isEmpty()) {
        EmptyHint(stringResource(R.string.memory_behavior_empty))
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.memory_behavior_count, behaviors.size),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { confirmClear = true }) {
                Text(stringResource(R.string.memory_behavior_clear))
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(
                items = behaviors,
                key = { "${it.scope}:${it.event.id}" },
            ) { hit ->
                val shared = hit.scope == me.rerere.myagent.data.memory.AssistantMemoryStore.GLOBAL_SCOPE_ID
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = me.rerere.myagent.data.behavior.BehaviorPrompt.line(hit.event),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (hit.event.ok) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                        if (hit.event.detail.isNotBlank()) {
                            Text(
                                text = hit.event.detail,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (shared) {
                            Text(
                                text = "shared",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    IconButton(onClick = { onDelete(hit) }) {
                        Icon(
                            imageVector = HugeIcons.Delete01,
                            contentDescription = stringResource(R.string.memory_behavior_delete),
                        )
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.memory_behavior_clear)) },
            text = { Text(stringResource(R.string.memory_behavior_clear_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        onClear()
                    }
                ) { Text(stringResource(R.string.memory_behavior_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun NumberEditDialog(
    title: String,
    initial: Int,
    min: Int,
    max: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(initial.toString()) }
    val value = text.toIntOrNull()?.takeIf { it in min..max }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            TextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                isError = value == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                supportingText = { Text("$min - $max") },
            )
        },
        confirmButton = {
            TextButton(enabled = value != null, onClick = { value?.let(onConfirm); onDismiss() }) {
                Text(stringResource(R.string.assistant_page_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.assistant_page_cancel)) }
        },
    )
}

@Composable
private fun EmptyHint(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun fmtTime(ts: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ts))

/**
 * 技能笔记 Tab：模型自己写的「怎么做」。
 *
 * 与知识库（L3 文档）的区别在按钮上：这里是生命周期操作（验证/废弃/升级），
 * 因为它本来就会随时间变旧，需要人来按最后一下。
 */
@Composable
private fun MemoryNotesTab(
    notes: List<SkillNote>,
    onSave: (SkillNote) -> Unit,
    onFeedback: (SkillNote, Boolean) -> Unit,
    onDeprecate: (SkillNote) -> Unit,
    onPromote: (SkillNote) -> Unit,
    onDelete: (SkillNote) -> Unit,
) {
    var editing by remember { mutableStateOf<SkillNote?>(null) }
    var creating by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "技能笔记（${notes.size}）：置信度靠使用反馈与时间衰减自己走",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { creating = true }) { Text(stringResource(R.string.assistant_memory_page_new)) }
        }
        if (notes.isEmpty()) {
            EmptyHint(text = "暂无笔记；模型用 skill_note(action=\"write\") 写，或在这里手动新建")
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(notes, key = { it.id }) { note ->
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable { editing = note },
                        colors = CustomColors.cardColorsOnSurfaceContainer,
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(note.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                Text(
                                    statusLabel(note.status),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = statusColor(note.status),
                                )
                            }
                            Text(
                                "conf ${note.confidence} · 用过 ${note.uses} 次（成功 ${note.wins}）· ${note.id}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (note.trigger.isNotBlank()) {
                                Text(
                                    "何时用：${note.trigger}",
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                                TextButton(onClick = { onFeedback(note, true) }) { Text(stringResource(R.string.assistant_memory_page_note_verify)) }
                                TextButton(onClick = { onFeedback(note, false) }) { Text(stringResource(R.string.assistant_memory_page_note_fail)) }
                                TextButton(onClick = { onPromote(note) }) { Text(stringResource(R.string.assistant_memory_page_note_promote)) }
                                TextButton(onClick = { onDeprecate(note) }) { Text(stringResource(R.string.assistant_memory_page_note_deprecate)) }
                                TextButton(onClick = { onDelete(note) }) { Text(stringResource(R.string.delete)) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (creating) {
        NoteEditDialog(
            initial = null,
            onDismiss = { creating = false },
            onConfirm = { created ->
                creating = false
                onSave(created)
            },
        )
    }
    editing?.let { note ->
        NoteEditDialog(
            initial = note,
            onDismiss = { editing = null },
            onConfirm = { updated ->
                editing = null
                onSave(updated)
            },
        )
    }
}

@Composable
private fun NoteEditDialog(
    initial: SkillNote?,
    onDismiss: () -> Unit,
    onConfirm: (SkillNote) -> Unit,
) {
    var title by remember(initial) { mutableStateOf(initial?.title.orEmpty()) }
    var trigger by remember(initial) { mutableStateOf(initial?.trigger.orEmpty()) }
    var body by remember(initial) { mutableStateOf(initial?.body.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建技能笔记" else "编辑技能笔记") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.assistant_memory_page_note_title_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextField(
                    value = trigger,
                    onValueChange = { trigger = it },
                    label = { Text(stringResource(R.string.assistant_memory_page_note_when_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextField(
                    value = body,
                    onValueChange = { body = it },
                    label = { Text(stringResource(R.string.assistant_memory_page_note_steps_label)) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = title.isNotBlank() && trigger.isNotBlank() && body.isNotBlank(),
                onClick = {
                    val now = System.currentTimeMillis()
                    val next = if (initial == null) {
                        SkillNoteRules.newNote(title, trigger, body, now)
                    } else {
                        initial.copy(title = title.trim(), trigger = trigger.trim(), body = body.trim(), updatedAt = now)
                    }
                    onConfirm(next)
                },
            ) { Text(stringResource(R.string.assistant_memory_page_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun statusLabel(status: NoteStatus): String = when (status) {
    NoteStatus.DRAFT -> "草稿"
    NoteStatus.ACTIVE -> "可用"
    NoteStatus.VERIFIED -> "已验证"
    NoteStatus.DEPRECATED -> "已废弃"
}

@Composable
private fun statusColor(status: NoteStatus) = when (status) {
    NoteStatus.DRAFT -> MaterialTheme.colorScheme.onSurfaceVariant
    NoteStatus.ACTIVE -> MaterialTheme.colorScheme.primary
    NoteStatus.VERIFIED -> MaterialTheme.colorScheme.tertiary
    NoteStatus.DEPRECATED -> MaterialTheme.colorScheme.error
}
