package me.rerere.myagent.ui.components.webview

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.util.Log
import android.view.ViewGroup.LayoutParams
import android.webkit.ConsoleMessage
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import me.rerere.myagent.R

private const val TAG = "WebView"

internal class MyWebChromeClient(private val state: WebViewState) : WebChromeClient() {
    override fun onProgressChanged(view: WebView?, newProgress: Int) {
        state.loadingProgress = newProgress / 100f
    }

    override fun onReceivedTitle(view: WebView?, title: String?) {
        super.onReceivedTitle(view, title)
        state.pageTitle = title
    }

    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
        state.pushConsoleMessage(consoleMessage)
        if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR || consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.WARNING) {
            Log.e(
                TAG,
                "onConsoleMessage:  ${consoleMessage.message()}  ${consoleMessage.lineNumber()}  ${consoleMessage.sourceId()}"
            )
        }
        return super.onConsoleMessage(consoleMessage);
    }
}

internal class MyWebViewClient(
    private val state: WebViewState,
    /**
     * 内联预览用：页面内的任何导航（`location.href=…`、表单提交、meta refresh）都不该
     * 把这块嵌在消息里的 WebView 带走 —— 它没有地址栏也没有返回键。返回 true 表示已处理，
     * 调用方负责「外部打开或忽略」。
     */
    private val overrideNavigation: ((String) -> Boolean)? = null,
    /**
     * 自签 / 局域网 CA 的 https 页面（OMP Studio 手机端、家里各台机器）默认会被系统直接拒绝，
     * 表现是一块空白页。传了回调就把决定权交给调用方：回调里 proceed 才加载。
     * 为 null 时维持原行为（取消加载），内联卡片不受影响。
     */
    private val onSslError: ((SslErrorHandler) -> Unit)? = null,
) : WebViewClient() {

    override fun onReceivedSslError(
        view: WebView?,
        handler: SslErrorHandler?,
        error: SslError?,
    ) {
        val decide = onSslError
        if (decide != null && handler != null) {
            decide(handler)
            return
        }
        super.onReceivedSslError(view, handler, error)
    }
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url?.toString() ?: return false
        return overrideNavigation?.invoke(url) ?: false
    }

    @Suppress("DEPRECATION")
    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
        return overrideNavigation?.invoke(url ?: return false) ?: false
    }

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest
    ): WebResourceResponse? {
        return WebViewLocalAssets.intercept(view.context.applicationContext, request.url)
            ?: super.shouldInterceptRequest(view, request)
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        state.isLoading = true
        state.currentUrl = url // Update current URL
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        state.isLoading = false
        state.loadingProgress = 0f // Reset progress when finished
        state.pageTitle = view?.title // Update title
        state.canGoBack = view?.canGoBack() == true
        state.canGoForward = view?.canGoForward() == true
    }
}

/**
 * 把一块 WebView 交还给 Compose：停掉页面、摘掉 JS 接口、忘掉「这块实例已经显示过什么」。
 *
 * 最后一步是重点。`WebViewState` 常常比实例活得长（Mermaid/Canvas 在滚动中卸载、
 * LazyColumn 回收条目），如果保留「已加载内容」的记录，重建出来的新实例会被判定为
 * 「内容已经加载过」而永远不 `loadDataWithBaseURL` —— 卡片就是空白。
 */
private fun WebView.resetState(
    state: WebViewState,
    clearClients: Boolean = false,
) {
    stopLoading()
    state.interfaces.forEach { (name, _) ->
        removeJavascriptInterface(name)
    }
    if (state.webView === this) {
        state.webView = null
    }
    state.loadedContent.invalidate(this)
    state.onInstanceDetached()
    if (clearClients) {
        webChromeClient = null
        webViewClient = WebViewClient()
    }
}

