package me.rerere.myagent

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import com.dokar.sonner.Toaster
import com.dokar.sonner.rememberToasterState
import kotlinx.serialization.Serializable
import me.rerere.myagent.data.datastore.SettingsStore
import me.rerere.myagent.data.datastore.DEFAULT_CODEX_PROVIDER_ID
import me.rerere.myagent.data.datastore.DEFAULT_GEMINI_OAUTH_PROVIDER_ID
import me.rerere.ai.provider.ProviderSetting
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import me.rerere.myagent.data.db.DatabaseMigrationTracker
import me.rerere.myagent.data.db.MigrationState
import me.rerere.myagent.data.event.AppEvent
import me.rerere.myagent.data.event.AppEventBus
import me.rerere.myagent.ui.activity.SafeModeActivity
import me.rerere.myagent.ui.components.ui.TTSController
import me.rerere.myagent.ui.context.LocalNavController
import me.rerere.myagent.ui.context.LocalASRState
import me.rerere.myagent.ui.context.LocalSettings
import me.rerere.myagent.ui.context.LocalSharedTransitionScope
import me.rerere.myagent.ui.context.LocalTTSState
import me.rerere.myagent.ui.context.LocalToaster
import me.rerere.myagent.ui.context.Navigator
import me.rerere.myagent.ui.hooks.readBooleanPreference
import me.rerere.myagent.ui.hooks.readStringPreference
import me.rerere.myagent.ui.hooks.rememberCustomTtsState
import me.rerere.myagent.ui.hooks.rememberCustomAsrState
import me.rerere.myagent.ui.pages.assistant.AssistantPage
import me.rerere.myagent.ui.pages.assistant.detail.AssistantBasicPage
import me.rerere.myagent.ui.pages.assistant.detail.AssistantDetailPage
import me.rerere.myagent.ui.pages.assistant.detail.AssistantExtensionsPage
import me.rerere.myagent.ui.pages.assistant.detail.AssistantLocalToolPage
import me.rerere.myagent.ui.pages.assistant.detail.AssistantMcpPage
import me.rerere.myagent.ui.pages.assistant.detail.AssistantMemoryPage
import me.rerere.myagent.ui.pages.assistant.detail.AssistantPromptPage
import me.rerere.myagent.ui.pages.assistant.detail.AssistantRequestPage
import me.rerere.myagent.ui.pages.backup.BackupPage
import me.rerere.myagent.ui.pages.chat.ChatPage
import me.rerere.myagent.ui.pages.debug.DebugPage
import me.rerere.myagent.ui.pages.developer.DeveloperPage
import me.rerere.myagent.ui.pages.extensions.ExtensionsPage
import me.rerere.myagent.ui.pages.extensions.PromptPage
import me.rerere.myagent.ui.pages.extensions.QuickMessagesPage
import me.rerere.myagent.ui.pages.extensions.plugins.PluginsPage
import me.rerere.myagent.ui.pages.extensions.plugins.PluginPanelPage
import me.rerere.myagent.ui.pages.extensions.skills.SkillDetailPage
import me.rerere.myagent.ui.pages.extensions.skills.SkillsPage
import me.rerere.myagent.ui.pages.gettingstarted.GETTING_STARTED_SEEN_KEY
import me.rerere.myagent.ui.pages.gettingstarted.GettingStartedPage
import me.rerere.myagent.ui.pages.gettingstarted.hasConfiguredModel
import me.rerere.myagent.ui.pages.extensions.workspace.WorkspaceDetailPage
import me.rerere.myagent.ui.pages.extensions.workspace.WorkspaceFileEditorPage
import me.rerere.myagent.ui.pages.extensions.workspace.WorkspacePage
import me.rerere.myagent.ui.pages.extensions.workspace.WorkspaceTerminalPage
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.myagent.ui.pages.favorite.FavoritePage
import me.rerere.myagent.ui.pages.history.HistoryPage
import me.rerere.myagent.ui.pages.imggen.ImageGenPage
import me.rerere.myagent.ui.pages.videogen.VideoGenPage
import me.rerere.myagent.ui.pages.log.LogPage
import me.rerere.myagent.ui.pages.search.SearchPage
import me.rerere.myagent.ui.pages.setting.SettingAboutPage
import me.rerere.myagent.ui.pages.setting.SettingAccessibilityPage
import me.rerere.myagent.ui.pages.setting.SettingFloatingBallPage
import me.rerere.myagent.ui.pages.setting.SettingNotificationsPage
import me.rerere.myagent.ui.pages.setting.SettingPermissionsPage
import me.rerere.myagent.ui.pages.setting.SettingPreferencesThemePage
import me.rerere.myagent.ui.pages.setting.SettingPreferencesNotificationPage
import me.rerere.myagent.ui.pages.setting.SettingPreferencesGeneralPage
import me.rerere.myagent.ui.pages.setting.SettingPreferencesNetworkPage
import me.rerere.myagent.ui.pages.setting.SettingPreferencesUIPage
import me.rerere.myagent.ui.pages.setting.SettingThemePage
import me.rerere.myagent.ui.pages.setting.SettingFilesPage
import me.rerere.myagent.ui.pages.setting.SettingMcpPage
import me.rerere.myagent.ui.pages.setting.SettingModelPage
import me.rerere.myagent.ui.pages.setting.SettingPage
import me.rerere.myagent.ui.pages.setting.SettingProviderDetailPage
import me.rerere.myagent.ui.pages.setting.SettingProviderPage
import me.rerere.myagent.ui.pages.setting.SettingSearchDetailPage
import me.rerere.myagent.ui.pages.setting.embedding.SettingEmbeddingPage
import me.rerere.myagent.ui.pages.setting.SettingSearchPage
import me.rerere.myagent.ui.pages.setting.SettingsSearchPage
import me.rerere.myagent.ui.pages.setting.SettingSpeechPage
import me.rerere.myagent.ui.pages.setting.SettingSubAgentsPage
import me.rerere.myagent.ui.pages.setting.agentruns.AgentRunsPage
// P2-32 ssh hosts page
import me.rerere.myagent.ui.pages.setting.SettingSshPage
import me.rerere.myagent.ui.pages.setting.SshTerminalPage
import me.rerere.myagent.ui.pages.setting.SettingSecretsPage
import me.rerere.myagent.ui.pages.setting.SettingTelegramPage
import me.rerere.myagent.ui.pages.setting.SettingWebPage
import me.rerere.myagent.ui.pages.share.handler.ShareHandlerPage
import me.rerere.myagent.ui.pages.stats.StatsPage
import me.rerere.myagent.ui.pages.translator.TranslatorPage
import me.rerere.myagent.ui.pages.webview.WebViewPage
import me.rerere.myagent.ui.theme.LocalDarkMode
import me.rerere.myagent.ui.theme.RikkahubTheme
import me.rerere.myagent.utils.CrashHandler
import me.rerere.myagent.utils.openUsageAccessSettings
import me.rerere.myagent.utils.resolveInitialChatStack
import okhttp3.OkHttpClient
import org.koin.android.ext.android.inject
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private const val TAG = "RouteActivity"
private const val ACTION_TRANSLATE = "me.rerere.myagent.action.TRANSLATE"

