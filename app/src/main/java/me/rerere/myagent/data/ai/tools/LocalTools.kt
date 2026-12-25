package me.rerere.myagent.data.ai.tools

import android.content.Context
import com.whl.quickjs.wrapper.QuickJSContext
import com.whl.quickjs.wrapper.QuickJSObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.myagent.data.ai.tools.local.BiometricResultBuffer
import me.rerere.myagent.data.ai.tools.local.CameraResultBuffer
import me.rerere.myagent.data.ai.tools.local.InteractiveToolStreamer
import me.rerere.myagent.data.ai.tools.local.audioInfoTool
import me.rerere.myagent.data.ai.tools.local.batteryTool
import me.rerere.myagent.data.ai.tools.local.callLogTool
import me.rerere.myagent.data.ai.tools.local.cameraPhotoTool
import me.rerere.myagent.data.ai.tools.local.canvasReadTool
import me.rerere.myagent.data.ai.tools.local.canvasTool
import me.rerere.myagent.data.ai.tools.local.sideReviewTool
// P2-33 image generation tools
import me.rerere.myagent.data.ai.tools.local.editImageTool
import me.rerere.myagent.data.ai.tools.local.generateImageTool
import me.rerere.myagent.data.ai.tools.local.generateVideoTool
import me.rerere.myagent.data.ai.tools.local.clickNodeTool
import me.rerere.myagent.data.ai.tools.local.downloadTool
import me.rerere.myagent.data.ai.tools.local.fingerprintTool
import me.rerere.myagent.data.ai.tools.local.findNodeTool
import me.rerere.myagent.data.ai.tools.local.getBrightnessTool
import me.rerere.myagent.data.ai.tools.local.getVolumeTool
import me.rerere.myagent.data.ai.tools.local.globalActionTool
import me.rerere.myagent.data.ai.tools.local.listContactsTool
import me.rerere.myagent.data.ai.tools.local.listSensorsTool
import me.rerere.myagent.data.ai.tools.local.listSmsInboxTool
import me.rerere.myagent.data.ai.tools.local.locationTool
import me.rerere.myagent.data.ai.tools.local.longPressTool
import me.rerere.myagent.data.ai.tools.local.mediaScannerTool
import me.rerere.myagent.data.ai.tools.local.micRecorderTool
import me.rerere.myagent.data.ai.tools.local.notificationTool
import me.rerere.myagent.data.ai.tools.local.getMediaStatusTool
import me.rerere.myagent.data.ai.tools.local.pauseMediaTool
import me.rerere.myagent.data.ai.tools.local.playMediaTool
import me.rerere.myagent.data.ai.tools.local.recognizerStatusTool
import me.rerere.myagent.data.ai.tools.local.resumeMediaTool
import me.rerere.myagent.data.ai.tools.local.seekMediaTool
import me.rerere.myagent.data.ai.tools.local.readSensorTool
import me.rerere.myagent.data.ai.tools.local.readWindowTreeTool
import me.rerere.myagent.data.ai.tools.local.scrollTool
import me.rerere.myagent.data.ai.tools.local.searchContactsTool
import me.rerere.myagent.data.ai.tools.local.searchSmsTool
import me.rerere.myagent.data.ai.tools.local.setBrightnessTool
import me.rerere.myagent.data.ai.tools.local.setVolumeTool
import me.rerere.myagent.data.ai.tools.local.shareTool
import me.rerere.myagent.data.ai.tools.local.speechToTextTool
import me.rerere.myagent.data.ai.tools.local.stopMediaTool
import me.rerere.myagent.data.ai.tools.local.storageTool
import me.rerere.myagent.data.ai.tools.local.swipeTool
import me.rerere.myagent.data.ai.tools.local.takeScreenshotTool
import me.rerere.myagent.data.ai.tools.local.tapTool
import me.rerere.myagent.data.ai.tools.local.telephonyInfoTool
import me.rerere.myagent.data.ai.tools.local.toastTool
import me.rerere.myagent.data.ai.tools.local.torchTool
import me.rerere.myagent.data.ai.tools.local.vibrateTool
import me.rerere.myagent.data.ai.tools.local.wifiInfoTool
import me.rerere.myagent.data.ai.tools.local.deleteSshHostTool
import me.rerere.myagent.data.ai.tools.local.forgetSshHostKeyTool
import me.rerere.myagent.data.ai.tools.local.listSshHostsTool
import me.rerere.myagent.data.ai.tools.local.telegramAddWhitelistTool
import me.rerere.myagent.data.ai.tools.local.telegramDeleteCommandsTool
import me.rerere.myagent.data.ai.tools.local.telegramDisableTool
import me.rerere.myagent.data.ai.tools.local.telegramEnableTool
import me.rerere.myagent.data.ai.tools.local.telegramGetCommandsTool
import me.rerere.myagent.data.ai.tools.local.telegramRemoveWhitelistTool
import me.rerere.myagent.data.ai.tools.local.telegramSendDocumentTool
import me.rerere.myagent.data.ai.tools.local.telegramSendMessageTool
import me.rerere.myagent.data.ai.tools.local.telegramSendPhotoTool
import me.rerere.myagent.data.ai.tools.local.telegramSetAssistantTool
import me.rerere.myagent.data.ai.tools.local.telegramSetCommandsTool
import me.rerere.myagent.data.ai.tools.local.telegramSetDefaultChatTool
import me.rerere.myagent.data.ai.tools.local.telegramSetTokenTool
import me.rerere.myagent.data.ai.tools.local.telegramStatusTool
import me.rerere.myagent.data.ai.tools.local.requestSecretTool
import me.rerere.myagent.data.ai.tools.local.remoteDebugTool
import me.rerere.myagent.data.ai.tools.local.remoteLspTool
import me.rerere.myagent.data.ai.tools.local.saveSshHostTool
import me.rerere.myagent.data.ai.tools.local.secretDeleteTool
import me.rerere.myagent.data.ai.tools.local.secretListTool
import me.rerere.myagent.data.ai.tools.local.sshDownloadTool
import me.rerere.myagent.data.ai.tools.local.sshExecSavedTool
import me.rerere.myagent.data.ai.tools.local.sshExecTool
import me.rerere.myagent.data.ai.tools.local.sshUploadTool
import me.rerere.myagent.data.ai.tools.local.REQUEST_SECRET_TOOL_NAME
import me.rerere.myagent.data.secrets.AgentSecretsStore
import me.rerere.myagent.data.ai.tools.local.writeTextFileTool
import me.rerere.myagent.data.ai.tools.local.showImageTool
import me.rerere.myagent.data.ai.tools.local.openFileTool
import me.rerere.myagent.data.ai.tools.local.transcribeAudioFileTool
import me.rerere.myagent.data.ai.tools.local.listFilesTool
import me.rerere.myagent.data.ai.tools.local.readFileTool
import me.rerere.myagent.data.ai.tools.local.writeBinaryFileTool
import me.rerere.myagent.data.ai.tools.local.deleteFileTool
import me.rerere.myagent.data.ai.tools.local.moveFileTool
import me.rerere.myagent.data.ai.tools.local.copyFileTool
import me.rerere.myagent.data.ai.tools.local.createDirectoryTool
import me.rerere.myagent.data.ai.tools.local.fileInfoTool
import me.rerere.myagent.data.ai.tools.local.findFilesTool
import me.rerere.myagent.data.ai.tools.local.dismissNotificationTool
import me.rerere.myagent.data.ai.tools.local.listActiveNotificationsTool
import me.rerere.myagent.data.ai.tools.local.listRecentNotificationsTool
import me.rerere.myagent.data.ai.tools.local.notificationActionClickTool
import me.rerere.myagent.data.ai.tools.local.notificationReplyTool
import me.rerere.myagent.data.ai.tools.local.notificationStatusTool
import me.rerere.myagent.data.ai.tools.local.batchCopyTool
import me.rerere.myagent.data.ai.tools.local.batchMoveTool
import me.rerere.myagent.data.ai.tools.local.batchDeleteTool
import me.rerere.myagent.data.ai.tools.local.webFetchTool
import me.rerere.myagent.data.ai.tools.local.webExtractTool
import me.rerere.myagent.data.event.AppEvent
import me.rerere.myagent.data.event.AppEventBus
import me.rerere.myagent.utils.readClipboardText
import me.rerere.myagent.utils.writeClipboardText
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale

