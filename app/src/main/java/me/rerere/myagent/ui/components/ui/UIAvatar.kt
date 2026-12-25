package me.rerere.myagent.ui.components.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import java.security.MessageDigest
import kotlin.math.abs
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import me.rerere.common.android.appTempFolder
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Edit03
import me.rerere.myagent.R
import me.rerere.myagent.data.datastore.SettingsStore
import me.rerere.myagent.data.files.FilesManager
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.data.model.Avatar
import me.rerere.myagent.ui.components.ai.useCropLauncher
import me.rerere.myagent.ui.hooks.rememberAvatarShape
import me.rerere.myagent.ui.theme.LocalMonoTheme
import org.koin.compose.koinInject
import java.io.File

/**
 * True when the picked avatar is a GIF. Checks the provider's MIME first, then the magic bytes —
 * several file managers hand back `application/octet-stream` for .gif files.
 */
private fun isGifImage(context: Context, uri: Uri): Boolean {
    if (context.contentResolver.getType(uri) == "image/gif") return true
    return runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val header = ByteArray(6)
            input.read(header) == 6 &&
                header[0] == 'G'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == '8'.code.toByte()
        } ?: false
    }.getOrDefault(false)
}

@Composable
fun TextAvatar(
    text: String,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    color: Color = MaterialTheme.colorScheme.secondaryContainer
) {
    Box(
        modifier = modifier
            .then(Modifier.size(32.dp))
            .clip(shape = rememberAvatarShape(loading))
            .background(color),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text.take(1).uppercase(),
            color = LocalContentColor.current,
            maxLines = 1,
            overflow = TextOverflow.Clip,
            autoSize = TextAutoSize.StepBased(
                minFontSize = 8.sp,
                maxFontSize = 32.sp,
                stepSize = 1.sp
            ),
            lineHeight = 0.8.em
        )
    }
}

