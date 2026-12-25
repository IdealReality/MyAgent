package me.rerere.myagent.ui.components.richtext

import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.View
import me.rerere.myagent.R
import me.rerere.myagent.Screen
import me.rerere.myagent.ui.components.webview.WEB_VIEW_ASSET_URL
import me.rerere.myagent.ui.components.webview.WEB_VIEW_BASE_URL
import me.rerere.myagent.ui.components.webview.WebView
import me.rerere.myagent.ui.components.webview.WebViewContentCache
import me.rerere.myagent.ui.components.webview.rememberWebViewState
import me.rerere.myagent.ui.context.LocalNavController
import me.rerere.myagent.ui.context.LocalToaster
import me.rerere.myagent.ui.pages.chat.rememberHeavyContentSuspended
import me.rerere.myagent.ui.theme.LocalDarkMode
import me.rerere.myagent.utils.escapeHtml
import me.rerere.myagent.utils.exportImage
import me.rerere.myagent.utils.toCssHex

@Composable
fun Mermaid(
    code: String,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val darkMode = LocalDarkMode.current
    val context = LocalContext.current
    val activity = LocalActivity.current
    val toaster = LocalToaster.current
    val navController = LocalNavController.current

    // 渲染结果（高度/错误）由页面回执：固定 200dp 时，长图被压成一条细线，
    // 而「渲染失败」与「还在加载」在界面上完全同形，用户只能反复滚动去猜。
    var renderedHeightPx by remember(code) { mutableIntStateOf(0) }
    var renderError by remember(code) { mutableStateOf<String?>(null) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val jsInterface = remember(code) {
        MermaidInterface(
            onRendered = { heightPx ->
                mainHandler.post { if (heightPx > 0) renderedHeightPx = heightPx }
            },
            onError = { message ->
                mainHandler.post { renderError = message }
            },
            onExportImage = { base64Image ->
                runCatching {
                    activity?.let {
                        try {
                            val imageBytes = Base64.decode(base64Image, Base64.DEFAULT)
                            val bitmap =
                                BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                            context.exportImage(
                                it,
                                bitmap,
                                "mermaid_${System.currentTimeMillis()}.png"
                            )
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                    toaster.show(
                        context.getString(R.string.mermaid_export_success),
                        type = ToastType.Success
                    )
                }.onFailure {
                    it.printStackTrace()
                    toaster.show(
                        context.getString(R.string.mermaid_export_failed),
                        type = ToastType.Error
                    )
                }
            }
        )
    }

    val html = remember(code, colorScheme, darkMode) {
        buildMermaidHtml(
            code = code,
            colorScheme = colorScheme,
        )
    }

    val webViewState = rememberWebViewState(
        data = html,
        baseUrl = WEB_VIEW_BASE_URL,
        mimeType = "text/html",
        encoding = "UTF-8",
        interfaces = mapOf(
            "AndroidInterface" to jsInterface
        ),
        settings = {
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
    )

    // 滚动中先占住这块 200dp：Mermaid 的 WebView 高度固定，跳过挂载不会撑动列表，
    // 停稳后再建（创建 WebView + 加载页面是一次几十毫秒的活）。见 ChatScrollActivity.kt。
    val heavySuspended = rememberHeavyContentSuspended()
    val density = LocalDensity.current
    // 拿到回执前维持 200dp 占位；之后按内容高度，最多 480dp（再高就让 WebView 内部滚动）。
    val mermaidHeight = if (renderedHeightPx > 0) {
        with(density) { renderedHeightPx.toDp() }.coerceIn(96.dp, 480.dp)
    } else {
        200.dp
    }

    Box(
        modifier = modifier
    ) {
        if (heavySuspended) {
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp))
                    .height(mermaidHeight)
            )
        } else if (renderError != null) {
            // 失败必须看得见：静默空白会被当成「图还没加载出来」，只能反复滚动。
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f))
                    .padding(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.mermaid_render_failed),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Spacer(Modifier.height(4.dp))
                SelectionContainer {
                    Text(
                        text = code,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 12,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = renderError.orEmpty(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else {
            WebView(
                state = webViewState,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .height(mermaidHeight),
                // 高度贴合内容后，图本身不再需要纵向滚动：把竖向拖拽让给消息列表，
                // 否则手指落在图上时列表「粘住」不动（预览组件同一处理）。
                onCreated = { webView -> attachScrollPassthrough(webView) },
                // 图里的节点链接同样不该把这块 WebView 导航走（没有地址栏与返回键）。
                overrideNavigation = { url ->
                    if (!isPreviewOrigin(url)) openExternally(context, url)
                    true
                },
            )
        }

        if (activity != null) {
            // 查看/下载浮在图的右下角，不再在卡片下方单独占一行（那一行会白吃掉 ~56dp）。
            // 半透明 surface 胶囊描出边界，任何配色的图上都看得见。
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                contentColor = MaterialTheme.colorScheme.onSurface,
                tonalElevation = 3.dp,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 2.dp),
                ) {
                    IconButton(
                        enabled = !heavySuspended,
                        modifier = Modifier.size(40.dp),
                        onClick = {
                            val contentId = WebViewContentCache.store(context.cacheDir, html)
                            navController.navigate(Screen.WebView(contentId = contentId))
                        },
                    ) {
                        Icon(
                            imageVector = HugeIcons.View,
                            contentDescription = stringResource(R.string.code_block_preview),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        enabled = !heavySuspended,
                        modifier = Modifier.size(40.dp),
                        onClick = {
                            webViewState.webView?.evaluateJavascript(
                                "exportSvgToPng();",
                                null
                            )
                        },
                    ) {
                        Icon(
                            imageVector = HugeIcons.Download01,
                            contentDescription = stringResource(R.string.mermaid_export),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

private class MermaidInterface(
    private val onRendered: (Int) -> Unit,
    private val onError: (String) -> Unit,
    private val onExportImage: (String) -> Unit
) {
    @JavascriptInterface
    fun exportImage(base64Image: String) {
        onExportImage(base64Image)
    }

    @JavascriptInterface
    fun onRendered(heightPx: Int) {
        onRendered(heightPx)
    }

    @JavascriptInterface
    fun onError(message: String) {
        onError(message)
    }
}

private fun buildMermaidHtml(
    code: String,
    colorScheme: ColorScheme,
): String {
    val primaryColor = colorScheme.primaryContainer.toCssHex()
    val secondaryColor = colorScheme.secondaryContainer.toCssHex()
    val tertiaryColor = colorScheme.tertiaryContainer.toCssHex()
    val background = colorScheme.background.toCssHex()
    val surface = colorScheme.surface.toCssHex()
    val onPrimary = colorScheme.onPrimaryContainer.toCssHex()
    val onSecondary = colorScheme.onSecondaryContainer.toCssHex()
    val onTertiary = colorScheme.onTertiaryContainer.toCssHex()
    val onBackground = colorScheme.onBackground.toCssHex()
    val errorColor = colorScheme.error.toCssHex()
    val onErrorColor = colorScheme.onError.toCssHex()

    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <script src="${WEB_VIEW_ASSET_URL}/html/mermaid.min.js"></script>
            <style>
                html, body {
                    margin: 0;
                    padding: 0;
                }
                body {
                    background-color: ${background};
                    overflow-x: hidden;
                }
                .mermaid {
                    /* 吃满 WebView 宽度，SVG 由 mermaid 写 viewBox、height:auto 保比例：
                       按屏幕宽渲染，而不是「整页按 1024 宽排版再缩到 200dp」把字压成 6px */
                    width: 100%;
                    padding: 6px 8px;
                    box-sizing: border-box;
                }
                .mermaid svg {
                    max-width: 100% !important;
                    height: auto !important;
                    display: block;
                    margin: 0 auto;
                    background: transparent !important;
                }
            </style>
        </head>
        <body>
            <pre class="mermaid">
                ${code.escapeHtml()}
            </pre>
            <script>
              mermaid.initialize({
                    startOnLoad: false,
                    theme: 'base',
                    themeVariables: {
                        primaryColor: '${primaryColor}',
                        primaryTextColor: '${onPrimary}',
                        primaryBorderColor: '${primaryColor}',

                        secondaryColor: '${secondaryColor}',
                        secondaryTextColor: '${onSecondary}',
                        secondaryBorderColor: '${secondaryColor}',

                        tertiaryColor: '${tertiaryColor}',
                        tertiaryTextColor: '${onTertiary}',
                        tertiaryBorderColor: '${tertiaryColor}',

                        background: '${background}',
                        mainBkg: '${primaryColor}',
                        secondBkg: '${secondaryColor}',

                        lineColor: '${onBackground}',
                        textColor: '${onBackground}',

                        nodeBkg: '${surface}',
                        nodeBorder: '${primaryColor}',
                        clusterBkg: '${surface}',
                        clusterBorder: '${primaryColor}',

                        actorBorder: '${primaryColor}',
                        actorBkg: '${surface}',
                        actorTextColor: '${onBackground}',
                        actorLineColor: '${primaryColor}',

                        taskBorderColor: '${primaryColor}',
                        taskBkgColor: '${primaryColor}',
                        taskTextLightColor: '${onPrimary}',
                        taskTextDarkColor: '${onBackground}',

                        labelColor: '${onBackground}',
                        errorBkgColor: '${errorColor}',
                        errorTextColor: '${onErrorColor}'
                    }
              });

              // 渲染完成/失败都必须回执：没有回执时「空白」与「失败」在 Kotlin 侧完全同形，
              // 用户看到的只是一块永不填充的 200dp（mermaid 语法错、asset 没加载出来都是这样）。
              (function renderMermaid() {
                function reportHeight() {
                  var h = Math.ceil(document.documentElement.scrollHeight || document.body.scrollHeight || 0);
                  // scrollHeight 是 CSS px；乘 devicePixelRatio 换成物理像素，
                  // Kotlin 侧再用 toDp() 才得到正确高度（否则会小一个 density 倍数）。
                  h = Math.round(h * (window.devicePixelRatio || 1));
                  if (h > 0) AndroidInterface.onRendered(h);
                }
                function fail(err) {
                  var text = (err && (err.message || err.str || err)) || 'unknown error';
                  AndroidInterface.onError(String(text).slice(0, 2000));
                }
                try {
                  var nodes = Array.prototype.slice.call(document.querySelectorAll('.mermaid'));
                  var done = (typeof mermaid.run === 'function')
                    ? mermaid.run({ nodes: nodes })
                    : Promise.resolve().then(function () { mermaid.init(undefined, nodes); });
                  done.then(function () {
                    requestAnimationFrame(function () {
                      reportHeight();
                      setTimeout(reportHeight, 150);
                    });
                  }).catch(fail);
                } catch (e) {
                  fail(e);
                }
                window.addEventListener('resize', reportHeight);
              })();

              window.exportSvgToPng = function() {
                try {
                    const svgElement = document.querySelector('.mermaid svg');
                    if (!svgElement) {
                        AndroidInterface.exportImage('');
                        return;
                    }

                    const canvas = document.createElement('canvas');
                    const ctx = canvas.getContext('2d');

                    const svgRect = svgElement.getBoundingClientRect();
                    const width = svgRect.width;
                    const height = svgRect.height;

                    const scaleFactor = window.devicePixelRatio * 2;
                    canvas.width = width * scaleFactor;
                    canvas.height = height * scaleFactor;

                    const svgXml = new XMLSerializer().serializeToString(svgElement);
                    const svgBase64 = btoa(unescape(encodeURIComponent(svgXml)));

                    const img = new Image();
                    img.onload = function() {
                        ctx.fillStyle = '${background}';
                        ctx.fillRect(0, 0, canvas.width, canvas.height);
                        ctx.drawImage(img, 0, 0, canvas.width, canvas.height);

                        ctx.font = '14px Arial';
                        ctx.fillStyle = '${onBackground}';
                        ctx.fillText('myagent-agent-pure', 20, canvas.height - 10);

                        const pngBase64 = canvas.toDataURL('image/png').split(',')[1];
                        AndroidInterface.exportImage(pngBase64);
                    };
                    img.onerror = function(e) {
                        AndroidInterface.exportImage('');
                    }
                    img.src = 'data:image/svg+xml;base64,' + svgBase64;
                } catch (e) {
                    AndroidInterface.exportImage('');
                }
              };
            </script>
        </body>
        </html>
    """.trimIndent()
}