@Serializable
sealed class LocalToolOption {
    @Serializable
    @SerialName("javascript_engine")
    data object JavascriptEngine : LocalToolOption()

    @Serializable
    @SerialName("time_info")
    data object TimeInfo : LocalToolOption()

    @Serializable
    @SerialName("clipboard")
    data object Clipboard : LocalToolOption()

    @Serializable
    @SerialName("tts")
    data object Tts : LocalToolOption()

    @Serializable
    @SerialName("ask_user")
    data object AskUser : LocalToolOption()

    /** On-device secret vault + secure input (`request_secret` / `secret_list` / `secret_delete`). */
    @Serializable
    @SerialName("secrets")
    data object Secrets : LocalToolOption()

    @Serializable @SerialName("battery")        data object Battery        : LocalToolOption()

    @Serializable @SerialName("usage_ledger") data object UsageLedger : LocalToolOption()
    @Serializable @SerialName("audio_info")     data object AudioInfo      : LocalToolOption()
    @Serializable @SerialName("telephony_info") data object TelephonyInfo  : LocalToolOption()
    @Serializable @SerialName("wifi_info")      data object WifiInfo       : LocalToolOption()
    @Serializable @SerialName("sensors")        data object Sensors        : LocalToolOption()
    @Serializable @SerialName("storage_info")   data object StorageInfo    : LocalToolOption()
    @Serializable @SerialName("toast")          data object Toast          : LocalToolOption()
    @Serializable @SerialName("notification")   data object Notification   : LocalToolOption()
    @Serializable @SerialName("share")          data object Share          : LocalToolOption()
    @Serializable @SerialName("torch")          data object Torch          : LocalToolOption()
    @Serializable @SerialName("vibrate")        data object Vibrate        : LocalToolOption()
    @Serializable @SerialName("brightness")     data object Brightness     : LocalToolOption()
    @Serializable @SerialName("volume")         data object Volume         : LocalToolOption()
    @Serializable @SerialName("media_player")   data object MediaPlayer    : LocalToolOption()
    @Serializable @SerialName("media_scanner")  data object MediaScanner   : LocalToolOption()
    @Serializable @SerialName("download")       data object Download       : LocalToolOption()

    @Serializable @SerialName("location")        data object Location       : LocalToolOption()
    @Serializable @SerialName("contacts")        data object Contacts       : LocalToolOption()
    @Serializable @SerialName("call_log")        data object CallLog        : LocalToolOption()
    @Serializable @SerialName("sms_inbox")       data object SmsInbox       : LocalToolOption()
    @Serializable @SerialName("camera_photo")    data object CameraPhoto    : LocalToolOption()
    @Serializable @SerialName("mic_recorder")    data object MicRecorder    : LocalToolOption()
    @Serializable @SerialName("speech_to_text")  data object SpeechToText   : LocalToolOption()
    @Serializable @SerialName("fingerprint")     data object Fingerprint    : LocalToolOption()
    @Serializable @SerialName("cron_jobs")       data object CronJobs       : LocalToolOption()
    @Serializable @SerialName("ssh")             data object Ssh            : LocalToolOption()
    @Serializable @SerialName("shizuku")         data object Shizuku        : LocalToolOption()
    @Serializable @SerialName("telegram_bot")    data object TelegramBot    : LocalToolOption()
    @Serializable @SerialName("screen_automation") data object ScreenAutomation : LocalToolOption()
    @Serializable @SerialName("app_launcher")      data object AppLauncher       : LocalToolOption()
    @Serializable @SerialName("notification_listener") data object NotificationListener : LocalToolOption()
    @Serializable @SerialName("files")               data object Files              : LocalToolOption()
    @Serializable @SerialName("mcp_control")         data object McpControl         : LocalToolOption()
    @Serializable @SerialName("external_automation") data object ExternalAutomation : LocalToolOption()
    @Serializable @SerialName("reliability")         data object Reliability        : LocalToolOption()
    @Serializable @SerialName("sub_agents")          data object SubAgents          : LocalToolOption()
    @Serializable @SerialName("cost_guards")         data object CostGuards         : LocalToolOption()
    @Serializable @SerialName("workflows")           data object Workflows          : LocalToolOption()
    @Serializable @SerialName("skill_import")        data object SkillImport        : LocalToolOption()
    @Serializable @SerialName("js_skills")           data object JsSkills           : LocalToolOption()
    @Serializable @SerialName("system_intents")      data object SystemIntents      : LocalToolOption()
    @Serializable @SerialName("browser")             data object Browser            : LocalToolOption()
    @Serializable @SerialName("canvas")           data object Canvas                : LocalToolOption()

    // Phase 25 — Phase 3 second cut + ExternalStorage + Archive.
    @Serializable @SerialName("sms_send")             data object SmsSend             : LocalToolOption()
    @Serializable @SerialName("wallpaper")            data object Wallpaper           : LocalToolOption()
    @Serializable @SerialName("keystore")             data object Keystore            : LocalToolOption()
    @Serializable @SerialName("nfc")                  data object Nfc                 : LocalToolOption()
    @Serializable @SerialName("external_storage")     data object ExternalStorage     : LocalToolOption()
    @Serializable @SerialName("archive")              data object Archive             : LocalToolOption()
    @Serializable @SerialName("keyboard_control")     data object KeyboardControl     : LocalToolOption()

    // P2-33 image generation tools
    @Serializable @SerialName("image_generation")     data object ImageGeneration     : LocalToolOption()
    @Serializable @SerialName("video_generation")     data object VideoGeneration     : LocalToolOption()

    // Virtual display: run apps off-screen without stealing foreground.
    @Serializable @SerialName("virtual_display")      data object VirtualDisplay      : LocalToolOption()

    // P2-37 model-roster tools (model_list / model_add / model_update / model_delete)
    @Serializable @SerialName("model_control")        data object ModelControl        : LocalToolOption()

    // 助手配置自管理：LLM 读取/修改自己助手的 systemPrompt、技能开关、模式注入与世界书
    // （实现见 AssistantConfigTools）。
    @Serializable @SerialName("assistant_config")     data object AssistantConfig     : LocalToolOption()

    /**
     * 稠密向量库（`vector_embed` / `vector_index` / `vector_search` / `vector_collections`）。
     *
     * 之前它由全局 `settings.embeddingEnabled` 直接 addAll 进工具面，因此**不出现在助手的
     * 本地工具页**：用户无法看到它，也无法关掉其中某个工具。作为一个普通分组接入后，它就
     * 和别的组一样接受 surface 解析（逐工具 opt-out + 渐进目录）。
     *
     * 组的"总开关"仍是全局的「向量索引模型」开关——没装模型时注册只会让每次调用都报错，
     * 所以这里是 AND，而不是替代（见 [LocalToolGroups.defaultOn]）。
     */
    @Serializable @SerialName("vector_index")         data object VectorIndex         : LocalToolOption()

}

/**
 * Deserializes a [LocalToolOption] list leniently: any entry whose "type" this build no longer
 * defines (for example an upstream-only tool such as `screen_time` that the fork removed) is
 * dropped instead of aborting the whole decode. Without this, restoring a backup exported from
 * a build with a different tool set fails the entire settings restore with
 * "Serializer for subclass '<type>' is not found in the polymorphic scope of 'LocalToolOption'"
 * (see the upstream-2.4.x restore path). Encoding is unchanged and known tools decode exactly
 * as before, so this only ever discards options this build could not represent anyway.
 */
