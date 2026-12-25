package me.rerere.myagent.ui.pages.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.myagent.R
import me.rerere.myagent.data.model.Assistant
import kotlin.uuid.Uuid

/**
 * 同桌/群聊的参与者选择。
 *
 * 只列「其它助手」——会话主助手（`conversation.assistantId`）永远是第一个参与者，
 * 它的模型/人设由会话自己决定，不能再被选进列表里造成重复。
 *
 * 确认后写回 [Conversation.participantIds]；空集就是单助手会话。发言顺序不在这里设置：
 * 由 `GroupChatCoordinator` 按「@指定 → 轮转」决定。
 */
@Composable
fun GroupChatParticipantsDialog(
    assistants: List<Assistant>,
    primaryAssistantId: Uuid,
    selectedIds: List<Uuid>,
    onDismiss: () -> Unit,
    onConfirm: (List<Uuid>) -> Unit,
) {
    val candidates = remember(assistants, primaryAssistantId) {
        assistants.filter { it.id != primaryAssistantId }
    }
    var checked by remember(selectedIds) {
        mutableStateOf(selectedIds.filter { id -> candidates.any { it.id == id } }.toSet())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_group_participants_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.chat_group_participants_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (candidates.isEmpty()) {
                    Text(
                        text = stringResource(R.string.chat_group_participants_empty),
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                    ) {
                        items(candidates, key = { it.id }) { assistant ->
                            val isChecked = assistant.id in checked
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        checked = if (isChecked) {
                                            checked - assistant.id
                                        } else {
                                            checked + assistant.id
                                        }
                                    }
                                    .padding(vertical = 2.dp),
                            ) {
                                Checkbox(
                                    checked = isChecked,
                                    onCheckedChange = { next ->
                                        checked = if (next) checked + assistant.id else checked - assistant.id
                                    },
                                )
                                Column(modifier = Modifier.padding(start = 4.dp)) {
                                    Text(
                                        text = assistant.name.ifBlank {
                                            stringResource(R.string.chat_group_participants_unnamed)
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(candidates.map { it.id }.filter { it in checked }) }) {
                Text(stringResource(R.string.chat_page_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
