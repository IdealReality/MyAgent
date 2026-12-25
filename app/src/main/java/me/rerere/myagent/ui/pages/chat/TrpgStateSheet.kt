package me.rerere.myagent.ui.pages.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowReloadHorizontal
import me.rerere.myagent.R
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.data.trpg.TrpgBar
import me.rerere.myagent.data.trpg.TrpgClock
import me.rerere.myagent.data.trpg.TrpgRollEntry
import me.rerere.myagent.data.trpg.TrpgScene
import me.rerere.myagent.data.trpg.TrpgSheet
import me.rerere.myagent.data.trpg.TrpgSnapshot
import me.rerere.myagent.data.trpg.TrpgStateReader
import me.rerere.myagent.plugin.PluginKvScope

/**
 * 跑团状态只读面板：场景 / 钟 / 角色卡 / 最近掷骰，全部来自插件写下的 `.kv/trpg.json`。
 *
 * 只读是有意的：写路径只有 `trpg_sheet` / `trpg_scene` 两个工具，面板再加一条写通道会让
 * 「卡片是唯一事实」这条纪律出现两个作者。面板的后缀文案也把这件事说明白。
 */
@Composable
fun TrpgStateSheet(
    assistant: Assistant,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    var reloadKey by remember { mutableIntStateOf(0) }
    val namespace = remember(assistant.id) { PluginKvScope.assistant(assistant.id) }
    val filesDir = context.filesDir

    // 读盘与 JSON 解析放 IO 线程：这是打开面板的第一帧，同步读文件会在慢存储/大快照上
    // 直接卡住一帧（此前用 remember 就发生在组合期，等于主线程 IO）。首帧先画标题与说明，
    // 数据到了再填；点刷新时保留上一次的快照，不闪回空态。
    var snapshot by remember(assistant.id) { mutableStateOf<TrpgSnapshot?>(null) }
    var loadedOnce by remember(assistant.id) { mutableStateOf(false) }
    LaunchedEffect(namespace, reloadKey) {
        val next = withContext(Dispatchers.IO) {
            TrpgStateReader.read(filesDir = filesDir, namespace = namespace)
        }
        snapshot = next
        loadedOnce = true
    }

    ModalBottomSheet(onDismissRequest = onDismissRequest) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .padding(horizontal = 16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.trpg_sheet_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { reloadKey++ }) {
                    Icon(
                        HugeIcons.ArrowReloadHorizontal,
                        contentDescription = stringResource(R.string.trpg_sheet_refresh),
                    )
                }
            }
            Text(
                text = if (assistant.trpgStateInjection) {
                    stringResource(R.string.trpg_sheet_readonly_note)
                } else {
                    stringResource(R.string.trpg_sheet_disabled_note)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))

            val current = snapshot
            if (current == null && !loadedOnce) {
                Text(
                    text = stringResource(R.string.trpg_sheet_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 40.dp),
                )
                return@Column
            }
            if (current == null || current.isEmpty) {
                EmptyTrpgState()
                return@Column
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                current.scene?.let { scene ->
                    item { TrpgSceneBlock(scene) }
                }
                if (current.clocks.isNotEmpty()) {
                    item {
                        SectionTitle(stringResource(R.string.trpg_sheet_section_clocks))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            current.clocks.forEach { ClockRow(it) }
                        }
                    }
                }
                if (current.sheets.isNotEmpty()) {
                    item { SectionTitle(stringResource(R.string.trpg_sheet_section_sheets)) }
                    items(current.sheets) { sheet ->
                        TrpgSheetBlock(sheet)
                    }
                }
                if (current.rolls.isNotEmpty()) {
                    item { SectionTitle(stringResource(R.string.trpg_sheet_section_rolls)) }
                    items(current.rolls.takeLast(6).reversed()) { roll ->
                        RollRow(roll)
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyTrpgState() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            stringResource(R.string.trpg_sheet_empty_title),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            text = stringResource(R.string.trpg_sheet_empty_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
    )
}

@Composable
private fun TrpgSceneBlock(scene: TrpgScene) {
    val sceneSeparator = " · "
    val itemSeparator = stringResource(R.string.trpg_sheet_list_separator)
    val clauseSeparator = stringResource(R.string.trpg_sheet_clause_separator)
    val act = scene.act
    val actText = if (act != null) stringResource(R.string.trpg_sheet_act, act) else null
    val header = buildString {
        scene.campaign?.let { append(it) }
        if (actText != null) {
            if (isNotEmpty()) append(sceneSeparator)
            append(actText)
        }
        scene.location?.let {
            if (isNotEmpty()) append(sceneSeparator)
            append("@$it")
        }
        scene.time?.let {
            if (isNotEmpty()) append(sceneSeparator)
            append(it)
        }
    }
    if (header.isBlank() && scene.npcs.isEmpty() && scene.clues.isEmpty()) return
    SurfaceBlock {
        if (header.isNotBlank()) {
            Text(header, style = MaterialTheme.typography.titleSmall)
        }
        if (scene.npcs.isNotEmpty()) {
            LabeledLine(
                label = stringResource(R.string.trpg_sheet_scene_npcs),
                text = scene.npcs.joinToString(itemSeparator),
            )
        }
        if (scene.clues.isNotEmpty()) {
            LabeledLine(
                label = stringResource(R.string.trpg_sheet_scene_clues),
                text = scene.clues.joinToString(clauseSeparator),
            )
        }
        if (scene.facts.isNotEmpty()) {
            LabeledLine(
                label = stringResource(R.string.trpg_sheet_scene_facts),
                text = scene.facts.takeLast(4).joinToString(clauseSeparator),
            )
        }
    }
}

@Composable
private fun ClockRow(clock: TrpgClock) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = clock.name,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${clock.value}/${clock.max}" +
                    if (clock.isFull) " " + stringResource(R.string.trpg_sheet_clock_full) else "",
                style = MaterialTheme.typography.labelMedium,
                color = if (clock.isFull) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        LinearProgressIndicator(
            progress = { clock.ratio },
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp)),
            color = if (clock.isFull) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun TrpgSheetBlock(sheet: TrpgSheet) {
    val itemSeparator = stringResource(R.string.trpg_sheet_list_separator)
    SurfaceBlock {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = sheet.name,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            sheet.system?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        sheet.hp?.let { BarRow("HP", it, MaterialTheme.colorScheme.primary) }
        sheet.san?.let { BarRow("SAN", it, MaterialTheme.colorScheme.tertiary) }
        sheet.mp?.let { BarRow("MP", it, MaterialTheme.colorScheme.secondary) }
        val luck = sheet.luck
        val luckText = if (luck != null) stringResource(R.string.trpg_sheet_luck, luck) else null
        val statusText = if (sheet.status.isNotEmpty()) {
            stringResource(R.string.trpg_sheet_status, sheet.status.joinToString(itemSeparator))
        } else {
            null
        }
        val itemsText = if (sheet.items.isNotEmpty()) {
            stringResource(R.string.trpg_sheet_items, sheet.items.joinToString(itemSeparator))
        } else {
            null
        }
        listOfNotNull(luckText, statusText, itemsText).forEach { LabeledLine(null, it) }
        if (sheet.skills.isNotEmpty()) {
            LabeledLine(
                label = stringResource(R.string.trpg_sheet_label_skills),
                text = sheet.skills.joinToString("  ") { "${it.first} ${it.second}" },
            )
        }
        if (sheet.attrs.isNotEmpty()) {
            LabeledLine(
                label = stringResource(R.string.trpg_sheet_label_attrs),
                text = sheet.attrs.joinToString("  ") { "${it.first} ${it.second}" },
            )
        }
        sheet.notes?.takeIf { it.isNotBlank() }?.let {
            LabeledLine(label = stringResource(R.string.trpg_sheet_label_notes), text = it)
        }
    }
}

@Composable
private fun BarRow(label: String, bar: TrpgBar, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.width(38.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LinearProgressIndicator(
            progress = { bar.ratio },
            modifier = Modifier
                .weight(1f)
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
            color = color,
        )
        Text(
            text = "${bar.cur}/${bar.max}",
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier
                .width(56.dp)
                .padding(start = 8.dp),
        )
    }
}

@Composable
private fun LabeledLine(label: String?, text: String) {
    Row {
        if (label != null) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(42.dp),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RollRow(roll: TrpgRollEntry) {
    val value = roll.roll ?: roll.total ?: return
    val target = roll.target
    val valueText = if (target != null) {
        // 目标值 + 投出值放进同一条 string，避免在资源里写字尾空格。
        stringResource(R.string.trpg_sheet_roll_target, target, value.toString())
    } else {
        value.toString()
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = roll.label ?: stringResource(R.string.trpg_sheet_roll_default),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = buildString {
                append(valueText)
                roll.level?.let { append(" · $it") }
            },
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SurfaceBlock(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.22f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        content()
    }
}
