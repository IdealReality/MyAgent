package me.rerere.myagent.ui.components.richtext

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.myagent.ui.components.webview.WEB_VIEW_BASE_URL
import me.rerere.myagent.ui.components.webview.WEB_VIEW_HOST
import me.rerere.myagent.ui.components.webview.WebContent
import me.rerere.myagent.ui.pages.chat.LocalChatListScrolling
import kotlin.math.abs
import me.rerere.myagent.ui.components.webview.WebView as ComposeWebView
import me.rerere.myagent.ui.components.webview.WebViewState
import me.rerere.myagent.ui.theme.LocalDarkMode
import java.util.Locale
import kotlin.math.roundToInt

private const val SETTLE_DELAY_MS = 220L

/** 还没拿到页面实测高度时的占位高度。 */
private const val DEFAULT_HEIGHT_DP = 260
private const val MIN_HEIGHT_DP = 120

/** 预览高度上限占屏幕高度的比例：再高就交给 WebView 内部滚动，否则一条消息能占满整屏。 */
private const val MAX_HEIGHT_RATIO = 0.68f

/** 页面上报高度的上限，防止异常布局撑爆消息列表。 */
private const val MAX_REPORTED_HEIGHT = 20_000

/** 滚动中暂停 WebView：JS 定时器、CSS 动画、媒体都停，画面定格但不卸载。 */
private const val PAUSE_WEBVIEW_WHILE_SCROLLING = true

/** 高度变化小于这个值就不更新状态，免得页面微抖带着整条消息重组。 */
private const val HEIGHT_EPSILON = 2

private val LINK_SCHEMES = setOf("http", "https", "mailto", "tel")

/**
 * 消息流里的可交互网页预览。
 *
 * 与 [Mermaid] 的区别：Mermaid 是固定 200dp 的静态图；这里承载的是模型生成的**页面**，
 * 需要真实高度、内部滚动、手势协调（WebView 滚不动时把滚动还给消息列表）、可点击交互，
 * 并且流式输出期间不能每个 token 重建一次 WebView。
 */
@Composable
internal fun InteractiveHtmlPreview(
    code: String,
    language: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val theme = rememberWebPreviewTheme()
    val kind = remember(language) { WebPreview.kindOf(language) ?: WebPreviewKind.HTML }

    // 流式输出时正文每个 token 都会重渲染代码块（MarkdownNew 在围栏未闭合时也会出块），
    // 立刻重建 WebView 会反复重载页面并把用户的操作状态清空。先渲染首帧，之后等内容
    // 安静 SETTLE_DELAY_MS 再换文档。
    var settled by remember { mutableStateOf(code) }
    LaunchedEffect(code) {
        if (settled == code) return@LaunchedEffect
        delay(SETTLE_DELAY_MS)
        settled = code
    }
    // 渲染的文档和高度缓存键必须同源（都取 settled），见 [previewRenderState]。
    val render = remember(settled) { previewRenderState(settled) }
    val html = remember(render, kind, theme) { WebPreview.document(render.document, kind, theme) }

    // JS 上报的是 CSS px；viewport 已强制为 width=device-width 且不缩放，所以 1 CSS px ≈ 1 dp。
    // 高度按内容缓存：滚动中不挂 WebView（见下），占位高度必须是上次量到的真实值，否则停稳后
    // 挂上真实页面会把列表撑动一截。
    //
    // key 跟着「实际渲染的那份文档」走，不能跟流式中的 code 走：code 每个 token 都变，
    // 用它做 key 会让缓存槽每次落空、占位高度掉回默认值，卡片在生成期间一直抖。
    val heightKey = render.heightKey
    var contentHeightDp by remember(heightKey) { mutableIntStateOf(WebPreviewHeightCache.get(heightKey)) }
    // 换文档后的过渡占位：新页面量出高度之前，先沿用这张卡片上一次量到的高度，
    // 否则每次 settle（防抖后的新文档）都会先缩回默认 260dp 再撑开，看起来又是一次抖动。
    var lastMeasuredDp by remember { mutableIntStateOf(contentHeightDp) }

    // Container size, not Configuration.screenHeightDp (see CanvasToolUI for why).
    val maxHeightDp = with(LocalDensity.current) {
        (LocalWindowInfo.current.containerSize.height * MAX_HEIGHT_RATIO).toDp().value
    }.coerceAtLeast(MIN_HEIGHT_DP.toFloat())
    val placeholderDp = if (contentHeightDp > 0) contentHeightDp else lastMeasuredDp
    val heightDp = if (placeholderDp > 0) {
        placeholderDp.coerceIn(MIN_HEIGHT_DP, maxHeightDp.roundToInt())
    } else {
        maxHeightDp.roundToInt().coerceAtMost(DEFAULT_HEIGHT_DP)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(colorScheme.surfaceVariant.copy(alpha = 0.18f)),
    ) {
        // 常驻，滚动中不再卸载。
        //
        // 原先的做法是滚动时把 WebView 整个移出组合，只留背景色块；省下的是
        // 「LazyColumn 每滚进一条都得现建 WebView」的开销，代价是卡片在拖动时整块消失。
        // 试过用 PixelCopy 快照顶替，两个问题：从没停稳过的卡片没有快照照样消失，
        // 缩略图放大回原尺寸又是糊的。这个交换不划算。
        //
        // 现在交给 LazyColumn 自己的回收：滚出视口的条目会被 dispose，屏幕里最多留两三张。
        // WebView 在滚动中走合成缓存，不重排、不重绘，正常情况下不掉帧。
        HtmlPreviewWebView(
            html = html,
            context = context,
            onContentHeight = { height ->
                lastMeasuredDp = height
                if (contentHeightDp == 0 || abs(height - contentHeightDp) > HEIGHT_EPSILON) {
                    contentHeightDp = height
                    WebPreviewHeightCache.put(heightKey, height)
                }
            },
        )
    }
}

