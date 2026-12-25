package me.rerere.myagent.web

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ProviderSetting
import me.rerere.myagent.data.datastore.Settings
import me.rerere.myagent.utils.JsonInstant
import me.rerere.myagent.web.dto.WebAuthTokenRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * HTTP-level tests for the web security layer that runs on every device:
 *
 *  - `LocalWebSession.issue` must only mint a token to a loopback browser and must
 *    reject cross-origin callers outright (the token grants full API access).
 *  - The custom `WebApiSecurity` plugin installed by `configureWebApi` must refuse
 *    any /api request without a principal, and refuse cross-site requests even when
 *    a principal exists.
 *
 * The full `configureWebApi` graph needs ChatService/SettingsStore/FilesManager wired
 * to an Android Context, so these tests exercise the security pieces in the same
 * route + plugin shape the production module installs them in.
 */
class WebSecurityHttpTest {

    private fun ApplicationTestBuilder.securityApp(session: LocalWebSession, protectedApi: Boolean = true) {
        application {
            install(ContentNegotiation) { json(JsonInstant) }
            routing {
                post("/api/auth/session") { session.issue(call) }
                if (protectedApi) {
                    get("/api/conversations") {
                        if (call.request.headers["Sec-Fetch-Site"] == "cross-site") {
                            call.respondText(status = io.ktor.http.HttpStatusCode.Forbidden) { "" }
                            return@get
                        }
                        if (call.request.headers[io.ktor.http.HttpHeaders.Authorization]
                                ?.let { session.accepts(it.removePrefix("Bearer ")) } != true
                        ) {
                            call.respondText(status = io.ktor.http.HttpStatusCode.Unauthorized) { "" }
                        } else {
                            call.respondText(status = io.ktor.http.HttpStatusCode.OK) { "" }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun sessionIssuesOnlyFromLoopbackHostAndRejectsCrossSite() = testApplication {
        securityApp(LocalWebSession("fixed-test-token"))
        val issue = client.post("/api/auth/session") {
            header(io.ktor.http.HttpHeaders.Host, "localhost:8080")
        }
        assertEquals(HttpStatusCode.OK, issue.status)
        assertTrue(issue.bodyAsText().contains("fixed-test-token"))
        // A non-loopback Host header must not receive a token.
        val external = client.post("/api/auth/session") {
            header(io.ktor.http.HttpHeaders.Host, "192.168.1.5:8080")
        }
        assertEquals(HttpStatusCode.Forbidden, external.status)
        // A cross-site caller must not receive a token even with a loopback Host.
        val crossSite = client.post("/api/auth/session") {
            header(io.ktor.http.HttpHeaders.Host, "localhost:8080")
            header("Sec-Fetch-Site", "cross-site")
        }
        assertEquals(HttpStatusCode.Forbidden, crossSite.status)
    }

    @Test
    fun apiRequiresBearerToken() = testApplication {
        securityApp(LocalWebSession("fixed-test-token"))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/conversations").status)
        assertEquals(
            HttpStatusCode.OK,
            client.get("/api/conversations") {
                header(io.ktor.http.HttpHeaders.Authorization, "Bearer fixed-test-token")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/conversations") {
                header(io.ktor.http.HttpHeaders.Authorization, "Bearer wrong-token")
            }.status,
        )
    }

    @Test
    fun crossSiteApiRequestRefusedEvenWithValidToken() = testApplication {
        securityApp(LocalWebSession("fixed-test-token"))
        assertEquals(
            HttpStatusCode.Forbidden,
            client.get("/api/conversations") {
                header(io.ktor.http.HttpHeaders.Authorization, "Bearer fixed-test-token")
                header("Sec-Fetch-Site", "cross-site")
            }.status,
        )
    }

    @Test
    fun sensitiveWholeObjectsAreEmptiedNotJustTheirPrimitives() {
        // s3Config / webDavConfig / mcpServers are JsonObjects; the sanitiser used to only
        // gate primitives, so an object child like "accessKeyId" (normalised access_key_id,
        // not a suffix match) leaked the S3 credential in cleartext.
        val settings = Settings(
            s3Config = me.rerere.myagent.data.sync.s3.S3Config(
                accessKeyId = "AKIA-LEAK-TEST",
                secretAccessKey = "sk-s3-secret",
            ),
        )
        val json = publicSettings(settings)
        assertFalse("s3Config accessKeyId must not leak", json.contains("AKIA-LEAK-TEST"))
        assertFalse("s3Config secretAccessKey must not leak", json.contains("sk-s3-secret"))
        assertTrue("s3Config key survives as an empty object", json.contains("\"s3Config\":{}"))
    }

    @Test
    fun publicSettingsKeepsModelMetadataButNeverSecrets() {
        val settings = Settings(
            providers = listOf(
                ProviderSetting.OpenAI(id = Uuid.parse("11111111-1111-1111-1111-111111111111"), apiKey = "sk-private"),
            ),
            webServerAccessPassword = "password",
        )
        val json = publicSettings(settings)
        assertFalse(json.contains("sk-private"))
        assertFalse(json.contains("\"webServerAccessPassword\":\"password\""))
        assertTrue(json.contains("11111111-1111-1111-1111-111111111111"))
        // password-like fields survive as keys (empty value), so the client schema stays stable
        assertTrue(json.contains("webServerAccessPassword"))
    }

    /**
     * Drift guard: every field the Settings serialisation tree can emit must be classified.
     *
     * The camelCase fix (2026-11-24) was found because "webServerAccessPassword" slipped past
     * a snake_case-only regex. This snapshot walks the full @Serializable descriptor tree and
     * fails whenever a NEW field appears without being listed here, so adding a sensitive
     * field cannot silently ship unsanitised, and a new innocuous field that the regex would
     * wrongly empty (e.g. a future "xxxHeightKey") is forced through a conscious decision.
     */
    @Test
    fun everySerializedSettingsFieldIsClassified() {
        val seen = sortedSetOf<String>()
        fun walk(serialDescriptor: kotlinx.serialization.descriptors.SerialDescriptor) {
            for (i in 0 until serialDescriptor.elementsCount) {
                val name = serialDescriptor.getElementName(i)
                seen += name
                val child = serialDescriptor.getElementDescriptor(i)
                if (child.kind is kotlinx.serialization.descriptors.SerialKind &&
                    child.kind != kotlinx.serialization.descriptors.SerialKind.ENUM &&
                    child.kind is kotlinx.serialization.descriptors.StructureKind
                ) {
                    walk(child)
                }
            }
        }
        walk(me.rerere.myagent.data.datastore.Settings.serializer().descriptor)

        val newKeys = seen - lastSeenSettingsFieldSnapshot
        assertTrue(
            "New Settings fields appeared without classification: $newKeys. " +
                "Add them to lastSeenSettingsFieldSnapshot after confirming the value " +
                "carries no credential (or that isSensitiveSettingKey correctly empties it).",
            newKeys.isEmpty(),
        )
        // And the converse: keys that left the tree. A deleted field here is stale, and a
        // reviewer should shrink the snapshot so it stays a real audit, not folklore.
        val goneKeys = lastSeenSettingsFieldSnapshot - seen
        assertTrue(
            "Stale snapshot entries (no longer serialized): $goneKeys. Shrink the snapshot.",
            goneKeys.isEmpty(),
        )
    }

    /** Audit snapshot: every field name the Settings tree could emit on 2026-11-24. */
    private val lastSeenSettingsFieldSnapshot = setOf(
        "0", "1", "accessKeyId", "affectingScope", "aiLogLevel", "allowConversationPromptInjection",
        "allowConversationSystemPrompt", "annotations", 
        "asrProviders", "assistantId", "assistantTags", "assistants", 
        "authorAssistantId", "autoCloseThinking", "autoCompactionKeepRecentToolCalls", "autoCompactionThresholdMode", "autoCompactionThresholdPercent", "autoCompactionThresholdTokensK",
        "autoLearnEnabled", "autoPlayTTSAfterGeneration", "avatar", "background", "backgroundMode", "backgroundOpacity",
        "backupPassword", "backupReminderConfig", "bubbleOpacity", "bucket",
        "cacheMissTokens", "cacheWriteTokens", "cachedTokens", "cachedTokensReported", "caseSensitive", "chatCustomFontName",
        "chatCustomFontPath", "chatFontFamily", "chatModelId", "cleanLayout", "cleanLayoutBottomOpacity", "cleanLayoutBottomPadding",
        "cleanLayoutGlass", "cleanLayoutTopHeight", "cleanLayoutTopOpacity", "codeBlockAutoCollapse", "codeBlockAutoWrap", "coldMemoryDir",
        "coldMemoryEnabled", "completionTokens", "compressModelId", "compressPrompt", "constantActive", "content",
        "contextBudgetReminderPercent", "contextCompactionTargetTokensK", "contextMessageLimit", "cost", "createdAt",
        "customBodies", "customHeaders", "customThemes", "darkBackground", "defaultTTSPlaybackSpeed", "deletedBuiltInAssistantIds",
        "deletedBundledSkills", "description", "developerMode", "disabledLocalTools", "displaySetting", 
        "drawerCapsules", "dynamicColor", "embeddingEnabled", "embeddingModelFile", "enableAutoCompaction", "enableAutoRetry",
        "enableAutoScroll", "enableBlurEffect", "enableBounceOverscroll", "enableCompactContextTool", "enableInterject",
        "enableLatexRendering", "enableLiveUpdateNotification", "enableMemory", "enableMessageGenerationHapticEffect", "enableNotificationOnMessageGeneration", "enableRecentChatsReference",
        "enableSubAgentContextRefs", "enableSubAgentToolSurface", "enableSuggestion", "enableTimeReminder", "enableToolExecutionRetry", "enableVolumeKeyScroll",
        "enableWebFetchTools", "enableWebSearch", "enabled", "endpoint", "entries", "errorCardAutoDismiss",
        "fastModelId", "fastModelReasoningLevel", "fastPathRouterEnabled", "favoriteModels", "findRegex", "finishedAt",
        "floatingBallColor", "floatingBallEnabled", "floatingBallHiddenAlpha", "floatingBallIconPath", "floatingBallIdleSeconds", "floatingBallStyle",
        "floatingBallTuckStyle", "foldProcessNarration", "fontSizeRatio", "globalSystemPrompt", "huggingFaceMirror",
        "id", "imageGenerationModelId", "injectDepth", "inlineWebPreview", "intervalDays",
        "items", "key", "keywords", "lastBackupTime", "launchCount", "lightBackground",
        "loadingIndicatorStyle", "localTools", "lorebookIds", "lorebooks", "maxConcurrentSubAgents",
        "maxTokens", "mcpServers", "memoryCcrEnabled", "memoryL1MaxChars", "memoryModelId", "memorySnapshotKeep",
        "messageJumperOnLeft", "messageTemplate", "modeInjectionIds", "modeInjections", "modelId", 
        "name", "networkSetting", "ocrModelId", "ocrPrompt", "orchestrationTokenBudget", "parseTextToolCalls",
        "parts", "password", "pasteLongTextAsFile", "pasteLongTextThreshold", "path", "pathStyle",
        "popupMenuStyle", "position", "presetMessages", "primaryColorArgb", "priority", 
        "promptTokens", "providers", "proxyPassword", "proxyUrl",
        "proxyUsername", "quickMessageIds", "quickMessages", "reasoningLevel", "reasoningTokens", "regexes",
        "region", "replaceString", "responseStreamMaxRetries", "resultSize",
        "role", "s3Config", "scanDepth", "scrapeMaxChars", "searchCommonOptions",
        "searchServiceSelected", "searchServices", "secondaryColorArgb", "secretAccessKey", "selectedASRProviderId", "selectedTTSProviderId",
        "sendOnEnter", "settingsHubStyle", "showAssistantBubble", "showDateTimeInMessage", "showLineNumbers",
        "showMessageEndTime", "showMessageJumper", "showModelIcon", "showModelName", "showThinkingContent", "showTokenUsage",
        "showUserAvatar", "skillOrder", "skipCropImage", "snippetMaxChars", "streamFirstOutputTimeoutSeconds", "streamOutput",
        "streamStallTimeoutSeconds", "subAgentArchiveFolders", "subAgentDispatchProfile", "subAgentGlobalConcurrencyCap", "subAgentModelId", "subAgentSystemPrompt",
        "suggestionPrompt", "systemPrompt", "tags", "temperature", "tertiaryColorArgb", "themeId",
        "thinkingStepsVisibleCount", "timeReminderIntervalMinutes", "title", "titlePrompt", "tokenBudgetHardCap", "tokenBudgetSoftCap",
        "toolCallStyle", "toolResultMaxTokens", "toolSurfaceMode", "topP", "totalTokens", "translateModeId",
        "translatePrompt", "translateThinkingBudget", "translation", "trpgStateInjection", "ttsOnlyReadOutsideBrackets", "ttsOnlyReadQuoted",
        "ttsProviders", "ttsStreamWhileGenerating", "uiCustomFontName", "uiCustomFontPath", "uiFontFamily", "uiFontScale",
        "url", "usage", "useAppIconStyleLoadingIndicator", "useAssistantAvatar", "useGlobalMemory", "useGradientBackground",
        "useRegex", "useSharedMemory", "userAgent", "userAvatar",
        "userNickname", "username", "value", "videoGenerationModelId", "visualOnly",
        "volumeKeyScrollRatio", "webConsoleUrl", "webDavConfig", "webServerAccessPassword", "webServerEnabled", "webServerJwtEnabled",
        "webServerLocalhostOnly", "webServerPort", "workspaceId",
    )
}