object LenientLocalToolListSerializer : KSerializer<List<LocalToolOption>> {
    private val delegate = ListSerializer(LocalToolOption.serializer())

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<LocalToolOption>) {
        delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): List<LocalToolOption> {
        // Per-element tolerance only applies to JSON; any other format uses the strict delegate
        // (settings are only ever (de)serialized as JSON in this app).
        val jsonDecoder = decoder as? JsonDecoder ?: return delegate.deserialize(decoder)
        val element = jsonDecoder.decodeJsonElement()
        if (element !is JsonArray) {
            // Not the shape we expect; re-decode the same element strictly rather than guess.
            return jsonDecoder.json.decodeFromJsonElement(delegate, element)
        }
        return element.mapNotNull { item ->
            try {
                jsonDecoder.json.decodeFromJsonElement(LocalToolOption.serializer(), item)
            } catch (e: SerializationException) {
                null // a tool type this build does not define; drop it, don't fail the import
            }
        }
    }
}

private val TOP_TOOL_EXAMPLES: Map<String, String> = mapOf(
    // P2-33 image generation tools
    "generate_image" to "generate_image(prompt=\"a red panda on a bamboo branch, watercolor\")",
    // P2-33b video generation tool
    "generate_video" to "generate_video(prompt=\"a drone shot flying over a misty mountain lake at sunrise\")",

    "get_battery_status" to "get_battery_status()",
    "get_audio_info" to "get_audio_info()",
    "get_telephony_info" to "get_telephony_info()",
    "get_wifi_info" to "get_wifi_info()",
    "list_sensors" to "list_sensors()",
    "read_sensor" to "read_sensor(type=\"accelerometer\", duration_ms=500)",
    "get_storage_info" to "get_storage_info()",
    "show_toast" to "show_toast(text=\"Done\")",
    "post_notification" to "post_notification(title=\"Reminder\", body=\"Take a break\")",
    "share" to "share(text=\"Hello\")",
    "set_torch" to "set_torch(enabled=true)",
    "vibrate" to "vibrate(duration_ms=250)",
    "get_brightness" to "get_brightness()",
    "set_brightness" to "set_brightness(value=160)",
    "get_volume" to "get_volume(stream=\"media\")",
    "set_volume" to "set_volume(stream=\"media\", percent=50)",
    "play_media" to "play_media(source=\"file:///sdcard/Music/song.mp3\", title=\"Song\")",
    "stop_media" to "stop_media()",
    "pause_media" to "pause_media()",
    "resume_media" to "resume_media()",
)

internal fun appendTopToolExample(tool: Tool): Tool {
    val example = TOP_TOOL_EXAMPLES[tool.name] ?: return tool
    if (tool.description.contains("Example:", ignoreCase = true)) return tool
    return tool.copy(description = "${tool.description.trim()} Example: $example.")
}

internal fun appendHumanErrorToToolResult(part: UIMessagePart): UIMessagePart {
    if (part !is UIMessagePart.Text) return part
    val jsonObject = runCatching {
        Json.parseToJsonElement(part.text).jsonObject
    }.getOrNull() ?: return part
    if ("error" !in jsonObject) return part

    val detail = jsonObject["detail"] ?: jsonObject["reason"]
    val recovery = jsonObject["recovery"]
    val humanError = jsonObject["human_error"]?.jsonPrimitive?.contentOrNull
        ?: humanizeToolError(jsonObject)

    return part.copy(
        text = buildJsonObject {
            jsonObject["error"]?.let { put("error", it) }
            detail?.let { put("detail", it) }
            recovery?.let { put("recovery", it) }
            put("human_error", humanError)
            jsonObject.forEach { (key, value) ->
                if (key !in STANDARD_ERROR_KEYS) {
                    put(key, value)
                }
            }
        }.toString()
    )
}

internal fun addHumanErrorEnvelopes(tool: Tool): Tool = tool.copy(
    execute = { input ->
        tool.execute(input).map(::appendHumanErrorToToolResult)
    }
)

