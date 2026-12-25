package me.rerere.myagent.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 消息列表滚动性能依赖的两条性质：
 *  1. 同一条正文第二次经过时不再做 markdown 解析（MarkdownParseCache 命中）；
 *  2. 卡名围栏在解析阶段就被摘掉 —— AST 与 HTML 管线共用同一棵树（旧实现解析两遍）。
 */
class MarkdownParseCacheTest {

    @Before
    fun setUp() {
        MarkdownParseCache.clearForTest()
    }

    @Test
    fun `second parse of the same text is a cache hit`() {
        val text = "# 标题\n\n" + "正文段落。".repeat(200)

        val first = MarkdownParseCache.getOrParse(text)
        val second = MarkdownParseCache.getOrParse(text)

        assertTrue("同一对象应被复用", first === second)
        val (size, hits, misses) = MarkdownParseCache.statsForTest()
        assertEquals(1, size)
        assertEquals(1, hits)
        assertEquals(1, misses)
    }

    @Test
    fun `prewarm populates the cache without a hit`() {
        val text = "预热正文".repeat(50)

        MarkdownParseCache.prewarm(text)
        MarkdownParseCache.prewarm(text)

        val (size, hits, _) = MarkdownParseCache.statsForTest()
        assertEquals(1, size)
        assertEquals("第二次 prewarm 应命中", 1, hits)
    }

    @Test
    fun `card fence titles are stripped before parsing and carried for the html path`() {
        val content = "前言\n\n```html 情报卡\n<p>hi</p>\n```\n"

        val parsed = parseMarkdown(content)

        assertTrue("html 围栏必须走 HTML 管线", parsed.hasHtml)
        assertEquals(listOf("情报卡"), parsed.cardTitles)
        assertFalse(
            "卡名不能留在送进渲染的正文里",
            parsed.preprocessed.contains("```html 情报卡"),
        )
        assertTrue(parsed.preprocessed.contains("```html"))
        assertTrue(parsed.preprocessed.contains("<p>hi</p>"))
    }

    @Test
    fun `plain markdown carries no card titles`() {
        val parsed = parseMarkdown("## 小标题\n\n普通正文")

        assertFalse(parsed.hasHtml)
        assertTrue(parsed.cardTitles.isEmpty())
        assertTrue(parsed.preprocessed.contains("普通正文"))
    }

    @Test
    fun `entry count stays bounded`() {
        repeat(60) { index ->
            MarkdownParseCache.getOrParse("第 $index 条消息 " + "内容".repeat(100))
        }

        val (size, _, _) = MarkdownParseCache.statsForTest()
        assertTrue("缓存条数必须有上限，实际 $size", size <= 48)
    }

    @Test
    fun `html document prewarm is cached per content`() {
        val content = "```html 地图卡\n<div>地图</div>\n```\n"
        clearMarkdownHtmlCacheForTest()

        prewarmMarkdownHtml(content)
        prewarmMarkdownHtml(content)

        assertEquals(1, markdownHtmlCacheSizeForTest())
        // 预热不应该破坏 AST 缓存（HTML 管线与 AST 共用同一份解析结果）
        assertNotNull(MarkdownParseCache.get(content))
    }

    @Test
    fun `html documents are not built for plain markdown`() {
        val content = "普通正文，没有 html。".repeat(10)
        clearMarkdownHtmlCacheForTest()

        prewarmMarkdownHtml(content)

        assertEquals(0, markdownHtmlCacheSizeForTest())
    }
}
