package me.rerere.myagent.ui.components.webview

/**
 * 决定「这块 WebView 实例是否需要把 [WebContent.Data] 重新写进去」的纯逻辑。
 *
 * 为什么不能只比内容：`AndroidView` 的 `WebView` 实例会被 Compose 反复创建/销毁
 * （LazyColumn 滚出视口、Mermaid/Canvas 在滚动中主动卸载、配置变化），而承载
 * `WebContent` 的 [WebViewState] 往往活得比实例长（它挂在消息卡片自己的组合里）。
 * 只看 `lastLoadedData == content` 会得出「已经加载过了」的错误结论，新实例因此永远
 * 不 `loadDataWithBaseURL` —— 用户看到的是一块透明或空白的卡片，直到内容变化才恢复。
 *
 * 所以判定必须带上**实例身份**：记住是哪个实例吃下了上次的内容，实例不同就必须重载。
 * 另外，实例被 `onReset`/`onRelease` 交还时要显式清掉这条记录（[LoadedContentMemory.invalidate]），
 * 因为它已经 `stopLoading()` 或 `destroy()`，页面不再可信。
 *
 * 纯函数、无 Android 依赖，方便在 JVM 单测里覆盖「卸载后重建」这类只在设备上偶发的问题。
 *
 * @param data 现在要显示的内容。
 * @param lastLoadedData 上次成功写入的内容；null 表示这个 state 还没加载过任何内容。
 * @param lastLoadedOwner 上次吃下内容的那块 WebView 实例；null 表示没有记录。
 * @param instance 现在要渲染的 WebView 实例。
 * @param forceReload 调用方显式要求重载（[WebViewState.reload]）。
 */
internal fun shouldLoadWebContentData(
    data: WebContent.Data,
    lastLoadedData: WebContent.Data?,
    lastLoadedOwner: Any?,
    instance: Any,
    forceReload: Boolean,
): Boolean {
    // 换了实例：旧实例的记录对新实例毫无意义，必须重新 load。
    if (lastLoadedOwner !== instance) return true
    if (forceReload) return true
    // 同一份 data 对象（流式输出里同一个 html 常量）不必逐字符比较。
    if (lastLoadedData === data) return false
    return lastLoadedData != data
}

/**
 * 一块 (内容, 实例) 记忆，回答「现在这块 WebView 里显示的是不是我要的内容」。
 *
 * 被 [WebViewState] 持有：state 活得比 WebView 实例长，但实例身份决定了记忆是否还有效。
 * 这里不引用任何 Android 类型，JVM 单测可以直接构造它。
 */
internal class LoadedContentMemory {
    var content: WebContent.Data? = null
        private set

    /** 录入过内容的 WebView 实例；与现在的实例不同就说明记忆失效。 */
    var owner: Any? = null
        private set

    fun needsLoad(
        data: WebContent.Data,
        instance: Any,
        forceReload: Boolean,
    ): Boolean = shouldLoadWebContentData(
        data = data,
        lastLoadedData = content,
        lastLoadedOwner = owner,
        instance = instance,
        forceReload = forceReload,
    )

    fun markLoaded(instance: Any, data: WebContent.Data) {
        owner = instance
        content = data
    }

    /**
     * 实例 [instance] 被重置/释放：它已经 `stopLoading()` 或 `destroy()`，页面不可信。
     * 传 null 表示无条件清空。
     */
    fun invalidate(instance: Any? = null) {
        if (instance != null && owner !== instance) return
        content = null
        owner = null
    }
}
