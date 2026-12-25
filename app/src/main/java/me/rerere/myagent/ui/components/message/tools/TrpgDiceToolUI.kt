package me.rerere.myagent.ui.components.message.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.trpg.TrpgOutcome
import me.rerere.myagent.data.trpg.TrpgRoll
import me.rerere.myagent.data.trpg.TrpgSystem
import me.rerere.myagent.data.trpg.parseTrpgRoll

/**
 * `trpg_dice` 的卡片渲染。
 *
 * 骰子是这个 app 里唯一「数值不可争辩」的环节：结果必须一眼看到、且必须显示成功等级，
 * 否则模型在叙述里改写点数时用户没有对照物。所以它在正文流里内联显示（见
 * `INLINE_BODY_TOOL_NAMES`），而不是折进「思考过程」。
 *
 * 解析放在 UI 侧（[parseTrpgRoll]），不改插件输出格式——那段文本是给模型读的，
 * 格式化会同时影响 40 条掷骰日志与提示词里的引用行约定。
 */
object TrpgDiceToolUI : ToolUIRenderer {
    override val toolName: String = "trpg_dice"

    @Composable
    override fun title(context: ToolUIContext): String {
        val roll = remember(context.tool) { trpgRollOf(context.tool) }
        return roll?.label?.takeIf { it.isNotBlank() }?.let { "掷骰 · $it" } ?: "掷骰"
    }

    override fun hasSummary(context: ToolUIContext): Boolean = true

    @Composable
    override fun Summary(context: ToolUIContext) {
        val roll = remember(context.tool) { trpgRollOf(context.tool) }
        val modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 4.dp)
        if (roll == null) {
            // 插件报错/升级改了格式时，宁可把原文摆出来，也不要在正文流里显示空白。
            TrpgRawOutput(text = trpgOutputText(context.tool), modifier = modifier)
        } else {
            TrpgDiceCard(roll = roll, modifier = modifier)
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val roll = remember(context.tool) { trpgRollOf(context.tool) }
        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (roll != null) {
                TrpgDiceCard(roll = roll, modifier = Modifier.fillMaxWidth())
            }
            SelectionContainer {
                Text(
                    text = trpgOutputText(context.tool),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

internal fun trpgOutputText(tool: UIMessagePart.Tool): String =
    tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

internal fun trpgRollOf(tool: UIMessagePart.Tool): TrpgRoll? =
    if (!tool.isExecuted) null else parseTrpgRoll(trpgOutputText(tool))

@Composable
internal fun TrpgDiceCard(roll: TrpgRoll, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val accent = trpgOutcomeColor(roll.outcome)
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(colors.surfaceVariant.copy(alpha = 0.22f))
            .border(1.dp, accent.copy(alpha = 0.35f), shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = buildString {
                    append(roll.system.displayName())
                    roll.label?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                },
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            roll.target?.let { TrpgTargetChip("目标 $it") }
            roll.dc?.let { TrpgTargetChip("DC $it") }
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = roll.roll?.toString() ?: "—",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
            roll.total?.takeIf { it != roll.roll }?.let {
                Text(
                    text = " → $it",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(10.dp))
            roll.outcomeText?.takeIf { it.isNotBlank() }?.let { TrpgOutcomeBadge(it, accent) }
        }
        roll.detail?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun TrpgTargetChip(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun TrpgOutcomeBadge(text: String, accent: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = accent,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(accent.copy(alpha = 0.14f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@Composable
private fun TrpgRawOutput(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.ifBlank { "（掷骰没有输出）" },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontFamily = FontFamily.Monospace,
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.18f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    )
}

private fun TrpgSystem.displayName(): String = when (this) {
    TrpgSystem.COC7E -> "CoC 7e"
    TrpgSystem.DND5E -> "DnD 5e"
    TrpgSystem.GENERIC -> "掷骰"
}

/**
 * 成功等级配色。大成功/极难/困难都是「比预期好」，用第三色；普通成功用主色；
 * 失败退回中性色（它不是错误）；大失败才是真正的错误色。
 */
@Composable
private fun trpgOutcomeColor(outcome: TrpgOutcome): Color {
    val colors = MaterialTheme.colorScheme
    return when (outcome) {
        TrpgOutcome.CRITICAL_SUCCESS,
        TrpgOutcome.EXTREME_SUCCESS,
        TrpgOutcome.HARD_SUCCESS -> colors.tertiary

        TrpgOutcome.SUCCESS -> colors.primary
        TrpgOutcome.FAILURE -> colors.onSurfaceVariant
        TrpgOutcome.FUMBLE -> colors.error
        TrpgOutcome.UNKNOWN -> colors.outline
    }
}
