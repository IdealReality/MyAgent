package me.rerere.myagent.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 回归：流式输出期间预览卡片的高度必须挂在「已经渲染的那份文档」上。
 *
 * 旧实现用流式中的 `code` 算高度缓存键，每个 token 都换一个槽，占位高度反复掉回默认值，
 * 卡片在生成过程中一直抖；而页面真正换文档的时刻是防抖后的 settled 更新。
 */
class PreviewRenderStateTest {

    private val settled = "<html><body><p>hello</p></body></html>"

    @Test
    fun `the rendered document is the settled one`() {
        assertEquals(settled, previewRenderState(settled).document)
    }

    @Test
    fun `the same document always maps to the same height slot`() {
        // 滚动卸载后重建、重组、回到前台都靠这个键复用上次量到的高度。
        assertEquals(
            previewRenderState(settled).heightKey,
            previewRenderState(String(settled.toCharArray())).heightKey,
        )
    }

    @Test
    fun `a half-streamed document never reuses the settled height slot`() {
        val streaming = settled.dropLast(10) + "<p>tok"
        assertNotEquals(
            previewRenderState(settled).heightKey,
            previewRenderState(streaming).heightKey,
        )
    }

    @Test
    fun `height keys follow the document content`() {
        assertNotEquals(
            previewRenderState("<html>a</html>").heightKey,
            previewRenderState("<html>b</html>").heightKey,
        )
    }
}