@Composable
private fun HtmlPreviewWebView(
    html: String,
    context: Context,
    onContentHeight: (Int) -> Unit,
) {
    // WebView 在滚动中会被反复销毁/重建，桥接对象要一直活着（页面里的 JS 接口不能换），
    // 所以高度回调必须走 rememberUpdatedState：否则桥里握着的是第一次挂载时的那个 lambda。
    val latestHeightSink by rememberUpdatedState(onContentHeight)
    val bridge = remember(context) {
        WebPreviewBridge(context) { height -> latestHeightSink(height) }
    }
    val state = remember {
        WebViewState(
            initialContent = WebContent.Data(html, WEB_VIEW_BASE_URL, "utf-8", "text/html", null),
            interfaces = mapOf(WebPreview.BRIDGE_NAME to bridge),
            settings = {
                javaScriptEnabled = true
                domStorageEnabled = true
                // 双指缩放用得上（密集图表），但不显示缩放控件。
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                textZoom = 100
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                // 互动页面不应在用户没点的情况下出声。
                mediaPlaybackRequiresUserGesture = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            },
        )
    }

    // 页面里的任何导航（location.href、表单提交、meta refresh）都在预览内拦下：
    // 这块 WebView 嵌在消息流里，既没有地址栏也没有返回键，跟过去就再也回不来。
    val overrideNavigation = remember(context) {
        { url: String ->
            // 相对链接会解析成 https://myagent.local/… —— 那是预览自己的 origin，
            // 没有可去的地方，直接丢掉（与页面内 click 拦截的判定保持一致）。
            if (!isPreviewOrigin(url)) openExternally(context, url)
            true
        }
    }

    LaunchedEffect(html) {
        // 内容相同时 WebView 的 update 不会重复加载（按实例 + 内容判定，见 WebViewLoadPolicy.kt）。
        state.loadData(html, WEB_VIEW_BASE_URL, "utf-8", "text/html")
    }

    // 滚动中暂停页面自身的处理（JS 定时器、CSS 动画、音视频），画面停在最后一帧。
    // 这是「不卸载」这条路上主要的省法：WebView 和它的合成层都还在，只是不再跑逻辑。
    val scrolling by LocalChatListScrolling.current
    LaunchedEffect(scrolling, state.webView) {
        if (!PAUSE_WEBVIEW_WHILE_SCROLLING) return@LaunchedEffect
        val webView = state.webView ?: return@LaunchedEffect
        runCatching {
            if (scrolling) webView.onPause() else webView.onResume()
        }
    }

    ComposeWebView(
        state = state,
        modifier = Modifier.fillMaxSize(),
        onCreated = { webView ->
            webView.setBackgroundColor(AndroidColor.TRANSPARENT)
            webView.isVerticalScrollBarEnabled = false
            webView.isHorizontalScrollBarEnabled = false
            // 滚到边界时不要画 Android 的边缘辉光：那是「已经到底」的原生提示，
            // 而这里到底意味着「该把滑动还给消息列表」，两者视觉上会打架。
            webView.overScrollMode = View.OVER_SCROLL_NEVER
            attachScrollPassthrough(webView)
        },
        overrideNavigation = overrideNavigation,
    )
}

private fun previewHeightKey(code: String): Long =
    (code.length.toLong() shl 32) or (code.hashCode().toLong() and 0xffffffffL)

/**
 * 预览卡片真正渲染的文档，以及它对应的高度缓存键。
 *
 * 两者必须同源（都来自防抖后的 [settled]），否则「页面换了文档、高度还挂在旧槽上」：
 * 早先高度键取自流式中的 code，每个 token 都换一个缓存槽，占位高度反复掉回
 * [DEFAULT_HEIGHT_DP]，卡片在生成期间持续抖动。
 *
 * 抽成纯函数是为了能在 JVM 单测里钉住这条不变式（见 PreviewRenderStateTest）。
 */
