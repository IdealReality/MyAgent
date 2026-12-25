package me.rerere.myagent.ui.components.webview

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归：滚动把 Mermaid/Canvas 的 WebView 卸载后重建，卡片必须重新加载页面而不是空白。
 *
 * 根因是「已加载」记忆只比内容，不比实例；`WebViewState` 活得比 `WebView` 长，
 * 新实例于是被判定成内容未变化而跳过 `loadDataWithBaseURL`。
 */
class WebViewLoadPolicyTest {

    private fun html(text: String = "<html><body>hi</body></html>") = WebContent.Data(
        data = text,
        baseUrl = WEB_VIEW_BASE_URL,
        encoding = "utf-8",
        mimeType = "text/html",
    )

    @Test
    fun `a fresh instance always loads`() {
        val memory = LoadedContentMemory()
        assertTrue(memory.needsLoad(html(), instance = Any(), forceReload = false))
    }

    @Test
    fun `the same instance does not reload the same content`() {
        val memory = LoadedContentMemory()
        val instance = Any()
        val content = html()

        memory.markLoaded(instance, content)

        assertFalse(memory.needsLoad(content, instance, forceReload = false))
        // 内容对象重建但相等（例如重组里 copy 了一份）也不该重载整页。
        assertFalse(memory.needsLoad(html(), instance, forceReload = false))
    }

    @Test
    fun `a rebuilt instance reloads even when the content is unchanged`() {
        val memory = LoadedContentMemory()
        val released = Any()
        val rebuilt = Any()
        val content = html()

        memory.markLoaded(released, content)
        memory.invalidate(released)

        assertTrue(memory.needsLoad(content, rebuilt, forceReload = false))
    }

    @Test
    fun `a reused instance reloads after it was detached`() {
        // AndroidView 的 onReset 会先把实例交还，下一次 update 可能还是同一个对象。
        val memory = LoadedContentMemory()
        val instance = Any()
        val content = html()

        memory.markLoaded(instance, content)
        memory.invalidate(instance)

        assertTrue(memory.needsLoad(content, instance, forceReload = false))
    }

    @Test
    fun `changed content reloads the same instance`() {
        val memory = LoadedContentMemory()
        val instance = Any()

        memory.markLoaded(instance, html("one"))

        assertTrue(memory.needsLoad(html("two"), instance, forceReload = false))
    }

    @Test
    fun `an explicit reload bypasses the memory`() {
        val memory = LoadedContentMemory()
        val instance = Any()
        val content = html()
        memory.markLoaded(instance, content)

        assertTrue(memory.needsLoad(content, instance, forceReload = true))
    }

    @Test
    fun `a stale release callback keeps the live instance's memory`() {
        // 旧实例的 onRelease 跑到新实例挂载之后（回调顺序不保证），不能把新实例的记录抹掉。
        val memory = LoadedContentMemory()
        val released = Any()
        val live = Any()
        val content = html()

        memory.markLoaded(live, content)
        memory.invalidate(released)

        assertSame(content, memory.content)
        assertSame(live, memory.owner)
        assertFalse(memory.needsLoad(content, live, forceReload = false))
    }

    @Test
    fun `a bare invalidation forgets everything`() {
        val memory = LoadedContentMemory()
        val instance = Any()

        memory.markLoaded(instance, html())
        memory.invalidate()

        assertNull(memory.content)
        assertNull(memory.owner)
        assertTrue(memory.needsLoad(html(), instance, forceReload = false))
    }
}
