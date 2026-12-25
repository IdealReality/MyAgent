package me.rerere.myagent.ui.pages.assistant.detail

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.QrCode01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Wrench01
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.g00fy2.quickie.QRResult
import io.github.g00fy2.quickie.ScanQRCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.myagent.R
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.ui.components.ui.AssistantAvatar
import me.rerere.myagent.ui.components.ui.CardGroup
import me.rerere.myagent.ui.components.ui.SettingIcon
import me.rerere.myagent.utils.ImageUtils

/**
 * Web 控制台型助手的专用设置页。
 *
 * 这类助手不是聊天助手：它只是「一台机器的网页入口」，所以提示词、扩展、记忆、
 * 自定义请求、MCP、本地工具这些项对它全部无意义，不该出现在设置里。
 * 这里只留四件事：打开、改名称、改链接、退出该模式。
 */
@Composable
fun AssistantWebConsoleDetailContent(
    assistant: Assistant,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
    onOpenPage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val url = assistant.webConsoleUrl.orEmpty()
    val displayName = assistant.name.ifBlank {
        stringResource(R.string.assistant_page_default_assistant)
    }

    var editingUrl by remember { mutableStateOf(false) }
    var editingName by remember { mutableStateOf(false) }
    var draftUrl by remember { mutableStateOf("") }
    var draftName by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AssistantAvatar(
                assistant = assistant,
                name = displayName,
                modifier = Modifier.size(100.dp),
                // 与基础设定页同一套交互：点头像弹「选择图片 / 选择表情 / 输入链接 / 重置」
                onUpdate = { avatar -> onUpdate { it.copy(avatar = avatar) } },
            )
            Text(
                text = displayName,
                style = MaterialTheme.typography.headlineSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Web 控制台",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        CardGroup(modifier = Modifier.padding(horizontal = 8.dp)) {
            item(
                onClick = { if (url.isNotBlank()) onOpenPage(url) },
                leadingContent = { SettingIcon(HugeIcons.Earth) },
                headlineContent = { Text("打开页面") },
                supportingContent = { Text(url.ifBlank { "尚未设置链接" }) },
                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
            )
            item(
                onClick = {
                    draftName = assistant.name
                    editingName = true
                },
                leadingContent = { SettingIcon(HugeIcons.Settings03) },
                headlineContent = { Text("名称") },
                supportingContent = { Text(displayName) },
                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
            )
            item(
                onClick = {
                    draftUrl = url
                    editingUrl = true
                },
                leadingContent = { SettingIcon(HugeIcons.Wrench01) },
                headlineContent = { Text("外部工具链接") },
                supportingContent = { Text(url.ifBlank { "尚未设置" }) },
                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
            )
            item(
                onClick = { onUpdate { it.copy(webConsoleUrl = null) } },
                leadingContent = { SettingIcon(HugeIcons.ArrowRight01) },
                headlineContent = { Text("退出 Web 助手模式") },
                supportingContent = { Text("清空链接，变回普通聊天助手") },
                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
            )
        }
    }

    if (editingName) {
        AlertDialog(
            onDismissRequest = { editingName = false },
            title = { Text("名称") },
            text = {
                OutlinedTextField(
                    value = draftName,
                    onValueChange = { draftName = it },
                    label = { Text("助手名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onUpdate { it.copy(name = draftName.trim()) }
                    editingName = false
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editingName = false }) { Text("取消") } },
        )
    }

    if (editingUrl) {
        val qrContext = LocalContext.current
        val qrScope = rememberCoroutineScope()
        var qrHint by remember { mutableStateOf<String?>(null) }

        // 只有 http(s) 网址才落进「链接」框；其它文本只提示、不写入。
        fun applyScanned(raw: String?) {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) {
                qrHint = "没认到二维码内容"
                return
            }
            if (!text.startsWith("http://", true) && !text.startsWith("https://", true)) {
                qrHint = "扫到的内容不是网址，未填入"
                return
            }
            draftUrl = text
            // OMP Studio 的配对码是 `<origin>/#pair=<code>`，一次性、60 秒过期：
            // 只提示时效，不去剥 hash —— 页面靠它换 cookie。
            val isPairing = text.contains("#pair=") || text.contains("?pair=")
            qrHint = if (isPairing) "OMP 配对码：保存后立刻打开本助手完成配对，码 60 秒过期" else null
        }

        val scanLauncher = rememberLauncherForActivityResult(ScanQRCode()) { result ->
            when (result) {
                is QRResult.QRSuccess -> applyScanned(result.content.rawValue)
                QRResult.QRMissingPermission -> qrHint = "没有相机权限，去系统设置里给本应用开相机"
                is QRResult.QRError -> qrHint = "扫码失败：${result.exception.message.orEmpty()}"
                QRResult.QRUserCanceled -> Unit
            }
        }
        val pickImageLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.PickVisualMedia()
        ) { uri ->
            if (uri != null) {
                qrScope.launch {
                    // 解码要读整张图，放 IO 线程，别占主线程。
                    val raw = withContext(Dispatchers.IO) {
                        ImageUtils.decodeQRCodeFromUri(qrContext, uri)
                    }
                    applyScanned(raw)
                }
            }
        }

        AlertDialog(
            onDismissRequest = { editingUrl = false },
            title = { Text("外部工具链接") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "选中这个助手时直接打开该地址。留空等于退出 Web 助手模式。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = draftUrl,
                        onValueChange = {
                            draftUrl = it.trim()
                            qrHint = null
                        },
                        label = { Text("链接") },
                        singleLine = true,
                        trailingIcon = {
                            IconButton(onClick = { scanLauncher.launch(null) }) {
                                Icon(HugeIcons.QrCode01, contentDescription = "扫二维码填链接")
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { scanLauncher.launch(null) },
                            modifier = Modifier.weight(1f),
                        ) { Text("扫二维码") }
                        OutlinedButton(
                            onClick = {
                                pickImageLauncher.launch(
                                    androidx.activity.result.PickVisualMediaRequest(
                                        ActivityResultContracts.PickVisualMedia.ImageOnly
                                    )
                                )
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("从相册选图") }
                    }
                    qrHint?.let { hint ->
                        Text(
                            hint,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (hint.startsWith("OMP 配对码")) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onUpdate { it.copy(webConsoleUrl = draftUrl.trim().ifBlank { null }) }
                    editingUrl = false
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editingUrl = false }) { Text("取消") } },
        )
    }
}