internal data class PreviewRenderState(
    val document: String,
    val heightKey: Long,
)

internal fun previewRenderState(settled: String): PreviewRenderState =
    PreviewRenderState(document = settled, heightKey = previewHeightKey(settled))

/** 卡片高度的小 LRU：键是内容指纹，值是上次量到的 CSS px 高度。 */
private object WebPreviewHeightCache {
    private const val MAX_ENTRIES = 128
    private val heights = object : LinkedHashMap<Long, Int>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Int>): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun get(key: Long): Int = heights[key] ?: 0

    @Synchronized
    fun put(key: Long, height: Int) {
        if (height > 0) heights[key] = height
    }
}

/**
 * WebView 在可滚动方向上独占手势，滚到边界后把滑动还给消息列表。
 *
 * 不做这件事时有两种坏结果：要么 Compose 的列表抢走所有竖滑（长页面根本滚不动），
 * 要么 WebView 永远吃掉手势（预览下方的消息翻不过去）。
 */
@SuppressLint("ClickableViewAccessibility")
internal fun attachScrollPassthrough(webView: WebView) {
    var downY = 0f
    var disallowed = false
    webView.setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = event.y
                disallowed = false
            }

            MotionEvent.ACTION_MOVE -> {
                // 双指是缩放手势：任何一侧都不该在这时候抢或还滚动。
                if (event.pointerCount > 1) {
                    if (disallowed) {
                        disallowed = false
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    return@setOnTouchListener false
                }
                val dy = event.y - downY
                val want = when {
                    dy < 0 -> view.canScrollVertically(1) // 手指上滑 = 内容向下翻
                    dy > 0 -> view.canScrollVertically(-1)
                    else -> false
                }
                if (want != disallowed) {
                    disallowed = want
                    view.parent?.requestDisallowInterceptTouchEvent(want)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (disallowed) {
                    disallowed = false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
        }
        false
    }
}

/**
 * 页面 → 原生：高度上报与链接外开。
 * JS 调用发生在 JavaBridge 线程，所有 Compose 状态更新都 post 回主线程。
 */
private class WebPreviewBridge(
    private val context: Context,
    private val onContentHeight: (Int) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun setContentHeight(height: Int) {
        if (height <= 0) return
        val clamped = height.coerceAtMost(MAX_REPORTED_HEIGHT)
        main.post { onContentHeight(clamped) }
    }

    @JavascriptInterface
    fun openLink(url: String) {
        main.post { openExternally(context, url) }
    }
}

/**
 * 把链接交给系统浏览器。
 *
 * 只放行有外部处理者的 scheme：`data:` / `blob:` / `javascript:` / `intent:` / `file:`
 * 一律丢弃 —— 预览是模型生成的页面，不能让它借这条通道拉起任意组件或本地文件。
 */
internal fun openExternally(context: Context, url: String): Boolean {
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
    if (scheme !in LINK_SCHEMES) return false
    val intent = Intent(Intent.ACTION_VIEW, uri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(intent) }.isSuccess
}

/** 是否是预览文档自己的虚拟 origin（`https://myagent.local/…`）。 */
internal fun isPreviewOrigin(url: String): Boolean {
    val host = runCatching { Uri.parse(url).host }.getOrNull() ?: return false
    return host.equals(WEB_VIEW_HOST, ignoreCase = true)
}

private fun Color.toCssColor(): String {
    val r = (red * 255).roundToInt().coerceIn(0, 255)
    val g = (green * 255).roundToInt().coerceIn(0, 255)
    val b = (blue * 255).roundToInt().coerceIn(0, 255)
    val a = alpha.coerceIn(0f, 1f)
    return String.format(Locale.ROOT, "rgba(%d, %d, %d, %.3f)", r, g, b, a)
}

/** 内联预览与全屏预览共用的主题映射（颜色只在 [WebPreview] 里拼进 CSS）。 */
@Composable
internal fun rememberWebPreviewTheme(): WebPreviewTheme {
    val colorScheme = MaterialTheme.colorScheme
    val darkMode = LocalDarkMode.current
    return remember(colorScheme, darkMode) {
        WebPreviewTheme(
            dark = darkMode,
            background = colorScheme.background.toCssColor(),
            foreground = colorScheme.onSurface.toCssColor(),
            muted = colorScheme.onSurfaceVariant.toCssColor(),
            surface = colorScheme.surfaceContainerHigh.toCssColor(),
            border = colorScheme.outlineVariant.toCssColor(),
            primary = colorScheme.primary.toCssColor(),
        )
    }
}