private fun WebView.release(state: WebViewState) {
    resetState(state, clearClients = true)
    clearHistory()
    removeAllViews()
    destroy()
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
fun WebView(
    state: WebViewState,
    modifier: Modifier = Modifier,
    onCreated: (WebView) -> Unit = {},
    onUpdated: (WebView) -> Unit = {},
    overrideNavigation: ((String) -> Boolean)? = null,
    /**
     * 局域网自签 CA 的 https 站点（OMP Studio 手机端、家里几台机器）默认会因证书不受信任被系统
     * 直接取消加载，页面是一片空白。打开这个开关后改成「弹一次确认、点继续才放行」。
     * 默认关：消息里的内联卡片沿用系统默认行为。
     */
    allowUntrustedCertificates: Boolean = false,
) {
    // Remember the clients based on the state
    // chrome client 也按 state 记忆：调用方可能换 state（Mermaid 用 html 做 remember key），
    // 旧 client 会把进度/标题/console 继续写进已经不再渲染的那个 state。
    val webChromeClient = remember(state) { MyWebChromeClient(state) }
    // 导航拦截器每次重组都是新的 lambda 实例。如果把它当 remember key，client 每帧都会重建，
    // 而给正在加载的 WebView 重新赋 webViewClient 可能把 load 打断（卡片会闪一下空白）。
    // 用 rememberUpdatedState 让 client 只跟 state 绑定，永远读到最新的拦截器。
    val latestOverrideNavigation by rememberUpdatedState(overrideNavigation)
    // 证书不受信任时挂起的决定，交给下面的对话框；没人接手就仍是系统默认（取消加载）。
    val pendingSslHandler = remember(state) { mutableStateOf<SslErrorHandler?>(null) }
    val webViewClient = remember(state, allowUntrustedCertificates) {
        MyWebViewClient(
            state = state,
            overrideNavigation = { url -> latestOverrideNavigation?.invoke(url) ?: false },
            onSslError = if (allowUntrustedCertificates) {
                { handler -> pendingSslHandler.value = handler }
            } else {
                null
            },
        )
    }

    Box(
        modifier = modifier
    ) {
        AndroidView(
            factory = { context ->
                WebView(context).apply {
                    layoutParams = LayoutParams(
                        LayoutParams.MATCH_PARENT,
                        LayoutParams.MATCH_PARENT
                    )

                    state.webView = this // Assign the WebView instance to the state

                    onCreated(this)

                    settings.javaScriptEnabled = true // Enable JavaScript
                    settings.domStorageEnabled = true
                    settings.allowContentAccess = true
                    settings.apply(state.settings)

                    // Use the created clients
                    this.webChromeClient = webChromeClient
                    this.webViewClient = webViewClient

                    state.interfaces.forEach { (name, obj) ->
                        addJavascriptInterface(obj, name)
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(), // Make WebView fill the width
            onReset = {
                it.resetState(state)
                Log.d(TAG, "AndroidView: Resetting WebView")
            },
            onRelease = {
                it.release(state)
                Log.d(TAG, "AndroidView: Releasing WebView")
            },
            update = { webView ->
                state.webView = webView
                state.interfaces.forEach { (name, obj) ->
                    webView.addJavascriptInterface(obj, name)
                }
                Log.d(TAG, "AndroidView: Updating WebView")
                // factory 只跑一次；state/导航拦截器变化时必须同步过去，否则仍是首次创建的那个 client。
                if (webView.webViewClient !== webViewClient) {
                    webView.webViewClient = webViewClient
                }
                if (webView.webChromeClient !== webChromeClient) {
                    webView.webChromeClient = webChromeClient
                }

                // Update settings that might change
                webView.settings.javaScriptEnabled = state.javaScriptEnabled

                when (val content = state.content) {
                    is WebContent.Url -> {
                        val url = content.url
                        // Only load new URL if it's different from the current one or if the state forces reload
                        // Also check if the webView's url is null or blank, which might happen initially
                        val currentWebViewUrl = webView.url
                        if (url.isNotEmpty() && (currentWebViewUrl.isNullOrBlank() || url != currentWebViewUrl || state.forceReload)) {
                            webView.loadUrl(content.url, content.additionalHttpHeaders)
                            state.forceReload = false // Reset force reload flag
                        }
                    }

                    is WebContent.Data -> {
                        // 判定带实例身份：换过 WebView 实例（卸载后重建、回收后重用）就必须
                        // 重新写入内容，否则新实例永远是空白。见 WebViewLoadPolicy.kt。
                        if (state.loadedContent.needsLoad(content, webView, state.forceReload)) {
                            webView.loadDataWithBaseURL(
                                content.baseUrl,
                                content.data,
                                content.mimeType,
                                content.encoding,
                                content.historyUrl
                            )
                            state.loadedContent.markLoaded(webView, content)
                            state.forceReload = false
                        }
                    }

                    WebContent.NavigatorOnly -> {
                        // NO-OP: State changes related to navigation are handled by the methods in WebViewState
                    }
                }
                onUpdated(webView)
            }
        )

        // Loading Progress Indicator
        if (state.isLoading) {
            LinearProgressIndicator(
                progress = { state.loadingProgress },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    pendingSslHandler.value?.let { handler ->
        AlertDialog(
            onDismissRequest = {
                handler.cancel()
                pendingSslHandler.value = null
            },
            title = { Text(stringResource(R.string.webview_ssl_title)) },
            text = { Text(stringResource(R.string.webview_ssl_message)) },
            confirmButton = {
                TextButton(onClick = {
                    handler.proceed()
                    pendingSslHandler.value = null
                }) { Text(stringResource(R.string.webview_ssl_continue)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    handler.cancel()
                    pendingSslHandler.value = null
                }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

// --- State and Content Definition ---
sealed class WebContent {
    data class Url(
        val url: String,
        val additionalHttpHeaders: Map<String, String> = emptyMap(),
        val clearHistory: Boolean = false
    ) : WebContent()

    data class Data(
        val data: String,
        val baseUrl: String? = null,
        val encoding: String = "utf-8",
        val mimeType: String? = null,
        val historyUrl: String? = null
    ) : WebContent()

    data object NavigatorOnly : WebContent()
}

@Stable // Mark as Stable for better Compose performance
class WebViewState(
    initialContent: WebContent = WebContent.NavigatorOnly,
    val interfaces: Map<String, Any> = emptyMap(),
    val settings: WebSettings.() -> Unit = {}
) {
    // --- Content State ---
    var content: WebContent by mutableStateOf(initialContent)
    internal var forceReload: Boolean by mutableStateOf(false) // Internal state to force URL reload if needed

    /**
     * 「哪块 WebView 已经显示过哪份内容」。
     *
     * 只记内容是不够的：`AndroidView` 会在滚动、配置变化、主动卸载时销毁实例再建新的，
     * 而本状态还留在消息卡片的组合里。没有实例身份时，新实例会被判成
     * 「内容已经加载过了」，页面永远空白（见 WebViewLoadPolicy.kt）。
     */
    internal val loadedContent: LoadedContentMemory = LoadedContentMemory()

    /** 实例被摘掉后把「页面信息」清空，避免下一次挂载前顶栏/进度条显示上一块页面的状态。 */
    internal fun onInstanceDetached() {
        isLoading = false
        loadingProgress = 0f
        pageTitle = null
        currentUrl = null
        canGoBack = false
        canGoForward = false
    }

    // --- Loading State ---
    var isLoading: Boolean by mutableStateOf(false)
        internal set // Only WebViewClients should modify this
    var loadingProgress: Float by mutableFloatStateOf(0f)
        internal set

    // --- Page Information ---
    var pageTitle: String? by mutableStateOf(null)
        internal set
    var currentUrl: String? by mutableStateOf(null)
        internal set

    // --- Navigation State ---
    var canGoBack: Boolean by mutableStateOf(false)
        internal set
    var canGoForward: Boolean by mutableStateOf(false)
        internal set

    // --- Console Message ---
    var consoleMessages: List<ConsoleMessage> by mutableStateOf(emptyList())
        internal set

    // --- Settings ---
    var javaScriptEnabled: Boolean by mutableStateOf(true) // Example setting

    // --- WebView Instance ---
    // Hold the WebView instance internally to perform actions.
    // Be cautious with this reference, ensure it doesn't leak context.
    internal var webView: WebView? by mutableStateOf(null)

    // --- Public Actions ---

    fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String> = emptyMap()
    ) {
        // Determine if reload is needed: same URL or explicit force flag set elsewhere
        forceReload =
            (content is WebContent.Url && (content as WebContent.Url).url == url) || forceReload
        // 从内联文档切到导航：页面已经不在显示那条 Data，「已加载」记忆随之作废，
        // 免得以后切回同一份文档时被误判成「这块 WebView 里已经是它」。
        if (content !is WebContent.Url) loadedContent.invalidate()
        content = WebContent.Url(url, additionalHttpHeaders)
    }

    fun loadData(
        data: String,
        baseUrl: String? = null,
        encoding: String = "utf-8",
        mimeType: String? = null,
        historyUrl: String? = null
    ) {
        // 同理：之前显示的是 URL/空内容时，旧的 Data 记忆不能代表现在的页面。
        if (content !is WebContent.Data) loadedContent.invalidate()
        content = WebContent.Data(data, baseUrl, encoding, mimeType, historyUrl)
    }

    // --- Navigation Methods ---
    fun goBack() {
        webView?.goBack()
    }

    fun goForward() {
        webView?.goForward()
    }

    fun reload() {
        // Set forceReload flag for URL content type to ensure `update` block reloads
        forceReload = true
        // Trigger recomposition/update by changing the content reference slightly,
        // even if the URL is the same. Assigning the same Url object might not trigger update.
        // Or simply call webView?.reload() directly.
        webView?.reload()
        // If content is Data, reloading might mean re-setting the data.
        if (content is WebContent.Data) {
            // Re-assign to trigger update block if necessary
            content = (content as WebContent.Data).copy()
        }
    }

    fun stopLoading() {
        webView?.stopLoading()
    }

    fun clearHistory() {
        webView?.clearHistory()
    }

    fun pushConsoleMessage(message: ConsoleMessage) {
        consoleMessages = consoleMessages + message
        if (consoleMessages.size > 64) { // Limit to 64 messages
            consoleMessages = consoleMessages.takeLast(64)
        }
    }
}

@Composable
fun rememberWebViewState(
    url: String = "about:blank",
    additionalHttpHeaders: Map<String, String> = emptyMap(),
    interfaces: Map<String, Any> = emptyMap(),
    settings: WebSettings.() -> Unit = {},
) = remember(url, additionalHttpHeaders) { // Use keys for better recomposition control
    WebViewState(
        initialContent = WebContent.Url(url, additionalHttpHeaders),
        interfaces = interfaces,
        settings = settings
    )
}

@Composable
fun rememberWebViewState(
    data: String,
    baseUrl: String? = null,
    encoding: String = "utf-8",
    mimeType: String? = null,
    historyUrl: String? = null,
    interfaces: Map<String, Any> = emptyMap(),
    settings: WebSettings.() -> Unit = {},
) = remember(data, baseUrl, encoding, mimeType, historyUrl) { // Use keys
    WebViewState(
        initialContent = WebContent.Data(data, baseUrl, encoding, mimeType, historyUrl),
        interfaces = interfaces,
        settings = settings
    )
}
