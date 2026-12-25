package me.rerere.myagent.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.rerere.myagent.data.trpg.TrpgDialogueBlock
import me.rerere.myagent.ui.components.richtext.MarkdownBlock

/**
 * 跑团消息的「多角色」渲染：旁白走普通 Markdown，`**名字**：台词` 渲染成一个带名字的
 * 小气泡，让一条消息里的多个 NPC 在视觉上分开。
 *
 * 拆块逻辑在 [me.rerere.myagent.data.trpg.splitTrpgDialogue]；这里只负责画。没有台词时
 * 调用方根本不会走到这里（返回 null 就退回普通 Markdown）。
 */
@Composable
fun TrpgDialogue(
    blocks: List<TrpgDialogueBlock>,
    onClickCitation: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEach { block ->
            when (block) {
                is TrpgDialogueBlock.Narration -> MarkdownBlock(
                    content = block.text,
                    onClickCitation = onClickCitation,
                )

                is TrpgDialogueBlock.Line -> NpcSpeechLine(
                    line = block,
                    onClickCitation = onClickCitation,
                )
            }
        }
    }
}

@Composable
private fun NpcSpeechLine(
    line: TrpgDialogueBlock.Line,
    onClickCitation: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = line.speaker,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.tertiary,
        )
        Surface(
            shape = RoundedCornerShape(topStart = 4.dp, topEnd = 12.dp, bottomStart = 12.dp, bottomEnd = 12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        ) {
            Box(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                MarkdownBlock(content = line.text, onClickCitation = onClickCitation)
            }
        }
    }
}