class RouteActivity : ComponentActivity() {
    companion object {
        const val EXTRA_OPEN_CODEX_SETTINGS = "open_codex_settings"
        const val EXTRA_OPEN_GEMINI_SETTINGS = "open_gemini_settings"

        /**
         * Content id of a page another window (the floating quick-chat panel) reached but cannot
         * show itself — it is a window over whatever app the user is in, with no nav stack of its
         * own. See [Screen.WebView] and `QuickChatActivity`.
         */
        const val EXTRA_OPEN_WEBVIEW_CONTENT = "open_webview_content"
    }

    private val okHttpClient by inject<OkHttpClient>()
    private val settingsStore by inject<SettingsStore>()
    private var navStack: MutableList<NavKey>? = null
    private val pendingIntents = ArrayDeque<Intent>()

    // Volume key listener registry — last registered handler wins
    internal val volumeKeyListeners = mutableListOf<(isVolumeUp: Boolean) -> Boolean>()

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val isVolumeUp = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> true
                KeyEvent.KEYCODE_VOLUME_DOWN -> false
                else -> return super.dispatchKeyEvent(event)
            }
            if (volumeKeyListeners.lastOrNull()?.invoke(isVolumeUp) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        disableNavigationBarContrast()
        super.onCreate(savedInstanceState)
        if (CrashHandler.hasCrashed(this)) {
            startActivity(Intent(this, SafeModeActivity::class.java))
            finish()
            return
        }
        if (savedInstanceState == null) {
            handleIntent(intent)
        }
        setContent {
            RikkahubTheme {
                @OptIn(coil3.annotation.ExperimentalCoilApi::class)
                setSingletonImageLoaderFactory { context ->
                    ImageLoader.Builder(context)
                        .crossfade(true)
                        .components {
                            add(OkHttpNetworkFetcherFactory(
                                callFactory = { okHttpClient },
                                cacheStrategy = { CacheControlCacheStrategy() },
                            ))
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                add(AnimatedImageDecoder.Factory())
                            } else {
                                add(GifDecoder.Factory())
                            }
                            add(SvgDecoder.Factory(scaleToDensity = true))
                        }
                        .build()
                }
                AppRoutes()
            }
        }
    }

    private fun disableNavigationBarContrast() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /**
     * 打开 OAuth 服务商详情页，必要时先补一行。
     *
     * 只在 id 缺失时创建，已有行（老用户从预置版本升上来、或删掉后重新登录）原样复用，
     * 不会覆盖已填的模型列表。
     */
    private fun openOAuthProvider(
        providerId: Uuid,
        backStack: MutableList<NavKey>,
        create: (Uuid) -> ProviderSetting,
    ) {
        val open = {
            val destination = Screen.SettingProviderDetail(providerId.toString())
            if (backStack.lastOrNull() != destination) backStack.add(destination)
        }
        if (settingsStore.settingsFlow.value.providers.any { it.id == providerId }) {
            open()
            return
        }
        lifecycleScope.launch {
            settingsStore.update { old ->
                if (old.providers.any { it.id == providerId }) old
                else old.copy(providers = old.providers + create(providerId))
            }
            open()
        }
    }

    private fun handleIntent(intent: Intent) {
        val backStack = navStack ?: run {
            // Compose hasn't created the nav back stack yet; process once it's ready.
            pendingIntents.addLast(intent)
            return
        }
        // OAuth 回调只知道「登录成功了」，靠稳定 id 找回对应的服务商行。应用不再预置服务商，
        // 所以用户第一次走登录时列表里根本没有这一行——不补建的话详情页找不到 id 会直接
        // return，用户看到的是「登录成功后闪回白屏」。补建在写入生效后再入栈，避免详情页
        // 先渲染一次空状态。
        if (intent.getBooleanExtra(EXTRA_OPEN_CODEX_SETTINGS, false)) {
            intent.removeExtra(EXTRA_OPEN_CODEX_SETTINGS)
            openOAuthProvider(DEFAULT_CODEX_PROVIDER_ID, backStack) { ProviderSetting.Codex(id = it) }
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_GEMINI_SETTINGS, false)) {
            intent.removeExtra(EXTRA_OPEN_GEMINI_SETTINGS)
            openOAuthProvider(DEFAULT_GEMINI_OAUTH_PROVIDER_ID, backStack) {
                ProviderSetting.GeminiOAuth(id = it)
            }
        }
        // A page the quick-chat panel could not open itself — tapping the eye on a code block
        // there. The panel hands the content id over rather than pushing the screen onto a stack
        // nothing renders, and the page is read back from the shared on-disk cache.
        intent.getStringExtra(EXTRA_OPEN_WEBVIEW_CONTENT)?.let { contentId ->
            val destination = Screen.WebView(contentId = contentId)
            if (backStack.lastOrNull() != destination) backStack.add(destination)
            intent.removeExtra(EXTRA_OPEN_WEBVIEW_CONTENT)
        }
        val destination = when (intent.action) {
            ACTION_TRANSLATE -> Screen.Translator
            Intent.ACTION_SEND -> Screen.ShareHandler(
                text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty(),
                streamUri = intent.getStringExtra(Intent.EXTRA_STREAM),
            )
            Intent.ACTION_PROCESS_TEXT -> Screen.ShareHandler(
                text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty(),
            )
            else -> intent.getStringExtra("conversationId")?.let { Screen.Chat(it) }
        }
        if (destination != null && backStack.lastOrNull() != destination) {
            backStack.add(destination)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    fun AppRoutes() {
        val toastState = rememberToasterState()
        val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
        val tts = rememberCustomTtsState()
        val asr = rememberCustomAsrState()
        val eventBus = koinInject<AppEventBus>()
        LaunchedEffect(tts) {
            eventBus.events.collect { event ->
                when (event) {
                    is AppEvent.Speak -> tts.speak(event.text)
                    is AppEvent.OpenUsageAccessSettings -> this@RouteActivity.openUsageAccessSettings()
                    is AppEvent.ChatGenerationUpdate -> Unit // 本 fork 使用自有的前台服务通知，不经事件总线消费
                    is AppEvent.ChatGenerationEnded -> Unit // 本 fork 使用自有的前台服务通知，不经事件总线消费
                }
            }
        }
        val migrationState by DatabaseMigrationTracker.state.collectAsStateWithLifecycle()

        // Resolve once per composition (not on every recomposition) so a later mutation of the
        // Intent's extras can't flip which rememberNavBackStack() branch below gets called.
        val deepLinkConversationId = remember { intent?.getStringExtra("conversationId") }
        val initialChatIds = remember {
            resolveInitialChatStack(
                deepLinkConversationId = deepLinkConversationId,
                createNewOnStart = readBooleanPreference("create_new_conversation_on_start", true),
                lastConversationId = readStringPreference("lastConversationId", null),
                newId = { Uuid.random().toString() },
            )
        }

        val backStack = if (initialChatIds.size > 1) {
            rememberNavBackStack(Screen.Chat(initialChatIds[0]), Screen.Chat(initialChatIds[1]))
        } else {
            rememberNavBackStack(Screen.Chat(initialChatIds[0]))
        }
        SideEffect {
            navStack = backStack
            while (pendingIntents.isNotEmpty()) {
                handleIntent(pendingIntents.removeFirst())
            }
        }

        // 行为记忆（UI 侧）：记录「进过哪个页面」。同一页面 10 分钟内只记一次（记录器内节流），
        // 写共用 scope，所以任何开启记忆的助手都能回忆「用户最近在翻哪些页面」。
        val behaviorRecorder = koinInject<me.rerere.myagent.data.behavior.BehaviorRecorder>()
        LaunchedEffect(backStack.lastOrNull()) {
            backStack.lastOrNull()?.let { screen ->
                // R8 会把嵌套类的 simpleName 变成 "Screen$Chat"；剥掉外层前缀，
                // 让同一种页面在纯包/调试包下用同一个键。
                val name = (screen::class.simpleName ?: "Screen").substringAfterLast('$')
                behaviorRecorder.recordPageVisit(name)
            }
        }

        // First-run guide. The stock app opens into an empty chat with no model, no tools and
        // no permissions — the usual "installed it, now what?" dead end. If the user has not
        // seen this guide and still has no usable model, push the checklist on top of the
        // initial chat so the very first screen a new install sees explains what to do.
        // Gated on `!settings.init` so we wait for the real settings, and on a single-entry
        // Chat stack so we never hijack a share / deep-link launch.
        val gettingStartedSeen = remember { readBooleanPreference(GETTING_STARTED_SEEN_KEY, false) }
        LaunchedEffect(settings.init) {
            if (!gettingStartedSeen && !settings.init && !settings.hasConfiguredModel() &&
                backStack.size == 1 && backStack.firstOrNull() is Screen.Chat
            ) {
                backStack.add(Screen.GettingStarted)
            }
        }

        SharedTransitionLayout {
            CompositionLocalProvider(
                LocalNavController provides Navigator(backStack),
                LocalSharedTransitionScope provides this,
                LocalSettings provides settings,
                LocalToaster provides toastState,
                LocalTTSState provides tts,
                LocalASRState provides asr,
            ) {
                Toaster(
                    state = toastState,
                    darkTheme = LocalDarkMode.current,
                    richColors = true,
                    alignment = Alignment.TopCenter,
                    showCloseButton = true,
                )
                TTSController()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { testTagsAsResourceId = true }
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    NavDisplay(
                        backStack = backStack,
                        entryDecorators = listOf(
                            rememberSaveableStateHolderNavEntryDecorator(),
                            rememberViewModelStoreNavEntryDecorator(),
                        ),
                        modifier = Modifier.fillMaxSize(),
                        onBack = { backStack.removeLastOrNull() },
                        transitionSpec = {
                            if (backStack.size == 1) fadeIn() togetherWith fadeOut()
                            else {
                                slideInHorizontally { it } togetherWith
                                    slideOutHorizontally { -it / 2 } + scaleOut(targetScale = 0.7f) + fadeOut()
                            }
                        },
                        popTransitionSpec = {
                            slideInHorizontally { -it / 2 } + scaleIn(initialScale = 0.7f) + fadeIn() togetherWith
                                slideOutHorizontally { it }
                        },
                        predictivePopTransitionSpec = {
                            slideInHorizontally { -it / 2 } + scaleIn(initialScale = 0.7f) + fadeIn() togetherWith
                                slideOutHorizontally { it }
                        },
                        entryProvider = entryProvider {
                            entry<Screen.Chat>(
                                metadata = NavDisplay.transitionSpec { fadeIn() togetherWith fadeOut() }
                                        + NavDisplay.popTransitionSpec { fadeIn() togetherWith fadeOut() }
                            ) { key ->
                                ChatPage(
                                    id = Uuid.parse(key.id),
                                    text = key.text,
                                    files = key.files.map { it.toUri() },
                                    nodeId = key.nodeId?.let { Uuid.parse(it) }
                                )
                            }

                            entry<Screen.ShareHandler> { key ->
                                ShareHandlerPage(
                                    text = key.text,
                                    image = key.streamUri
                                )
                            }

                            entry<Screen.History> {
                                HistoryPage()
                            }

                            entry<Screen.Favorite> {
                                FavoritePage()
                            }

                            entry<Screen.Assistant> {
                                AssistantPage()
                            }

                            entry<Screen.AssistantDetail> { key ->
                                AssistantDetailPage(key.id)
                            }

                            entry<Screen.AssistantBasic> { key ->
                                AssistantBasicPage(key.id)
                            }

                            entry<Screen.AssistantPrompt> { key ->
                                AssistantPromptPage(key.id)
                            }

                            entry<Screen.AssistantMemory> { key ->
                                AssistantMemoryPage(key.id)
                            }

                            entry<Screen.AssistantRequest> { key ->
                                AssistantRequestPage(key.id)
                            }

                            entry<Screen.AssistantMcp> { key ->
                                AssistantMcpPage(key.id)
                            }

                            entry<Screen.AssistantLocalTool> { key ->
                                AssistantLocalToolPage(key.id)
                            }

                            entry<Screen.AssistantInjections> { key ->
                                AssistantExtensionsPage(key.id)
                            }

                            entry<Screen.Translator> {
                                TranslatorPage()
                            }

                            entry<Screen.Setting> {
                                SettingPage()
                            }

                            entry<Screen.SettingsSearch> {
                                SettingsSearchPage()
                            }

                            entry<Screen.Backup> {
                                BackupPage()
                            }

                            entry<Screen.ImageGen> {
                                ImageGenPage()
                            }

                            entry<Screen.VideoGen> {
                                VideoGenPage()
                            }

                            entry<Screen.WebView> { key ->
                                WebViewPage(key.url, key.contentId)
                            }

                            entry<Screen.SettingTheme> {
                                SettingThemePage()
                            }

                            entry<Screen.SettingPreferencesTheme> {
                                SettingPreferencesThemePage()
                            }

                            entry<Screen.SettingPreferencesNotification> {
                                SettingPreferencesNotificationPage()
                            }

                            entry<Screen.SettingPreferencesGeneral> {
                                SettingPreferencesGeneralPage()
                            }

                            entry<Screen.SettingPreferencesUI> {
                                SettingPreferencesUIPage()
                            }

                            entry<Screen.SettingPreferencesNetwork> {
                                SettingPreferencesNetworkPage()
                            }

                            entry<Screen.SettingProvider> {
                                SettingProviderPage()
                            }

                            entry<Screen.SettingProviderDetail> { key ->
                                val id = Uuid.parse(key.providerId)
                                SettingProviderDetailPage(id = id)
                            }

                            entry<Screen.SettingModels> {
                                SettingModelPage()
                            }

                            entry<Screen.SettingAbout> {
                                SettingAboutPage()
                            }

                            entry<Screen.SettingEmbedding> {
                                SettingEmbeddingPage()
                            }

                            entry<Screen.SettingSearch> {
                                SettingSearchPage()
                            }

                            entry<Screen.SettingSearchDetail> { key ->
                                val id = Uuid.parse(key.serviceId)
                                SettingSearchDetailPage(id)
                            }

                            entry<Screen.SettingSpeech> {
                                SettingSpeechPage()
                            }

                            entry<Screen.SettingMcp> {
                                SettingMcpPage()
                            }

                            entry<Screen.SettingSubAgents> {
                                SettingSubAgentsPage()
                            }

                            entry<Screen.SettingAgentRuns> {
                                AgentRunsPage()
                            }

                            entry<Screen.SettingSsh> {
                                SettingSshPage()
                            }

                            entry<Screen.SshTerminal> { key ->
                                SshTerminalPage(hostName = key.hostName)
                            }

                            // The chat drawer opens the terminal without a host in mind: it
                            // resumes whatever tab was last active instead of dialling one.
                            entry<Screen.SshTerminalWindow> {
                                SshTerminalPage(hostName = null)
                            }

                            entry<Screen.SettingSecrets> {
                                SettingSecretsPage()
                            }

                            entry<Screen.SettingFiles> {
                                SettingFilesPage()
                            }

                            entry<Screen.SettingWeb> {
                                SettingWebPage()
                            }

                            entry<Screen.SettingTelegram> {
                                SettingTelegramPage()
                            }

                            entry<Screen.SettingWorkflows> {
                                me.rerere.myagent.workflow.ui.WorkflowsScreen()
                            }

                            entry<Screen.WorkflowDetail> { key ->
                                me.rerere.myagent.workflow.ui.WorkflowDetailScreen(workflowId = key.id)
                            }

                            entry<Screen.SettingScheduledJobs> {
                                me.rerere.myagent.ui.pages.setting.scheduledjobs.ScheduledJobsScreen()
                            }

                            entry<Screen.SettingBrowser> {
                                me.rerere.myagent.ui.pages.setting.browser.SettingBrowserPage()
                            }

                            entry<Screen.SettingShizuku> {
                                me.rerere.myagent.ui.pages.setting.shizuku.SettingShizukuPage()
                            }

                            entry<Screen.ScheduledJobDetail> { key ->
                                me.rerere.myagent.ui.pages.setting.scheduledjobs.ScheduledJobDetailScreen(jobId = key.id)
                            }

                            entry<Screen.SettingDoctor> {
                                me.rerere.myagent.ui.pages.setting.doctor.DoctorScreen()
                            }

                            entry<Screen.GettingStarted> {
                                GettingStartedPage()
                            }

                            entry<Screen.SettingToolApprovals> {
                                me.rerere.myagent.ui.pages.setting.SettingToolApprovalsPage()
                            }

                            entry<Screen.SettingAccessibility> {
                                SettingAccessibilityPage()
                            }

                            entry<Screen.SettingFloatingBall> {
                                SettingFloatingBallPage()
                            }

                            entry<Screen.SettingNotifications> {
                                SettingNotificationsPage()
                            }

                            entry<Screen.SettingPermissions> {
                                SettingPermissionsPage()
                            }

                            entry<Screen.Developer> {
                                DeveloperPage()
                            }

                            entry<Screen.Debug> {
                                DebugPage()
                            }

                            entry<Screen.Log> {
                                LogPage()
                            }

                            entry<Screen.Extensions> {
                                ExtensionsPage()
                            }

                            entry<Screen.QuickMessages> {
                                QuickMessagesPage()
                            }

                            entry<Screen.Prompts> {
                                PromptPage()
                            }

                            entry<Screen.Skills> {
                                SkillsPage()
                            }

                            entry<Screen.Plugins> {
                                PluginsPage()
                            }

                            entry<Screen.PluginPanel> { key ->
                                PluginPanelPage(key.id)
                            }

                            entry<Screen.Workspaces> {
                                WorkspacePage()
                            }

                            entry<Screen.WorkspaceDetail> { key ->
                                WorkspaceDetailPage(key.id)
                            }

                            entry<Screen.WorkspaceTerminal> { key ->
                                WorkspaceTerminalPage(key.id)
                            }

                            entry<Screen.VmEnvironment> { key ->
                                me.rerere.myagent.ui.pages.extensions.vm.VmPage(key.workspaceId)
                            }

                            entry<Screen.VmScreen> { key ->
                                me.rerere.myagent.ui.pages.extensions.vm.VmScreenPage(key.workspaceId, key.instanceId)
                            }

                            entry<Screen.WorkspaceFileEditor> { key ->
                                WorkspaceFileEditorPage(
                                    id = key.id,
                                    area = WorkspaceStorageArea.valueOf(key.area),
                                    path = key.path,
                                )
                            }

                            entry<Screen.SkillDetail> { key ->
                                SkillDetailPage(skillName = key.skillName)
                            }

                            entry<Screen.MessageSearch> {
                                SearchPage()
                            }

                            entry<Screen.Stats> {
                                StatsPage()
                            }

                        }
                    )
                    if (BuildConfig.DEBUG) {
                        Text(
                            text = "[开发模式]",
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.7f)
                        )
                    }
                    AnimatedVisibility(
                        visible = migrationState is MigrationState.Migrating,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        val state = migrationState as? MigrationState.Migrating
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                CircularProgressIndicator()
                                Text(
                                    text = stringResource(R.string.db_migrating),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                if (state != null) {
                                    Text(
                                        text = "v${state.from} → v${state.to}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

sealed interface Screen : NavKey {
    @Serializable
    data class Chat(
        val id: String,
        val text: String? = null,
        val files: List<String> = emptyList(),
        val nodeId: String? = null
    ) : Screen

    @Serializable
    data class ShareHandler(val text: String, val streamUri: String? = null) : Screen

    @Serializable
    data object History : Screen

    @Serializable
    data object Favorite : Screen

    @Serializable
    data object Assistant : Screen

    @Serializable
    data class AssistantDetail(val id: String) : Screen

    @Serializable
    data class AssistantBasic(val id: String) : Screen

    @Serializable
    data class AssistantPrompt(val id: String) : Screen

    @Serializable
    data class AssistantMemory(val id: String) : Screen

    @Serializable
    data class AssistantRequest(val id: String) : Screen

    @Serializable
    data class AssistantMcp(val id: String) : Screen

    @Serializable
    data class AssistantLocalTool(val id: String) : Screen

    @Serializable
    data class AssistantInjections(val id: String) : Screen

    @Serializable
    data object Translator : Screen

    @Serializable
    data object Setting : Screen

    @Serializable
    data object SettingsSearch : Screen

    @Serializable
    data object Backup : Screen

    @Serializable
    data object ImageGen : Screen

    @Serializable
    data object VideoGen : Screen

    @Serializable
    data class WebView(val url: String = "", val contentId: String = "") : Screen

    @Serializable
    data object SettingTheme : Screen

    @Serializable
    data object SettingPreferencesTheme : Screen

    @Serializable
    data object SettingPreferencesNotification : Screen

    @Serializable
    data object SettingPreferencesGeneral : Screen

    @Serializable
    data object SettingPreferencesUI : Screen

    @Serializable
    data object SettingPreferencesNetwork : Screen

    @Serializable
    data object SettingProvider : Screen

    @Serializable
    data class SettingProviderDetail(val providerId: String) : Screen

    @Serializable
    data object SettingModels : Screen

    @Serializable
    data object SettingAbout : Screen

    @Serializable
    data object SettingEmbedding : Screen

    @Serializable
    data object SettingSearch : Screen

    @Serializable
    data class SettingSearchDetail(val serviceId: String) : Screen

    @Serializable
    data object SettingSpeech : Screen

    @Serializable
    data object SettingMcp : Screen

    @Serializable
    data object SettingSubAgents : Screen

    @Serializable
    data object SettingAgentRuns : Screen

    @Serializable
    data object SettingSsh : Screen

    @Serializable
    data class SshTerminal(val hostName: String) : Screen

    /** Terminal window with no host preselected: used by the chat drawer entry. */
    @Serializable
    data object SshTerminalWindow : Screen

    @Serializable
    data object SettingSecrets : Screen

    @Serializable
    data object SettingFiles : Screen

    @Serializable
    data object SettingWeb : Screen

    @Serializable
    data object SettingTelegram : Screen

    @Serializable
    data object SettingWorkflows : Screen

    @Serializable
    data class WorkflowDetail(val id: String) : Screen

    @Serializable
    data object SettingScheduledJobs : Screen

    @Serializable
    data object SettingBrowser : Screen

    @Serializable
    data object SettingShizuku : Screen

    @Serializable
    data class ScheduledJobDetail(val id: String) : Screen

    @Serializable
    data object SettingDoctor : Screen

    @Serializable
    data object GettingStarted : Screen

    @Serializable
    data object SettingToolApprovals : Screen

    @Serializable
    data object SettingAccessibility : Screen

    @Serializable
    data object SettingFloatingBall : Screen

    @Serializable
    data object SettingNotifications : Screen

    @Serializable
    data object SettingPermissions : Screen

    @Serializable
    data object Developer : Screen

    @Serializable
    data object Debug : Screen

    @Serializable
    data object Log : Screen

    @Serializable
    data object Extensions : Screen

    @Serializable
    data object QuickMessages : Screen

    @Serializable
    data object Prompts : Screen

    @Serializable
    data object Skills : Screen

    @Serializable
    data object Plugins : Screen

    /** A plugin-declared `ui.panel` HTML page, rendered in-app. */
    @Serializable
    data class PluginPanel(val id: String) : Screen

    @Serializable
    data object Workspaces : Screen

    @Serializable
    data class WorkspaceDetail(val id: String) : Screen

    @Serializable
    data class WorkspaceTerminal(val id: String) : Screen

    @Serializable
    data class WorkspaceFileEditor(val id: String, val area: String, val path: String) : Screen

    @Serializable
    data class VmEnvironment(val workspaceId: String) : Screen

    @Serializable
    data class VmScreen(val workspaceId: String, val instanceId: String) : Screen

    @Serializable
    data class SkillDetail(val skillName: String) : Screen

    @Serializable
    data object MessageSearch : Screen

    @Serializable
    data object Stats : Screen

}