private fun humanizeToolError(jsonObject: JsonObject): String {
    val error = jsonObject["error"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val detail = jsonObject["detail"]?.jsonPrimitive?.contentOrNull
        ?: jsonObject["reason"]?.jsonPrimitive?.contentOrNull
        ?: jsonObject["recovery"]?.jsonPrimitive?.contentOrNull
    val readableError = error.replace('_', ' ').ifBlank { "Tool error" }
    return if (detail.isNullOrBlank()) {
        readableError.replaceFirstChar { char ->
            if (char.isLowerCase()) char.titlecase(Locale.US) else char.toString()
        }
    } else {
        "$readableError: $detail"
    }
}

private val STANDARD_ERROR_KEYS = setOf("error", "detail", "reason", "recovery", "human_error")

// Wall-clock cap for eval_javascript. QuickJS has no internal interrupt hook we can use here,
// so this is enforced from the coroutine side: past this the turn returns a structured timeout
// error and the isolated worker thread is left to wind down on its own.
private const val EVAL_JS_TIMEOUT_MS = 5_000L

class LocalTools(
    private val context: Context,
    private val usageRecordDao: me.rerere.myagent.data.usage.UsageRecordDao,
    private val agentRunRepository: me.rerere.myagent.data.agentrun.AgentRunRepository,
    private val eventBus: AppEventBus,
    private val cameraResultBuffer: CameraResultBuffer,
    private val biometricResultBuffer: BiometricResultBuffer,
    private val scheduledJobRepository: me.rerere.myagent.data.repository.ScheduledJobRepository,
    private val scheduledJobRunRepository: me.rerere.myagent.data.repository.ScheduledJobRunRepository,
    private val cronJobScheduler: me.rerere.myagent.service.CronJobScheduler,
    private val settingsStore: me.rerere.myagent.data.datastore.SettingsStore,
    private val sshHostRepository: me.rerere.myagent.data.repository.SshHostRepository,
    private val agentSecretsStore: AgentSecretsStore,
    private val telegramBotPreferences: me.rerere.myagent.data.telegram.TelegramBotPreferences,
    private val telegramBotClient: me.rerere.myagent.data.telegram.TelegramBotClient,
    private val notificationListenerPreferences: me.rerere.myagent.data.notifications.NotificationListenerPreferences,
    private val mcpManager: me.rerere.myagent.data.ai.mcp.McpManager,
    private val externalAutomationConfig: me.rerere.myagent.automation.ExternalAutomationConfig,
    private val bugReportBuilder: me.rerere.myagent.reliability.BugReportBuilder,
    // P2-06b — the expert library. Read as a blocking snapshot at tool-construction time (this
    // factory is not suspend) to list the experts `subagent_dispatch` may name, to feed
    // `subagent_list kind=experts`, and to back the three roster-write tools.
    private val agentDefinitionRepository: me.rerere.myagent.data.agentdef.AgentDefinitionRepository,
    private val subAgentEngine: me.rerere.myagent.subagent.SubAgentEngine,
    private val subAgentRegistry: me.rerere.myagent.subagent.SubAgentRegistry,
    private val conversationRepo: me.rerere.myagent.data.repository.ConversationRepository,
    private val workflowRepository: me.rerere.myagent.workflow.repository.WorkflowRepository,
    private val workflowEngine: me.rerere.myagent.workflow.execution.WorkflowEngine,
    private val skillUrlImporter: me.rerere.myagent.skills.SkillUrlImporter,
    private val skillManager: me.rerere.myagent.data.files.SkillManager,
    private val jsSkillRunner: me.rerere.myagent.skills.js.JsSkillRunner,
    private val skillSecretsStore: me.rerere.myagent.skills.js.SkillSecretsStore,
    // Browser per-tool toggle store. Pass 2 reads a [snapshotBlocking] of the map so each
    // tool factory gates its own registration on whether the user has flipped it on. Master
    // toggle ([LocalToolOption.Browser]) acts as the group on/off; per-tool toggles act as
    // a sub-allow-list. Both must be true for a tool to register.
    private val browserPreferences: me.rerere.myagent.browser.BrowserPreferences,
    // Post-action screenshot streamer for headless mode (Telegram bot / cron / sub-agent).
    // Injected rather than Koin-resolved inside each factory so JVM tests can pass a mock.
    private val interactiveToolStreamer: InteractiveToolStreamer,
    // Phase 25 — NFC / SAF Activity-bridge buffers + the SAF tree-grant store.
    private val nfcResultBuffer: me.rerere.myagent.data.ai.tools.local.NfcResultBuffer,
    private val safPickerResultBuffer: me.rerere.myagent.data.ai.tools.local.SafPickerResultBuffer,
    private val storageVolumeGrantStore: me.rerere.myagent.data.storage.StorageVolumeGrantStore,
    // Shared OkHttp singleton (NetworkChangeMonitor-registered) — backs the web_fetch tool.
    private val okHttpClient: okhttp3.OkHttpClient,
    // agent-keyboard IPC client — backs the keyboard_* tools (drives the active text field).
    private val keyboardApiClient: me.rerere.myagent.data.keyboard.KeyboardApiClient,
    // P2-33 image generation tools — the same provider + gallery stack ImgGenVM uses;
    // these two tools are just a second caller of it.
    private val providerManager: me.rerere.ai.provider.ProviderManager,
    private val filesManager: me.rerere.myagent.data.files.FilesManager,
    private val genMediaRepository: me.rerere.myagent.data.repository.GenMediaRepository,
    /**
     * 稠密向量库（`/app-db` 的 `vector_chunk` 表）。[LocalToolOption.VectorIndex] 组把
     * `vector_*` 交回统一工具面；同一个 store 也被记忆检索复用，所以助手的工作区文档、
     * 记忆块和 `vector_search` 看到的永远是同一张表。
     */
    private val vectorStore: me.rerere.myagent.data.vector.VectorStore,
) {
    val javascriptTool by lazy {
        Tool(
            name = "eval_javascript",
            description = """
                Execute JavaScript code using QuickJS engine (ES2020).
                The result is the value of the last expression in the code.
                For calculations with decimals, use toFixed() to control precision.
                Console output (log/info/warn/error) is captured and returned in 'logs' field.
                No DOM or Node.js APIs available.
                Example: '1 + 2' returns 3; 'const x = 5; x * 2' returns 10.
            """.trimIndent().replace("\n", " "),
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("code", buildJsonObject {
                            put("type", "string")
                            put("description", "The JavaScript code to execute")
                        })
                    },
                    required = listOf("code")
                )
            },
            execute = {
                val code = it.jsonObject["code"]?.jsonPrimitive?.contentOrNull

                // QuickJSContext is thread-affine: the native context must be created, used,
                // and destroyed on the same thread, and evaluate() blocks in native code that
                // a coroutine cancellation cannot interrupt. So we run the whole lifecycle on a
                // dedicated single-use daemon thread (NOT a shared dispatcher — an infinite loop
                // there would starve every other coroutine), build the entire result payload on
                // that thread (stringify() is also a native, thread-affine call), and hand back a
                // finished String. The suspend body then awaits that String under a wall-clock
                // timeout: if the script spins forever the turn still returns instead of hanging.
                val done = CompletableDeferred<String>()
                Thread {
                    val logs = arrayListOf<String>()
                    var context: QuickJSContext? = null
                    try {
                        context = QuickJSContext.create()
                        // Sane bounds so a runaway script can't OOM or blow the native stack
                        // before the wall-clock timeout fires. 64 MiB heap / 512 KiB stack.
                        context.setMemoryLimit(64 * 1024 * 1024)
                        context.setMaxStackSize(512 * 1024)
                        context.setConsole(object : QuickJSContext.Console {
                            override fun log(info: String?) {
                                logs.add("[LOG] $info")
                            }

                            override fun info(info: String?) {
                                logs.add("[INFO] $info")
                            }

                            override fun warn(info: String?) {
                                logs.add("[WARN] $info")
                            }

                            override fun error(info: String?) {
                                logs.add("[ERROR] $info")
                            }
                        })
                        val result = context.evaluate(code)
                        val payload = buildJsonObject {
                            if (logs.isNotEmpty()) {
                                put("logs", JsonPrimitive(logs.joinToString("\n")))
                            }
                            put(
                                key = "result",
                                element = when (result) {
                                    null -> JsonNull
                                    is QuickJSObject -> JsonPrimitive(result.stringify())
                                    else -> JsonPrimitive(result.toString())
                                }
                            )
                        }
                        done.complete(payload.toString())
                    } catch (e: Throwable) {
                        // Surface the JS/engine error as a structured payload rather than
                        // crashing the worker thread silently.
                        val payload = buildJsonObject {
                            if (logs.isNotEmpty()) {
                                put("logs", JsonPrimitive(logs.joinToString("\n")))
                            }
                            put("error", JsonPrimitive(e.message ?: e.toString()))
                        }
                        done.complete(payload.toString())
                    } finally {
                        // Always tear down the native context, on every path, on the same
                        // thread that created it. destroy() is idempotent (guards on a
                        // `destroyed` flag), so calling it after a failed create() is safe.
                        try {
                            context?.destroy()
                        } catch (_: Throwable) {
                            // Best-effort cleanup; nothing actionable if teardown itself fails.
                        }
                    }
                }.apply {
                    name = "eval-js-${System.nanoTime()}"
                    isDaemon = true
                    start()
                }

                val payload = withTimeoutOrNull(EVAL_JS_TIMEOUT_MS) { done.await() }
                    ?: buildJsonObject {
                        put(
                            "error",
                            JsonPrimitive(
                                "JavaScript execution exceeded ${EVAL_JS_TIMEOUT_MS}ms and was abandoned. " +
                                    "Avoid infinite loops or long-running computations."
                            )
                        )
                    }.toString()
                // On timeout the daemon thread is left running until the script finishes; it is
                // isolated (its own thread, bounded heap/stack) and cannot block the dispatcher.
                listOf(UIMessagePart.Text(payload))
            }
        )
    }

    val timeTool by lazy {
        Tool(
            name = "get_time_info",
            description = """
                Get the current local date and time info from the device.
                Returns year/month/day, weekday, ISO date/time strings, timezone, and timestamp.
            """.trimIndent().replace("\n", " "),
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject { }
                )
            },
            execute = {
                val now = ZonedDateTime.now()
                val date = now.toLocalDate()
                val time = now.toLocalTime().withNano(0)
                val weekday = now.dayOfWeek
                val payload = buildJsonObject {
                    put("year", date.year)
                    put("month", date.monthValue)
                    put("day", date.dayOfMonth)
                    put("weekday", weekday.getDisplayName(TextStyle.FULL, Locale.getDefault()))
                    put("weekday_en", weekday.getDisplayName(TextStyle.FULL, Locale.ENGLISH))
                    put("weekday_index", weekday.value)
                    put("date", date.toString())
                    put("time", time.toString())
                    put("datetime", now.withNano(0).toString())
                    put("timezone", now.zone.id)
                    put("utc_offset", now.offset.id)
                    put("timestamp_ms", now.toInstant().toEpochMilli())
                }
                listOf(UIMessagePart.Text(payload.toString()))
            }
        )
    }

    val clipboardTool by lazy {
        Tool(
            name = "clipboard_tool",
            description = """
                Read or write plain text from the device clipboard.
                Use action: read or write. For write, provide text.
                Do NOT write to the clipboard unless the user has explicitly requested it.
            """.trimIndent().replace("\n", " "),
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("action", buildJsonObject {
                            put("type", "string")
                            put(
                                "enum",
                                kotlinx.serialization.json.buildJsonArray {
                                    add("read")
                                    add("write")
                                }
                            )
                            put("description", "Operation to perform: read or write")
                        })
                        put("text", buildJsonObject {
                            put("type", "string")
                            put("description", "Text to write to the clipboard (required for write)")
                        })
                    },
                    required = listOf("action")
                )
            },
            execute = {
                val params = it.jsonObject
                val action = params["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
                when (action) {
                    "read" -> {
                        val text = context.readClipboardText()
                        val hits = me.rerere.myagent.data.ai.tools.local
                            .SensitiveContentDetector.scan(text)
                        val payload = buildJsonObject {
                            put("text", text)
                            if (hits.isNotEmpty()) {
                                put("sensitive_content_detected", true)
                                put(
                                    "warning",
                                    "Clipboard appears to contain sensitive content " +
                                        "(${hits.joinToString { it.name.lowercase() }}). " +
                                        "Do NOT echo the value back to the user, log it, " +
                                        "or include it in summaries or URLs unless they " +
                                        "explicitly ask for it."
                                )
                            }
                        }
                        listOf(UIMessagePart.Text(payload.toString()))
                    }

                    "write" -> {
                        val text = params["text"]?.jsonPrimitive?.contentOrNull ?: error("text is required")
                        context.writeClipboardText(text)
                        val payload = buildJsonObject {
                            put("success", true)
                            put("text", text)
                        }
                        listOf(UIMessagePart.Text(payload.toString()))
                    }

                    else -> error("unknown action: $action, must be one of [read, write]")
                }
            }
        )
    }

    val ttsTool by lazy {
        Tool(
            name = "text_to_speech",
            description = """
                Speak text aloud to the user using the device's text-to-speech engine.
                Use this when the user asks you to read something aloud, or when audio output is appropriate.
                The tool returns immediately; audio plays in the background on the device.
                Provide natural, readable text without markdown formatting.
            """.trimIndent().replace("\n", " "),
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("text", buildJsonObject {
                            put("type", "string")
                            put("description", "The text to speak aloud")
                        })
                    },
                    required = listOf("text")
                )
            },
            execute = {
                val text = it.jsonObject["text"]?.jsonPrimitive?.contentOrNull
                    ?: error("text is required")
                eventBus.emit(AppEvent.Speak(text))
                val payload = buildJsonObject {
                    put("success", true)
                }
                listOf(UIMessagePart.Text(payload.toString()))
            }
        )
    }

    val askUserTool by lazy {
        Tool(
            name = "ask_user",
            description = """
                Ask the user one or more questions when you need clarification, additional information, or confirmation.
                Each question can optionally provide a list of suggested options for the user to choose from.
                The user may select an option or provide their own free-text answer for each question.
                The answers will be returned as a JSON object mapping question IDs to the user's responses.
            """.trimIndent().replace("\n", " "),
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("questions", buildJsonObject {
                            put("type", "array")
                            put("description", "List of questions to ask the user")
                            put("items", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("id", buildJsonObject {
                                        put("type", "string")
                                        put("description", "Unique identifier for this question")
                                    })
                                    put("question", buildJsonObject {
                                        put("type", "string")
                                        put("description", "The question text to display to the user")
                                    })
                                    put("options", buildJsonObject {
                                        put("type", "array")
                                        put(
                                            "description",
                                            "Optional list of suggested options for the user to choose from"
                                        )
                                        put("items", buildJsonObject {
                                            put("type", "string")
                                        })
                                    })
                                    put("selection_type", buildJsonObject {
                                        put("type", "string")
                                        put(
                                            "enum",
                                            kotlinx.serialization.json.buildJsonArray {
                                                add("text")
                                                add("single")
                                                add("multi")
                                            }
                                        )
                                        put(
                                            "description",
                                            "Answer type: text (free text input, default), single (select exactly one option), multi (select one or more options)"
                                        )
                                    })
                                })
                                put("required", kotlinx.serialization.json.buildJsonArray {
                                    add("id")
                                    add("question")
                                })
                            })
                        })
                    },
                    required = listOf("questions")
                )
            },
            needsApproval = { true },
            execute = {
                // Reached only when no human-in-the-loop surface intercepted this call. The
                // in-app question card and the Telegram clarify flow both handle ask_user
                // before execute() runs; any other context (cron jobs, sub-agents) has nobody
                // to answer right now. Instead of failing — which pushed the model into
                // restating the question in prose and then guessing — the call parks: the
                // question stays in the conversation as a tool result, the turn ends, and the
                // run is recorded as waiting for a person. The user opens the conversation
                // and answers there; that reply resumes the work under the same context.
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("status", "ask_user_pending")
                            put(
                                "detail",
                                "No interactive surface is available in this context. The question " +
                                    "is now recorded in this conversation. End your turn and wait " +
                                    "for the user's reply here; do not repeat the question in prose " +
                                    "and do not proceed on an assumption."
                            )
                        }.toString()
                    )
                )
            }
        )
    }

    fun getTools(
        options: List<LocalToolOption>,
        invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
        disabledToolNames: Set<String> = emptySet(),
        /**
         * 调用方助手绑定的工作区。`vector_index` 用它解析文件路径；其它组不读它。
         * 走参数而不是 [ToolInvocationContext]，因为同一个助手的所有调用点（聊天、cron、
         * workflow）共享同一个 workspaceId，它属于助手而不是某一次调用。
         */
        workspaceId: String? = null,
        /**
         * 清单模式：只列目录、不装配给模型。
         *
         * 设置页的「本地工具」/审批页/专家调色板都是这个用法——它们要展示「这个组里有哪几个
         * 工具」，而不是「此刻能不能调」。没装向量模型时 [LocalToolOption.VectorIndex] 的
         * 四个工具仍要出现在清单里（否则组行显示 0 个工具、也无法预配置），只是真正的工具面
         * 不会注册它们。
         */
        inventory: Boolean = false,
    ): List<Tool> {
        val tools = mutableListOf<Tool>()
        tools.add(sideReviewTool(settingsStore))
        if (options.contains(LocalToolOption.JavascriptEngine)) {
            tools.add(javascriptTool)
        }
        if (options.contains(LocalToolOption.TimeInfo)) {
            tools.add(timeTool)
        }
        if (options.contains(LocalToolOption.Clipboard)) {
            tools.add(clipboardTool)
        }
        if (options.contains(LocalToolOption.Tts)) {
            tools.add(ttsTool)
        }
        if (options.contains(LocalToolOption.AskUser)) {
            tools.add(askUserTool)
        }
        if (options.contains(LocalToolOption.Secrets)) {
            tools.add(requestSecretTool())
            tools.add(secretListTool(agentSecretsStore))
            tools.add(secretDeleteTool(agentSecretsStore))
        }
        if (options.contains(LocalToolOption.Battery)) {
            tools.add(batteryTool(context))
        }

        if (options.contains(LocalToolOption.Canvas)) {
            tools.add(canvasTool(context))
            tools.add(canvasReadTool(context))
        }

        if (options.contains(LocalToolOption.UsageLedger)) {
            tools.add(me.rerere.myagent.data.usage.usageExportTool(usageRecordDao))
            tools.add(me.rerere.myagent.data.usage.usageGetPricesTool(settingsStore))
            tools.add(me.rerere.myagent.data.usage.usageSetPricesTool(settingsStore, agentRunRepository))
        }
        if (options.contains(LocalToolOption.AudioInfo)) {
            tools.add(audioInfoTool(context))
        }
        if (options.contains(LocalToolOption.TelephonyInfo)) {
            tools.add(telephonyInfoTool(context))
        }
        if (options.contains(LocalToolOption.WifiInfo)) {
            tools.add(wifiInfoTool(context))
        }
        if (options.contains(LocalToolOption.Sensors)) {
            tools.add(listSensorsTool(context))
            tools.add(readSensorTool(context))
        }
        if (options.contains(LocalToolOption.StorageInfo)) {
            tools.add(storageTool(context))
        }
        if (options.contains(LocalToolOption.Toast)) {
            tools.add(toastTool(context, invocationContext, interactiveToolStreamer))
        }
        if (options.contains(LocalToolOption.Notification)) {
            tools.add(notificationTool(context, invocationContext, interactiveToolStreamer))
        }
        if (options.contains(LocalToolOption.Share)) {
            tools.add(shareTool(context, invocationContext, interactiveToolStreamer))
        }
        if (options.contains(LocalToolOption.Torch)) {
            tools.add(torchTool(context))
        }
        if (options.contains(LocalToolOption.Vibrate)) {
            tools.add(vibrateTool(context))
        }
        if (options.contains(LocalToolOption.Brightness)) {
            tools.add(getBrightnessTool(context))
            tools.add(setBrightnessTool(context, invocationContext, interactiveToolStreamer))
        }
        if (options.contains(LocalToolOption.Volume)) {
            tools.add(getVolumeTool(context))
            tools.add(setVolumeTool(context, invocationContext, interactiveToolStreamer))
        }
        if (options.contains(LocalToolOption.MediaPlayer)) {
            tools.add(playMediaTool(context, invocationContext, interactiveToolStreamer))
            tools.add(stopMediaTool(context))
            tools.add(pauseMediaTool(context))
            tools.add(resumeMediaTool(context))
            tools.add(seekMediaTool(context))
            tools.add(getMediaStatusTool())
        }
        if (options.contains(LocalToolOption.MediaScanner)) {
            tools.add(mediaScannerTool(context))
        }
        if (options.contains(LocalToolOption.Download)) {
            tools.add(downloadTool(context))
            tools.add(writeTextFileTool(context))
        }
        if (options.contains(LocalToolOption.Location)) {
            tools.add(locationTool(context))
        }
        if (options.contains(LocalToolOption.Contacts)) {
            tools.add(searchContactsTool(context))
            tools.add(listContactsTool(context))
        }
        if (options.contains(LocalToolOption.CallLog)) {
            tools.add(callLogTool(context))
        }
        if (options.contains(LocalToolOption.SmsInbox)) {
            tools.add(listSmsInboxTool(context))
            tools.add(searchSmsTool(context))
        }
        if (options.contains(LocalToolOption.CameraPhoto)) {
            tools.add(cameraPhotoTool(context, cameraResultBuffer))
        }
        if (options.contains(LocalToolOption.MicRecorder)) {
            tools.add(micRecorderTool(context))
        }
        if (options.contains(LocalToolOption.SpeechToText)) {
            tools.add(speechToTextTool(context))
            // File transcription (mic-free) rides the same toggle: audio is decoded in-process
            // and handed to the platform recognizer, so it needs no extra backend.
            tools.add(transcribeAudioFileTool(context))
            // recognizer_status is a free read-only pre-flight probe — no approval needed.
            tools.add(recognizerStatusTool(context))
        }
        if (options.contains(LocalToolOption.Fingerprint)) {
            tools.add(fingerprintTool(context, biometricResultBuffer))
        }
        if (options.contains(LocalToolOption.Ssh)) {
            tools.add(sshExecTool(context, agentSecretsStore))
            tools.add(saveSshHostTool(sshHostRepository, agentSecretsStore))
            tools.add(listSshHostsTool(sshHostRepository))
            tools.add(deleteSshHostTool(sshHostRepository))
            tools.add(sshExecSavedTool(context, sshHostRepository, agentSecretsStore))
            tools.add(sshUploadTool(context, sshHostRepository))
            tools.add(sshDownloadTool(context, sshHostRepository))
            tools.add(forgetSshHostKeyTool(context))
            // Code intelligence and debugging on the same saved hosts. These are the tools that
            // answer semantic questions (diagnostics, definitions, references, safe renames) and
            // drive a real debugger remotely; text search and ssh_exec cannot.
            tools.add(remoteLspTool(context, sshHostRepository))
            tools.add(remoteDebugTool(context, sshHostRepository))
        }
        if (options.contains(LocalToolOption.Shizuku)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.shizukuExecTool(context))
        }
        if (options.contains(LocalToolOption.VirtualDisplay)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.virtualDisplayCreateTool(context))
            tools.add(me.rerere.myagent.data.ai.tools.local.virtualDisplayDestroyTool())
            tools.add(me.rerere.myagent.data.ai.tools.local.virtualDisplayListTool())
            tools.add(me.rerere.myagent.data.ai.tools.local.virtualDisplayLaunchTool(context))
            tools.add(me.rerere.myagent.data.ai.tools.local.virtualDisplayTapTool(context))
            tools.add(me.rerere.myagent.data.ai.tools.local.virtualDisplaySwipeTool(context))
            tools.add(me.rerere.myagent.data.ai.tools.local.virtualDisplayKeyTool(context))
            tools.add(me.rerere.myagent.data.ai.tools.local.virtualDisplayTextTool(context))
        }
        if (options.contains(LocalToolOption.TelegramBot)) {
            tools.add(telegramSetTokenTool(telegramBotPreferences, telegramBotClient))
            tools.add(telegramStatusTool(context, telegramBotPreferences, telegramBotClient))
            tools.add(telegramEnableTool(context, telegramBotPreferences))
            tools.add(telegramDisableTool(context, telegramBotPreferences))
            tools.add(telegramAddWhitelistTool(telegramBotPreferences))
            tools.add(telegramRemoveWhitelistTool(telegramBotPreferences))
            tools.add(telegramSetDefaultChatTool(telegramBotPreferences))
            tools.add(telegramSetAssistantTool(telegramBotPreferences))
            tools.add(telegramSendMessageTool(telegramBotPreferences, telegramBotClient))
            tools.add(telegramSendPhotoTool(telegramBotPreferences, telegramBotClient))
            tools.add(telegramSendDocumentTool(telegramBotPreferences, telegramBotClient))
            tools.add(telegramSetCommandsTool(telegramBotPreferences, telegramBotClient))
            tools.add(telegramGetCommandsTool(telegramBotClient))
            tools.add(telegramDeleteCommandsTool(telegramBotPreferences, telegramBotClient))
        }
        if (options.contains(LocalToolOption.CronJobs)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.scheduleJobTool(scheduledJobRepository, cronJobScheduler, settingsStore,
                knownToolNamesProvider = { tools.map { it.name } }))
            tools.add(me.rerere.myagent.data.ai.tools.local.listJobsTool(scheduledJobRepository))
            tools.add(me.rerere.myagent.data.ai.tools.local.deleteJobTool(scheduledJobRepository, scheduledJobRunRepository, cronJobScheduler))
            tools.add(me.rerere.myagent.data.ai.tools.local.pauseJobTool(scheduledJobRepository, cronJobScheduler))
            tools.add(me.rerere.myagent.data.ai.tools.local.resumeJobTool(scheduledJobRepository, cronJobScheduler))
            tools.add(me.rerere.myagent.data.ai.tools.local.triggerJobNowTool(scheduledJobRepository, cronJobScheduler))
            tools.add(me.rerere.myagent.data.ai.tools.local.getJobHistoryTool(scheduledJobRepository, scheduledJobRunRepository))
        }
        if (options.contains(LocalToolOption.ScreenAutomation)) {
            tools.add(tapTool(invocationContext, interactiveToolStreamer))
            tools.add(longPressTool(invocationContext, interactiveToolStreamer))
            tools.add(swipeTool(invocationContext, interactiveToolStreamer))
            tools.add(readWindowTreeTool(invocationContext, interactiveToolStreamer))
            tools.add(findNodeTool(invocationContext, interactiveToolStreamer))
            tools.add(clickNodeTool(invocationContext, interactiveToolStreamer))
            tools.add(me.rerere.myagent.data.ai.tools.local.setTextTool(invocationContext, interactiveToolStreamer))
            tools.add(scrollTool(invocationContext, interactiveToolStreamer))
            tools.add(globalActionTool(invocationContext, interactiveToolStreamer))
            tools.add(takeScreenshotTool(context))  // take_screenshot IS the screenshot; skip auto-stream
            tools.add(me.rerere.myagent.data.ai.tools.local.wakeScreenTool(context))
        }
        if (options.contains(LocalToolOption.AppLauncher)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.launchAppTool(context, invocationContext, interactiveToolStreamer))
            tools.add(me.rerere.myagent.data.ai.tools.local.listInstalledAppsTool(context))
            tools.add(me.rerere.myagent.data.ai.tools.local.listAppActivitiesTool(context))
            tools.add(me.rerere.myagent.data.ai.tools.local.launchActivityTool(context, invocationContext, interactiveToolStreamer))
            tools.add(me.rerere.myagent.data.ai.tools.local.openUrlTool(context, invocationContext, interactiveToolStreamer))
        }
        if (options.contains(LocalToolOption.NotificationListener)) {
            tools.add(listRecentNotificationsTool())
            tools.add(listActiveNotificationsTool())
            tools.add(dismissNotificationTool())
            tools.add(notificationActionClickTool())
            tools.add(notificationReplyTool())
            tools.add(notificationStatusTool(notificationListenerPreferences, telegramBotPreferences))
        }
        if (options.contains(LocalToolOption.Files)) {
            tools.add(listFilesTool())
            tools.add(readFileTool())
            tools.add(writeBinaryFileTool())
            tools.add(deleteFileTool())
            tools.add(moveFileTool())
            tools.add(copyFileTool())
            tools.add(createDirectoryTool())
            tools.add(fileInfoTool())
            tools.add(findFilesTool())
            tools.add(showImageTool(context, invocationContext.modelCanSeeImages))  // inline image display; no separate auto-stream needed
            tools.add(openFileTool(context, invocationContext, interactiveToolStreamer))
            // Batch ops (item 5.5) — list-or-glob copy / move / delete. Same toggle group
            // as the single-path file tools; every path still goes through PathSafetyGuard.
            tools.add(batchCopyTool())
            tools.add(batchMoveTool())
            tools.add(batchDeleteTool())
        }
        if (options.contains(LocalToolOption.McpControl)) {
            tools.add(me.rerere.myagent.data.ai.mcp.control.mcpListTool(settingsStore, mcpManager))
            tools.add(me.rerere.myagent.data.ai.mcp.control.mcpGetTool(settingsStore, mcpManager))
            tools.add(me.rerere.myagent.data.ai.mcp.control.mcpAddTool(settingsStore, mcpManager))
            tools.add(me.rerere.myagent.data.ai.mcp.control.mcpUpdateTool(settingsStore, mcpManager))
            tools.add(me.rerere.myagent.data.ai.mcp.control.mcpDeleteTool(settingsStore, mcpManager))
            tools.add(me.rerere.myagent.data.ai.mcp.control.mcpSetEnabledTool(settingsStore, mcpManager))
            tools.add(me.rerere.myagent.data.ai.mcp.control.mcpTestTool(settingsStore, mcpManager))
            tools.add(me.rerere.myagent.data.ai.mcp.control.mcpListToolsTool(settingsStore, mcpManager))
            tools.add(me.rerere.myagent.data.ai.mcp.control.mcpSetToolApprovalTool(settingsStore))
        }
        if (options.contains(LocalToolOption.ExternalAutomation)) {
            tools.add(me.rerere.myagent.automation.externalAutomationStatusTool(externalAutomationConfig))
            tools.add(me.rerere.myagent.automation.externalAutomationSetEnabledTool(externalAutomationConfig))
            tools.add(me.rerere.myagent.automation.externalAutomationAddTrustedPackageTool(externalAutomationConfig))
            tools.add(me.rerere.myagent.automation.externalAutomationRemoveTrustedPackageTool(externalAutomationConfig))
        }
        if (options.contains(LocalToolOption.Reliability)) {
            tools.add(me.rerere.myagent.reliability.generateBugReportTool(context, bugReportBuilder))
        }
        if (options.contains(LocalToolOption.SubAgents)) {
            // Pass the caller context so the recursion guard inside SubAgentEngine.dispatch
            // can fire — the dispatch tool itself can't read its own coroutine context, but
            // ChatService / cron / workflow / external-automation know who's calling at the
            // moment they construct the tool list. The expert list comes from the library's
            // blocking snapshot (this factory is not suspend), so the `agent` parameter and the
            // names it advertises always describe the current roster.
            val definitions = agentDefinitionRepository.snapshotBlocking()
            // NEVER profile: dispatch tool is not registered (engine also refuses);
            // list/get/cancel/create/update/delete stay so the user can still manage runs.
            if (me.rerere.myagent.subagent.SubAgentDispatchProfileRules
                    .isDispatchEnabled(
                        me.rerere.myagent.subagent.SubAgentDispatchProfileRules.getLiveDispatchProfile()
                    )
            ) {
                tools.add(
                    me.rerere.myagent.subagent.subagentDispatchTool(
                        subAgentEngine,
                        invocationContext,
                        definitions,
                    )
                )
            }
            tools.add(me.rerere.myagent.subagent.subagentListTool(subAgentRegistry, definitions))
            // P2-06b — the roster write tools. Registered alongside the reads; each one prompts
            // per call and refuses outright in a headless conversation.
            tools.add(
                me.rerere.myagent.subagent.subagentCreateTool(
                    agentDefinitionRepository,
                    agentRunRepository,
                    settingsStore,
                    invocationContext,
                )
            )
            tools.add(
                me.rerere.myagent.subagent.subagentUpdateTool(
                    agentDefinitionRepository,
                    agentRunRepository,
                    settingsStore,
                    invocationContext,
                )
            )
            tools.add(
                me.rerere.myagent.subagent.subagentDeleteTool(
                    agentDefinitionRepository,
                    agentRunRepository,
                    invocationContext,
                )
            )
            tools.add(me.rerere.myagent.subagent.subagentGetTool(subAgentRegistry))
            tools.add(me.rerere.myagent.subagent.subagentCancelTool(subAgentRegistry))
        }
        if (options.contains(LocalToolOption.CostGuards)) {
            tools.add(me.rerere.myagent.costguards.checkTokenUsageTool(settingsStore, conversationRepo))
        }
        if (options.contains(LocalToolOption.SkillImport)) {
            tools.add(me.rerere.myagent.skills.skillInstallFromUrlTool(skillUrlImporter, skillManager))
            tools.add(me.rerere.myagent.skills.skillInstallFromTextTool(skillUrlImporter, skillManager))
        }
        if (options.contains(LocalToolOption.JsSkills)) {
            tools.add(me.rerere.myagent.skills.js.runJsTool(
                context, skillManager, jsSkillRunner, skillSecretsStore,
            ))
        }
        if (options.contains(LocalToolOption.SystemIntents)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.createCalendarEventTool(context, invocationContext, interactiveToolStreamer))
            tools.add(me.rerere.myagent.data.ai.tools.local.createContactTool(context, invocationContext, interactiveToolStreamer))
            tools.add(me.rerere.myagent.data.ai.tools.local.sendEmailIntentTool(context, invocationContext, interactiveToolStreamer))
            tools.add(me.rerere.myagent.data.ai.tools.local.sendSmsIntentTool(context, invocationContext, interactiveToolStreamer))
            tools.add(me.rerere.myagent.data.ai.tools.local.openWifiSettingsTool(context, invocationContext, interactiveToolStreamer))
            tools.add(me.rerere.myagent.data.ai.tools.local.showLocationOnMapTool(context, invocationContext, interactiveToolStreamer))
        }
        if (options.contains(LocalToolOption.Workflows)) {
            // workflow_create persists the authoringAssistantId from [context] so the
            // engine can resolve the right tool surface at fire time (not "any assistant
            // with the Workflows toggle on", which is non-deterministic across UI reorder).
            tools.add(me.rerere.myagent.workflow.tools.workflowCreateTool(
                workflowRepository,
                knownToolNamesProvider = { tools.map { it.name } },
                callerContext = invocationContext,
            ))
            tools.add(me.rerere.myagent.workflow.tools.workflowListTool(workflowRepository))
            tools.add(me.rerere.myagent.workflow.tools.workflowGetTool(workflowRepository))
            tools.add(me.rerere.myagent.workflow.tools.workflowUpdateTool(
                workflowRepository,
                knownToolNamesProvider = { tools.map { it.name } },
                callerContext = invocationContext,
            ))
            tools.add(me.rerere.myagent.workflow.tools.workflowDeleteTool(workflowRepository))
            tools.add(me.rerere.myagent.workflow.tools.workflowSetEnabledTool(workflowRepository))
            tools.add(me.rerere.myagent.workflow.tools.workflowRunTool(workflowEngine, workflowRepository))
        }
        if (options.contains(LocalToolOption.Browser)) {
            // Per-tool registration. The user can grant only the tools they trust — read
            // tools default ON, write tools default OFF (see BrowserToolDefaults.DEFAULT_ENABLED).
            // snapshotBlocking() reads DataStore once; steady-state cost is microseconds because
            // DataStore caches the latest Preferences instance after the first decode.
            val browserPrefs = browserPreferences.snapshotBlocking()
            me.rerere.myagent.browser.BrowserToolDefaults.ALL_TOOLS.forEach { name ->
                if (browserPrefs[name] == true) {
                    me.rerere.myagent.data.ai.tools.local.createBrowserTool(
                        toolName = name,
                        context = context,
                        // Pass 3: thread the caller context so browser_open can pick the
                        // foreground vs headless mode by reading HeadlessConversations.
                        invocationContext = invocationContext,
                    )?.let { tools.add(it) }
                }
            }
        }
        // web_fetch/web_extract are always-on unless disabled in Search settings, no
        // per-assistant toggle. They are in [LocalToolFilter.UNGROUPED_TOOL_NAMES]: a
        // per-group inventory must not present them as that group's tools.
        if (settingsStore.settingsFlow.value.enableWebFetchTools) {
            tools.add(webFetchTool(okHttpClient))
            tools.add(webExtractTool(okHttpClient))
        }
        // Phase 25 — Phase 3 second cut + ExternalStorage + Archive.
        if (options.contains(LocalToolOption.SmsSend)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.smsSendTool(context))
        }
        if (options.contains(LocalToolOption.Wallpaper)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.setWallpaperTool(context))
        }
        if (options.contains(LocalToolOption.Keystore)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.keystoreGenerateKeyTool())
            tools.add(me.rerere.myagent.data.ai.tools.local.keystoreSignTool())
            tools.add(me.rerere.myagent.data.ai.tools.local.keystoreVerifyTool())
            tools.add(me.rerere.myagent.data.ai.tools.local.keystoreEncryptTool())
            tools.add(me.rerere.myagent.data.ai.tools.local.keystoreDecryptTool())
            tools.add(me.rerere.myagent.data.ai.tools.local.keystoreDeleteKeyTool())
            tools.add(me.rerere.myagent.data.ai.tools.local.keystoreListKeysTool())
        }
        if (options.contains(LocalToolOption.Nfc)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.nfcReadTagTool(context, nfcResultBuffer, invocationContext))
            tools.add(me.rerere.myagent.data.ai.tools.local.nfcWriteTagTool(context, nfcResultBuffer, invocationContext))
        }
        if (options.contains(LocalToolOption.ExternalStorage)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.listStorageVolumesTool(context))
            tools.add(me.rerere.myagent.data.ai.tools.local.listGrantedDirectoriesTool(context, storageVolumeGrantStore))
            tools.add(me.rerere.myagent.data.ai.tools.local.grantDirectoryAccessTool(
                context, storageVolumeGrantStore, safPickerResultBuffer, invocationContext,
            ))
        }
        if (options.contains(LocalToolOption.Archive)) {
            tools.add(me.rerere.myagent.data.ai.tools.local.zipFilesTool(context))
            tools.add(me.rerere.myagent.data.ai.tools.local.unzipFileTool(context))
            tools.add(me.rerere.myagent.data.ai.tools.local.listZipContentsTool(context))
        }
        if (options.contains(LocalToolOption.KeyboardControl)) {
            // Drives the active text field through the co-signed agent-keyboard IME.
            // Write tools are approval-gated via ToolApprovalDefaults; the two read tools
            // (keyboard_read_field, keyboard_editor_info) are not.
            tools.add(keyboardTypeTool(keyboardApiClient))
            tools.add(keyboardReadFieldTool(keyboardApiClient))
            tools.add(keyboardPressKeyTool(keyboardApiClient))
            tools.add(keyboardDeleteTool(keyboardApiClient))
            tools.add(keyboardClearTool(keyboardApiClient))
            tools.add(keyboardEditorInfoTool(keyboardApiClient))
            tools.add(keyboardSetCursorTool(keyboardApiClient))
            tools.add(keyboardSelectRangeTool(keyboardApiClient))
            // 键盘自维护（同签名的 CyIME）：查状态、读写 Rime 配置、重新部署、读日志。
            tools.add(cyimeMaintainTool(me.rerere.myagent.data.keyboard.MaintenanceClient(context)))
        }
        if (options.contains(LocalToolOption.ImageGeneration)) {
            // P2-33 image generation tools
            tools.add(
                generateImageTool(
                    settingsStore = settingsStore,
                    providerManager = providerManager,
                    filesManager = filesManager,
                    genMediaRepository = genMediaRepository,
                    modelCanSeeImages = invocationContext.modelCanSeeImages,
                )
            )
            tools.add(
                editImageTool(
                    settingsStore = settingsStore,
                    providerManager = providerManager,
                    filesManager = filesManager,
                    genMediaRepository = genMediaRepository,
                    modelCanSeeImages = invocationContext.modelCanSeeImages,
                )
            )
        }
        if (options.contains(LocalToolOption.VideoGeneration)) {
            // P2-33b video generation tool
            tools.add(
                generateVideoTool(
                    settingsStore = settingsStore,
                    providerManager = providerManager,
                    filesManager = filesManager,
                    genMediaRepository = genMediaRepository,
                    modelCanSeeVideos = invocationContext.modelCanSeeVideos,
                )
            )
        }
        if (options.contains(LocalToolOption.VectorIndex)) {
            // 工具面：全局「向量索引模型」开关是总闸——没装模型时这四个工具只会返回「先装
            // 模型」的错误，注册它们等于每轮白送四份 schema。清单（inventory）例外：设置页
            // 要能看见组里有什么、能逐工具关掉，和此刻能不能调是两件事。
            if (inventory || settingsStore.settingsFlow.value.embeddingEnabled) {
                tools.addAll(
                    me.rerere.myagent.data.vector.VectorTools.build(vectorStore, workspaceId)
                )
            }
        }
        if (options.contains(LocalToolOption.ModelControl)) {
            // P2-37 — the model roster. The read side is free (settings → text); the three
            // writes are in the recommended blacklist set (ToolApprovalDefaults.DANGEROUS_TOOLS)
            // and are refused outright in a headless run via
            // HeadlessToolApprovalPolicy.MODEL_WRITE_TOOL_NAMES.
            tools.add(me.rerere.myagent.data.ai.model.modelListTool(settingsStore))
            tools.add(me.rerere.myagent.data.ai.model.modelAddTool(settingsStore, agentRunRepository))
            tools.add(me.rerere.myagent.data.ai.model.modelUpdateTool(settingsStore, agentRunRepository))
            tools.add(me.rerere.myagent.data.ai.model.modelDeleteTool(settingsStore, agentRunRepository))
        }
        // 助手配置自管理：让模型读取/修改自己助手的 systemPrompt、技能开关与全局的模式注入/世界书。
        // assistantId 来自调用方注入的 ToolInvocationContext；createTools 对 null 上下文一律拒绝。
        if (options.contains(LocalToolOption.AssistantConfig)) {
            tools.addAll(AssistantConfigTools.createTools(
                settingsStore = settingsStore,
                skillManager = skillManager,
                assistantId = invocationContext.callerAssistantId,
            ))
        }
        // Blacklist era: every tool is routed through the runtime approval decision
        // (ChatService.isToolAutoApproved → ToolApprovalPolicy), so `needsApproval` is true
        // for every tool — nothing may bypass the decision. Whether a tool actually asks is
        // decided there, from the user's blacklist plus the non-waivable floor; the default
        // (empty blacklist) is that nothing asks.
        //
        // `ask_user` / `request_secret` are human-input requests rather than capabilities:
        // they keep their own needsApproval and pause on dedicated cards.
        // P2-02 - drop the names the assistant opted out of, IN PLACE: workflow_create was
        // built above with a knownToolNamesProvider closure over this very list, so it must
        // not advertise a tool that is no longer on the surface. An empty set mutates nothing.
        LocalToolFilter.removeDisabled(tools, LocalToolFilter.applicableDisabledNames(disabledToolNames))

        return tools.map { t ->
            val withApproval = if (
                t.name == ToolApprovalPolicy.ASK_USER_TOOL_NAME ||
                t.name == REQUEST_SECRET_TOOL_NAME
            ) {
                t
            } else {
                t.copy(needsApproval = { true })
            }
            addHumanErrorEnvelopes(appendTopToolExample(withApproval))
        }
    }

    companion object {
        /**
         * Tools that are always registered but deliberately withheld from the per-assistant
         * individual-tool list. There is nothing to toggle here: app updates are built-in,
         * and `web_fetch` / `web_extract` are the Search-settings switch. Same set the
         * palette drops, so a group row and a palette row cannot disagree.
         */
        val HIDDEN_TOOL_NAMES: Set<String> = LocalToolFilter.UNGROUPED_TOOL_NAMES
    }
}
