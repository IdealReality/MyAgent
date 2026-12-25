package me.rerere.myagent.ui.pages.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/**
 * 消息列表「正在拖拽 / 惯性滑行」的共享信号，默认 false（不在聊天页时）。
 *
 * 传的是 [State] 而不是 Boolean：值一变就换掉 CompositionLocal 的写法会让整个 LazyColumn
 * 的可见项在一次拖拽开始/结束时集体重组，等于在拖拽的起手帧上再加一次卡顿。传状态对象时
 * 只有真正读它的叶子（内嵌 WebView 那几处）会重组。
 *
 * 为什么需要这个信号：内嵌 WebView（模型生成的 html/svg 卡片、mermaid、画布）创建一次就是
 * 几十到上百毫秒的主线程开销，而 LazyColumn 每滚进一条新消息都必须当场 compose。历史里连着
 * 几张卡片时，一次上滑就要付好几次这种开销 —— 用户看到的就是「拖拽被拽住、只有屏幕上那点
 * 内容跟得上手指」。滚动期间先挂等高占位、停稳后再挂 WebView，把这个成本移到手势之后。
 */
internal val LocalChatListScrolling = compositionLocalOf<State<Boolean>> { mutableStateOf(false) }

/** 滚动停稳后等这么久再挂重量级内容：手指抬起与惯性滑行之间还有一段，避免来回抖动。 */
internal const val CHAT_HEAVY_CONTENT_SETTLE_MS = 140L

/**
 * 当前是否应该推迟重量级内容（内嵌 WebView 等）的挂载。
 *
 * true = 正在滚动，或刚停下还没过 [CHAT_HEAVY_CONTENT_SETTLE_MS]。自己负责挂载的调用方应
 * 保持外层容器高度不变，只跳过昂贵的子内容，这样停稳后不会撑动列表。
 */
@Composable
internal fun rememberHeavyContentSuspended(): Boolean {
    val scrolling by LocalChatListScrolling.current
    var suspended by remember { mutableStateOf(scrolling) }
    LaunchedEffect(scrolling) {
        if (scrolling) {
            suspended = true
        } else {
            delay(CHAT_HEAVY_CONTENT_SETTLE_MS)
            suspended = false
        }
    }
    return suspended
}