@Composable
fun UIAvatar(
    name: String,
    value: Avatar,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    onUpdate: ((Avatar) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    /**
     * Brand-icon name (usually a model's `modelId`) to draw *in place of* the procedural default
     * when [value] is [Avatar.Dummy]. Null keeps the generated letter/gradient avatar.
     */
    modelIconName: String? = null,
) {
    val filesManager: FilesManager = koinInject()
    val context = LocalContext.current
    var showPickOption by remember { mutableStateOf(false) }
    var showEmojiPicker by remember { mutableStateOf(false) }
    var showUrlInput by remember { mutableStateOf(false) }
    var urlInput by remember { mutableStateOf("") }
    var preCropTempFile by remember { mutableStateOf<File?>(null) }

    fun saveAvatarImage(uri: Uri) {
        val localUris = filesManager.createChatFilesByContents(listOf(uri))
        localUris.firstOrNull()?.let { localUri ->
            onUpdate?.invoke(Avatar.Image(localUri.toString()))
        }
    }

    val (_, launchImageCrop) = useCropLauncher(
        onCroppedImageReady = { croppedUri ->
            saveAvatarImage(croppedUri)
        },
        onCleanup = {
            preCropTempFile?.delete()
            preCropTempFile = null
        },
        aspectRatio = 1f to 1f,
        freeStyleCropEnabled = false
    )

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { selectedUri ->
            if (isGifImage(context, selectedUri)) {
                // GIF avatars must skip the cropper: UCrop re-encodes its output as a single-frame
                // PNG, which would flatten the animation. Copy the bytes verbatim into a temp file
                // named .gif so the stored upload keeps a gif extension/mime, then save it as-is.
                // The avatar is still shown square via ContentScale.Crop.
                val gifFile = File(context.appTempFolder, "avatar_pick_${System.currentTimeMillis()}.gif")
                runCatching {
                    context.contentResolver.openInputStream(selectedUri)?.use { input ->
                        gifFile.outputStream().use { output -> input.copyTo(output) }
                    } ?: error("Failed to open input stream for $selectedUri")
                    saveAvatarImage(gifFile.toUri())
                }.onFailure {
                    it.printStackTrace()
                }
                gifFile.delete()
                return@let
            }
            val tempFile = File(context.appTempFolder, "avatar_pick_${System.currentTimeMillis()}.jpg")
            runCatching {
                context.contentResolver.openInputStream(selectedUri)?.use { input ->
                    tempFile.outputStream().use { output -> input.copyTo(output) }
                } ?: error("Failed to open input stream for $selectedUri")
                preCropTempFile?.delete()
                preCropTempFile = tempFile
                launchImageCrop(tempFile.toUri())
            }.onFailure {
                tempFile.delete()
                launchImageCrop(selectedUri)
            }
        }
    }

    Box(modifier = modifier.then(Modifier.size(32.dp))) {
        Surface(
            shape = rememberAvatarShape(loading),
            modifier = Modifier.fillMaxSize(),
            onClick = {
                onClick?.invoke()
                if (onUpdate != null) showPickOption = true
            },
            tonalElevation = 4.dp,
            color = MaterialTheme.colorScheme.secondaryContainer,
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize()
            ) {
                when (value) {
                    is Avatar.Image -> {
                        AsyncImage(
                            model = value.url,
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    }

                    is Avatar.Emoji -> {
                        Text(
                            text = value.content,
                            autoSize = TextAutoSize.StepBased(
                                minFontSize = 15.sp,
                                maxFontSize = 30.sp,
                            ),
                            lineHeight = 0.8.em,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(5.dp)
                        )
                    }

                    is Avatar.Dummy -> {
                        if (modelIconName != null) {
                            AutoAIIconFill(
                                name = modelIconName,
                                modifier = Modifier.fillMaxSize(),
                                loading = loading,
                            )
                        } else {
                            ProceduralAvatar(
                                name = name,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
        }

        // Show edit icon when editable
        if (onUpdate != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(14.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.tertiaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = HugeIcons.Edit03,
                    contentDescription = stringResource(R.string.accessibility_edit_avatar),
                    modifier = Modifier
                        .size(10.dp)
                        .padding(1.dp),
                    tint = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
        }
    }

    if (showPickOption) {
        AlertDialog(
            onDismissRequest = {
                showPickOption = false
            },
            title = {
                Text(text = stringResource(id = R.string.avatar_change_avatar))
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            showPickOption = false
                            imagePickerLauncher.launch("image/*")
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = stringResource(id = R.string.avatar_pick_image))
                    }
                    Button(
                        onClick = {
                            showPickOption = false
                            showEmojiPicker = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = stringResource(id = R.string.avatar_pick_emoji))
                    }
                    Button(
                        onClick = {
                            showPickOption = false
                            urlInput = ""
                            showUrlInput = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = stringResource(id = R.string.avatar_input_url))
                    }
                    Button(
                        onClick = {
                            showPickOption = false
                            onUpdate?.invoke(Avatar.Dummy)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = stringResource(id = R.string.avatar_reset))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPickOption = false
                    }
                ) {
                    Text(stringResource(id = R.string.avatar_cancel))
                }
            }
        )
    }

    if (showEmojiPicker) {
        ModalBottomSheet(
            onDismissRequest = {
                showEmojiPicker = false
            },
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
        ) {
            EmojiPicker(
                onEmojiSelected = { emoji ->
                    onUpdate?.invoke(Avatar.Emoji(content = emoji.emoji))
                    showEmojiPicker = false
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight()
                    .padding(16.dp)
            )
        }
    }

    if (showUrlInput) {
        AlertDialog(
            onDismissRequest = {
                showUrlInput = false
            },
            title = {
                Text(text = stringResource(id = R.string.avatar_url_dialog_title))
            },
            text = {
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    label = { Text(stringResource(id = R.string.avatar_url_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (urlInput.isNotBlank()) {
                            onUpdate?.invoke(Avatar.Image(urlInput.trim()))
                            showUrlInput = false
                        }
                    }
                ) {
                    Text(stringResource(id = R.string.avatar_url_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showUrlInput = false
                    }
                ) {
                    Text(stringResource(id = R.string.avatar_cancel))
                }
            }
        )
    }
}

/**
 * Avatar for an assistant. When the assistant carries no picture of its own (the default
 * [Avatar.Dummy]) and a model can be resolved — its own chat model, or the global default — the
 * model's brand icon stands in for it, so a fresh assistant looks like the model it runs on
 * instead of a generated letter. A real picture/emoji avatar always wins.
 */
@Composable
fun AssistantAvatar(
    assistant: Assistant,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    onUpdate: ((Avatar) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    name: String = assistant.name,
) {
    val settingsStore: SettingsStore = koinInject()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val modelIconName = remember(
        assistant.avatar,
        assistant.chatModelId,
        settings.chatModelId,
        settings.providers,
    ) {
        if (assistant.avatar is Avatar.Dummy) {
            val modelId = assistant.chatModelId ?: settings.chatModelId
            settings.providers
                .asSequence()
                .flatMap { it.models.asSequence() }
                .firstOrNull { it.id == modelId }
                ?.modelId
        } else {
            null
        }
    }
    UIAvatar(
        name = name,
        value = assistant.avatar,
        modifier = modifier,
        loading = loading,
        onUpdate = onUpdate,
        onClick = onClick,
        modelIconName = modelIconName,
    )
}

@Composable
private fun ProceduralAvatar(name: String, modifier: Modifier = Modifier) {
    // mono 主题下程序化头像保留「按名字决定的身份色」，只把饱和度压到主题允许的密度：
    // 头像本来就是识别符，抹成灰等于把这条信息删掉；留着色相又能与灰阶界面拉开层次。
    val mono = LocalMonoTheme.current
    val (fromColor, toColor) = remember(name, mono) {
        vercelAvatarColors(name.ifBlank { "?" }, mono = mono)
    }
    Canvas(modifier = modifier) {
        drawRect(
            brush = Brush.linearGradient(
                colors = listOf(fromColor, toColor),
                start = Offset(0f, 0f),
                end = Offset(size.width, size.height)
            )
        )
    }
}

private fun vercelAvatarColors(name: String, mono: Boolean = false): Pair<Color, Color> {
    val bytes = MessageDigest.getInstance("SHA-1").digest(name.toByteArray(Charsets.UTF_8))
    val sum = bytes.fold(0) { acc, b -> acc + (b.toInt() and 0xFF) }
    val hue = (sum % 360).toFloat()
    if (mono) {
        // 色相不变（仍然是「这个名字的颜色」），饱和度从 0.65 砍到 0.32、亮度收到中间段，
        // 让头像在灰阶界面里显得有颜色又不抢注意力。
        val start = 0.42f + (sum % 12) / 100f
        return Pair(
            hslToColor(hue, 0.32f, start),
            hslToColor((hue + 120f) % 360f, 0.28f, (start - 0.12f).coerceAtLeast(0.22f)),
        )
    }
    return Pair(
        hslToColor(hue, 0.65f, 0.55f),
        hslToColor((hue + 120f) % 360f, 0.65f, 0.55f)
    )
}

private fun hslToColor(h: Float, s: Float, l: Float): Color {
    val c = (1f - abs(2f * l - 1f)) * s
    val hPrime = h / 60f
    val x = c * (1f - abs(hPrime % 2f - 1f))
    val (r1, g1, b1) = when {
        hPrime < 1f -> Triple(c, x, 0f)
        hPrime < 2f -> Triple(x, c, 0f)
        hPrime < 3f -> Triple(0f, c, x)
        hPrime < 4f -> Triple(0f, x, c)
        hPrime < 5f -> Triple(x, 0f, c)
        else        -> Triple(c, 0f, x)
    }
    val m = l - c / 2f
    return Color(r1 + m, g1 + m, b1 + m)
}

@Preview(showBackground = true)
@Composable
private fun PreviewUIAvatar() {
    var loading by remember { mutableStateOf(true) }
    Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        UIAvatar(
            name = "John Doe",
            value = Avatar.Dummy,
            loading = false
        )

        UIAvatar(
            name = "John Doe",
            value = Avatar.Dummy,
            loading = loading,
        )

        Button(
            onClick = {
                loading = !loading
            }
        ) {
            Text("Toggle Loading")
        }
    }
}
