package me.rerere.myagent.ui.pages.setting.embedding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import me.rerere.llamacpp.EmbeddingFocus
import me.rerere.llamacpp.EmbeddingTier
import me.rerere.llamacpp.LlamaCppEmbeddingCatalog
import me.rerere.myagent.R
import me.rerere.myagent.data.vector.EmbeddingDeviceProbe
import me.rerere.myagent.data.vector.EmbeddingModelFiles
import me.rerere.myagent.data.vector.EmbeddingTierRules
import me.rerere.myagent.ui.components.nav.BackButton
import org.koin.androidx.compose.koinViewModel

/**
 * 「向量索引模型」页。
 *
 * 一个很小的本地模型，只把文字压成向量。它有两个落点：记忆检索的稠密召回（与 BM25 按
 * 名次融合，集合 memory:&lt;scope&gt;），以及 `vector_*` 工具（算向量 / 建向量库 / 语义检索文件，
 * 后者把向量落在 /app-db 的 vector_chunk 表）。它不写东西、不对话、不上传内容；装不上或
 * 载入失败时各调用方都退回字面检索，记忆功能不会因此不可用。
 *
 * 下载状态的三种「看着像卡住其实不是」在这里都分开表达了：percent 为 null（服务器没给
 * Content-Length）、速度为 0（真的没在收）、retry 行（正在换 host 并说明原因）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingEmbeddingPage(vm: EmbeddingModelViewModel = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle(initialValue = null)
    val download by vm.download.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val installed by vm.installed.collectAsStateWithLifecycle()
    val installedBytes by vm.installedBytes.collectAsStateWithLifecycle()
    val library by vm.vectorLibrary.collectAsStateWithLifecycle()
    val vectorBusy by vm.vectorBusy.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    val context = LocalContext.current
    val facts = remember { EmbeddingDeviceProbe.facts(context) }
    val recommended = remember(facts) { EmbeddingTierRules.recommendedSlot(facts) }
    val current = settings?.embeddingModelFile.orEmpty()
    // 「自动」= 没手动选过，引擎在已安装的文件里按目录表顺序挑一个。能被算出来的前提是
    // 文件真的在磁盘上：推荐项只是一个下载建议，它不构成可用的模型。
    val activeModel = EmbeddingModelFiles.pick(installed, current)
    // 远程候选随设置变：用户在别处加了 provider / 模型，这里万次进页就能选到。
    val remotes = remember(settings) { vm.remoteOffers() }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_page_embedding)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.setting_embedding_page_subtitle), style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = when {
                                    current.isNotBlank() && current == activeModel -> current
                                    activeModel != null -> "自动：$activeModel"
                                    else -> "还没装模型：向量工具不可用，记忆检索退回字面命中"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings?.embeddingEnabled == true,
                            onCheckedChange = { enabled ->
                                vm.setEnabled(enabled)
                            },
                            // 本地文件或远程 provider 任一存在就能开；推荐项只是一个下载建议。
                            enabled = installed.isNotEmpty() || remotes.isNotEmpty(),
                        )
                    }
                }
            }

            item {
                VectorLibraryCard(
                    library = library,
                    currentModel = activeModel,
                    busy = vectorBusy,
                    onClearCollection = vm::clearVectorCollection,
                    onClearAll = vm::clearAllVectors,
                    onRefresh = vm::refreshVectorLibrary,
                )
            }

            if (download != null) {
                item { DownloadCard(download!!, onCancel = vm::cancel, onRetry = vm::retryLast) }
            }

            if (download == null) {
                recommended?.let { slot ->
                    item {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                            ),
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    "这台机器的推荐：${slot.entry.displayName}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    "${tierLabel(slot.tier)} · ${focusLabel(slot.focus)} · "
                                        + "${formatBytes(slot.entry.sizeBytes)} · 需要约 ${slot.entry.minMemGb} GB 内存",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Button(
                                    onClick = { vm.download(slot.entry) },
                                    modifier = Modifier.padding(top = 4.dp),
                                ) { Text(if (current == slot.entry.file) "重新下载" else "下载这个") }
                            }
                        }
                    }
                }
            }

            error?.let { message ->
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.setting_embedding_page_download_failed), style = MaterialTheme.typography.titleSmall)
                            Text(message, style = MaterialTheme.typography.bodySmall)
                            Text(
                                "已重试多次并交替尝试 hf-mirror.com 镜像。仍然失败通常是网络不通、"
                                    + "仓库需要授权，或手机剩余空间不足。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = vm::clearError) { Text(stringResource(R.string.setting_embedding_page_got_it)) }
                        }
                    }
                }
            }

            item {
                SectionTitle("已装", if (installed.isEmpty()) "" else "共 ${formatBytes(installedBytes)}")
            }
            if (installed.isEmpty()) {
                item {
                    Text(
                        "还没有装过向量模型。下面按档位列了可选的文件，下载完会自动选用并打开开关。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // 两段的 key 共用一个 LazyColumn 的键空间：已装段的文件名与下方「可选模型」
            // 段的 catalog 文件名必然重名（装过的模型就在 catalog 里），裸用文件名会抛
            // IllegalArgumentException: Key "x.gguf" was already used. 前缀是唯一性来源。
            items(installed, key = { "installed:$it" }) { fileName ->
                val selected = fileName == current
                Card {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(fileName, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                buildString {
                                    LlamaCppEmbeddingCatalog.ENTRIES.firstOrNull { it.file == fileName }
                                        ?.let { append("${it.dim} 维 · ${it.pooling} · ") }
                                    append(if (selected) "当前使用中" else "点右侧选用")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!selected) {
                            TextButton(onClick = { vm.select(fileName) }) { Text(stringResource(R.string.setting_embedding_page_select)) }
                            TextButton(onClick = { vm.delete(fileName) }) { Text(stringResource(R.string.delete)) }
                        } else {
                            TextButton(onClick = { vm.delete(fileName) }) {
                                Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            if (remotes.isNotEmpty()) {
                item { SectionTitle("远程 provider", "走 OpenAI 兼容端点，手机不占内存") }
                items(remotes, key = { "remote:${it.modelId}" }) { offer ->
                    val value = EmbeddingModelFiles.REMOTE_PREFIX + offer.modelId
                    val selected = current == value
                    Card {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(offer.modelId, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    if (selected) "当前使用中 · ${offer.baseUrl}" else offer.baseUrl,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (!selected) {
                                TextButton(onClick = { vm.select(value) }) { Text(stringResource(R.string.setting_embedding_page_select)) }
                            }
                        }
                    }
                }
            }

            item { SectionTitle("可选模型", "按体积分档，越大越准也越慢") }

            items(
                LlamaCppEmbeddingCatalog.ENTRIES.sortedBy { it.sizeBytes },
                key = { "offer:${it.file}" },
            ) { entry ->
                val already = installed.contains(entry.file)
                Card {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(entry.displayName, style = MaterialTheme.typography.bodyMedium)
                                if (recommended?.entry?.file == entry.file) {
                                    Text(
                                        "  推荐",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            Text(
                                "${entry.dim} 维 · ${entry.pooling} · ${formatBytes(entry.sizeBytes)}"
                                    + " · 内存约 ${entry.minMemGb} GB",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                tierHint(entry.sizeBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (already) {
                            Text(
                                "已装",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        } else {
                            Button(
                                onClick = { vm.download(entry) },
                                enabled = download == null,
                            ) { Text(stringResource(R.string.setting_embedding_page_download)) }
                        }
                    }
                }
            }

            item { SectionTitle("它是怎么用的", "") }
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ProseBlock(
                            "它能做什么",
                            "装上之后有三个能力：① 模型可以直接给任意一段文字算向量"
                                + "（vector_embed）；② 把文件建进向量库（vector_index，稠密向量 +"
                                + " markdown 结构切块，落在 /app-db 的 vector_chunk 表）；③ 按「意思」"
                                + "检索文件（vector_search）——问「她手腕上的东西」能找回写着「腕环」"
                                + "的那段，字面检索找不回。",
                        )
                        ProseBlock(
                            "记忆检索也会变好",
                            "记忆块和工作区文件放在同一张向量库里（集合名前缀 memory:），"
                                + "memory_recall 现在是两条路各出候选再按名次融合：稠密向量召回"
                                + "（换种说法也找得到）+ BM25。第一次回忆时记忆会分批自动建库，"
                                + "之后增量更新。关掉开关则两边都退回字面检索。",
                        )
                        ProseBlock(
                            "不装会怎样",
                            "一切照常，只是检索更依赖你原话的措辞。文件坏了、载入失败也一样："
                                + "自动退回字面检索，记忆功能不会因此不可用。",
                        )
                        ProseBlock(
                            "怎么选",
                            "内存紧、只想快：挑 15–200 MB 那一档。8 GB 以上、想要准：中间或最大的"
                                + "那档，检索时慢一点。不确定就按上面「这台机器的推荐」来。",
                        )
                        ProseBlock(
                            "存在哪",
                            "模型放本机 files/local-models，不联网推理；第一次检索时载入，"
                                + "闲置会被系统回收。下载走 huggingface.co，失败会自动重试并"
                                + "尝试 hf-mirror.com 镜像。",
                        )
                    }
                }
            }
        }
    }
}

/**
 * 向量库现状：编码器状态 + 每个集合的块数/来源/维度/模型 + 清理入口。
 *
 * 「维度/模型」不是装饰：换模型之后旧行还在（删不删是用户的决定），但已经不参与新查询的
 * 排序。把这份差额显式摆出来，比让用户以为「库空了」要好。
 */
@Composable
private fun VectorLibraryCard(
    library: EmbeddingModelViewModel.VectorLibrary?,
    currentModel: String?,
    busy: Boolean,
    onClearCollection: (String) -> Unit,
    onClearAll: () -> Unit,
    onRefresh: () -> Unit,
) {
    var confirmClearAll by remember { mutableStateOf(false) }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.setting_embedding_page_vector_store), style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = library?.let { "共 ${it.totalChunks} 块 · ${it.totalSources} 个来源" }
                            ?: "读取中…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onRefresh, enabled = !busy) { Text(stringResource(R.string.setting_embedding_page_refresh)) }
            }
            library?.let { lib ->
                Text(
                    "编码器：${lib.status}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (lib.currentModel == null) {
                    Text(
                        "当前模型没有装好，向量工具会拒绝执行；记忆检索退回字面命中。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (lib.currentModel != currentModel) {
                    Text(
                        "当前编码器：${lib.currentModel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (lib.collections.isEmpty()) {
                    Text(
                        "还没有索引任何内容。让模型用 vector_index 把文件或文本建进向量库，"
                            + "再让 vector_search 做语义检索；记忆会在第一次 memory_recall 时"
                            + "自动同步进来。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    lib.collections.forEach { stats ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = if (stats.name.startsWith("memory:")) {
                                        "记忆 · " + stats.name.removePrefix("memory:")
                                    } else {
                                        stats.name
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = "${stats.chunks} 块 · ${stats.sources} 个来源 · "
                                        + (if (stats.minDim == stats.maxDim) "${stats.minDim} 维"
                                        else "${stats.minDim}–${stats.maxDim} 维")
                                        + " · ${stats.model}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { onClearCollection(stats.name) }, enabled = !busy) {
                                Text(stringResource(R.string.setting_embedding_page_clear), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    if (busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        TextButton(onClick = { confirmClearAll = true }) {
                            Text(stringResource(R.string.setting_embedding_page_clear_all), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
    if (confirmClearAll) {
        AlertDialog(
            onDismissRequest = { confirmClearAll = false },
            title = { Text(stringResource(R.string.setting_embedding_page_clear_all_title)) },
            text = { Text(stringResource(R.string.setting_embedding_page_clear_all_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearAll = false
                        onClearAll()
                    },
                ) { Text(stringResource(R.string.setting_embedding_page_clear), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearAll = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun DownloadCard(
    download: EmbeddingModelViewModel.Download,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.setting_embedding_page_downloading, download.fileName), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        buildString {
                            download.percent?.let { append("$it% · ") }
                            append(formatBytes(download.bytesRead))
                            download.totalBytes?.let { append(" / ${formatBytes(it)}") }
                            if (download.bytesPerSecond > 0) {
                                append(" · ${formatBytes(download.bytesPerSecond)}/s")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (download.retry == null) {
                    TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
                } else {
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.setting_embedding_page_retry)) }
                }
            }
            val percent = download.percent
            if (percent == null) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(
                    progress = { percent / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            download.retry?.let { retry ->
                Text(
                    "第 ${retry.attempt}/${retry.maxAttempts} 次，改试 ${retry.host}：${retry.reason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (download.bytesPerSecond == 0L && download.retry == null) {
                Text(
                    "还没有收到数据。超过 45 秒没有进展会自动换下一个地址。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String, trailing: String) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        if (trailing.isNotBlank()) {
            Text(
                trailing,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ProseBlock(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(
            body,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun tierLabel(tier: EmbeddingTier): String = when (tier) {
    EmbeddingTier.LIGHT -> "轻量档"
    EmbeddingTier.STANDARD -> "标准档"
    EmbeddingTier.TOP -> "最强档"
}

private fun focusLabel(focus: EmbeddingFocus): String = when (focus) {
    EmbeddingFocus.CHINESE -> "中文向"
    EmbeddingFocus.MULTILINGUAL -> "多语言向"
}

/** 按体积给一句「这档适合谁」，比只报 MB 数有用。 */
private fun tierHint(sizeBytes: Long): String = when {
    sizeBytes >= 700L shl 20 -> "最准的一档：检索时明显更慢，内存吃紧的机型别选"
    sizeBytes >= 400L shl 20 -> "准且稳：8 GB 以上机型推荐"
    sizeBytes >= 200L shl 20 -> "均衡：精度与速度折中"
    else -> "轻量：最快最省内存，精度略差；6 GB 机型首选"
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024 / 1024)
    bytes >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", bytes / 1024.0 / 1024)
    else -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
}
