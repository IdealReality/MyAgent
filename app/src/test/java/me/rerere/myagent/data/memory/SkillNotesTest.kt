package me.rerere.myagent.data.memory

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillNotesTest {

    private val day = 24L * 60L * 60L * 1000L

    private fun note(
        title: String,
        trigger: String = "当我需要做一次可复用的操作时",
        body: String = "## 步骤\n1. 先读现状\n2. 再改\n3. 跑最小验证",
        now: Long = 1_700_000_000_000L,
        id: String = SkillNoteRules.slugOf(title),
    ): SkillNote = SkillNoteRules.newNote(
        title = title,
        trigger = trigger,
        body = body,
        nowMs = now,
        id = id,
    )

    @Test
    fun `render and parse round-trip keeps lifecycle fields`() {
        val original = note("给 Android 项目加一个新页面")
            .copy(status = NoteStatus.ACTIVE, confidence = 62, uses = 3, wins = 2, losses = 1, tags = listOf("android", "compose"))
        val parsed = SkillNoteRules.parse(SkillNoteRules.render(original), original.id)
        assertEquals(original.id, parsed.id)
        assertEquals(original.title, parsed.title)
        assertEquals(original.trigger, parsed.trigger)
        assertEquals(original.body, parsed.body)
        assertEquals(NoteStatus.ACTIVE, parsed.status)
        assertEquals(62, parsed.confidence)
        assertEquals(3, parsed.uses)
        assertEquals(2, parsed.wins)
        assertEquals(1, parsed.losses)
        assertEquals(listOf("android", "compose"), parsed.tags)
    }

    @Test
    fun `parse survives a broken frontmatter instead of throwing`() {
        val raw = "---\ntitle: 坏掉的笔记\nstatus: nonsense\nconfidence: 999\n---\n\n# 正文标题\n步骤"
        val parsed = SkillNoteRules.parse(raw, "fallback")
        assertEquals("坏掉的笔记", parsed.title)
        assertEquals("fallback", parsed.id)
        assertEquals(NoteStatus.DRAFT, parsed.status)
        assertTrue(parsed.confidence in 0..100)
        assertTrue(parsed.body.contains("步骤"))
    }

    @Test
    fun `slug rejects separators and long ids`() {
        val slug = SkillNoteRules.slugOf("../../etc/passwd")
        assertFalse(slug.contains("/"))
        assertFalse(slug.contains(".."))
        assertFalse(SkillNoteRules.isValidId("a/b"))
        assertFalse(SkillNoteRules.isValidId(".."))
        assertTrue(SkillNoteRules.isValidId("android-new-page"))
        assertTrue(SkillNoteRules.isValidId("给-android-加页面"))
    }

    @Test
    fun `successful feedback climbs to verified and failure demotes`() {
        var n = note("重试失败的构建")
        assertEquals(NoteStatus.DRAFT, n.status)
        n = SkillNoteRules.applyFeedback(n, worked = true, nowMs = n.createdAt + day)
        assertEquals(NoteStatus.ACTIVE, n.status)
        n = SkillNoteRules.applyFeedback(n, worked = true, nowMs = n.createdAt + 2 * day)
        n = SkillNoteRules.applyFeedback(n, worked = true, nowMs = n.createdAt + 3 * day)
        assertEquals(NoteStatus.VERIFIED, n.status)
        assertEquals(3, n.uses)
        assertEquals(3, n.wins)
        assertTrue(n.verifiedAt > 0)

        var m = note("一次就翻车的做法")
        repeat(3) { m = SkillNoteRules.applyFeedback(m, worked = false, nowMs = m.createdAt + (it + 1) * day) }
        assertEquals(NoteStatus.DEPRECATED, m.status)
        assertEquals(3, m.losses)
        assertTrue(m.body.contains("失效"))
    }

    @Test
    fun `time decay lowers confidence and demotes status`() {
        val verified = note("验证过但很久没再用的做法").copy(
            status = NoteStatus.VERIFIED,
            confidence = 85,
            uses = 4,
            wins = 4,
            verifiedAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_000_000L,
            createdAt = 1_700_000_000_000L,
        )
        val decayed = SkillNoteRules.decay(verified, 1_700_000_000_000L + 100 * day)
        assertTrue("confidence must fall", decayed.confidence < verified.confidence)
        assertEquals(NoteStatus.ACTIVE, decayed.status)

        val ancient = SkillNoteRules.decay(verified, 1_700_000_000_000L + 400 * day)
        assertEquals(NoteStatus.DEPRECATED, ancient.status)
    }

    @Test
    fun `review reports duplicates, stale and promotable notes`() {
        val now = 1_700_000_000_000L
        val a = note("给 Android 项目加页面", trigger = "需要在 Android 项目里新增一个 Compose 页面时", now = now)
            .copy(status = NoteStatus.VERIFIED, confidence = 90, uses = 3, wins = 3, body = "步骤".repeat(120), verifiedAt = now, updatedAt = now)
        val b = note("Android 项目加页面", trigger = "需要在 Android 项目里新增一个 Compose 页面时", now = now)
            .copy(status = NoteStatus.ACTIVE, confidence = 60, updatedAt = now)
        val stale = note("很久以前的做法", trigger = "某些老项目", now = now - 200 * day)
            .copy(status = NoteStatus.ACTIVE, confidence = 80, updatedAt = now - 200 * day, createdAt = now - 200 * day)

        val report = SkillNoteRules.review(listOf(a, b, stale), now)
        assertEquals(3, report.total)
        assertTrue("near-identical titles must pair up", report.duplicates.any { (x, y) -> x.id == a.id && y.id == b.id })
        assertTrue(report.stale.any { it.id == stale.id })
        assertTrue("verified + used + long body is promotable", report.promotable.any { it.id == a.id })
    }

    @Test
    fun `store creates unique ids and excludes deprecated notes from catalog`() {
        val root = Files.createTempDirectory("skill-notes").toFile()
        try {
            val memory = AssistantMemoryStore(root)
            val store = SkillNoteStore(memory)
            val scope = "a-test"

            val first = store.create(scope, note("重复标题"))
            val second = store.create(scope, note("重复标题"))
            assertEquals("重复标题", first.id)
            assertEquals("重复标题-2", second.id)

            val deprecated = store.create(scope, note("已废弃的做法").copy(status = NoteStatus.DEPRECATED))
            assertNotNull(store.read(scope, deprecated.id))

            val docs = MemoryCatalog.buildDocs(memory, scope)
            assertTrue(docs.any { it.layer == "N" && it.title == "重复标题" })
            assertTrue("deprecated notes must not be recalled", docs.none { it.layer == "N" && it.title == "已废弃的做法" })

            val ok = store.delete(scope, first.id)
            assertTrue(ok)
            assertNull(store.read(scope, first.id))
            assertEquals(2, store.list(scope).size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `explicit status edits survive the store and deprecated drops out of recall`() {
        val root = Files.createTempDirectory("skill-notes-status").toFile()
        try {
            val memory = AssistantMemoryStore(root)
            val store = SkillNoteStore(memory)
            val scope = "a-test"
            val created = store.create(scope, note("手动改成已验证的做法"))

            store.write(scope, created.copy(status = NoteStatus.VERIFIED, confidence = 90), upsert = true)
            val verified = store.read(scope, created.id)
            assertEquals(NoteStatus.VERIFIED, verified?.status)
            assertEquals(90, verified?.confidence)

            store.write(scope, verified!!.copy(status = NoteStatus.DEPRECATED), upsert = true)
            assertEquals(NoteStatus.DEPRECATED, store.read(scope, created.id)?.status)
            assertTrue(
                "an explicitly deprecated note must not be recallable",
                MemoryCatalog.buildDocs(memory, scope).none { it.layer == "N" && it.title == created.title },
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `chinese triggers are retrievable through the layer N index`() {
        val root = Files.createTempDirectory("skill-notes-cjk").toFile()
        try {
            val memory = AssistantMemoryStore(root)
            val scope = "a-test"
            SkillNoteStore(memory).create(
                scope,
                note(
                    "给 Android 项目加一个新页面",
                    trigger = "需要在 Android 项目里新增 Compose 页面并接好导航时",
                    body = "1. 在 navigation 图里注册路由\n2. 新建 Screen composable\n3. 跑 compilePureKotlin 验证",
                ),
            )
            val index = MemoryIndex(MemoryCatalog.buildDocs(memory, scope))
            for (query in listOf("加一个新页面", "新增页面", "接好导航")) {
                val hits = index.search(query, layer = "N", limit = 5)
                assertTrue("query '$query' must hit the note, got ${hits.size} hits", hits.isNotEmpty())
                assertEquals("给 Android 项目加一个新页面", hits.first().title)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `different procedures are not reported as duplicates`() {
        val now = 1_700_000_000_000L
        val page = note("给 Android 项目加一个新页面", trigger = "需要在 Compose 项目里新增路由与页面时", now = now)
        val gradle = note("修复 Gradle 构建超时", trigger = "assemble 卡在 lint 或 R8 阶段迟迟不结束时", now = now)
        val report = SkillNoteRules.review(listOf(page, gradle), now)
        assertTrue("unrelated procedures must not be merged", report.duplicates.isEmpty())
        assertTrue(SkillNoteRules.similarity(page, gradle) < SkillNoteRules.DUPLICATE_SIMILARITY)
    }

    @Test
    fun `shared title template with different steps is not a duplicate`() {
        val templateTitle = "给 X 项目加一个新页面并注册导航路由然后跑一次编译验证"
        val templateTrigger = "需要在 Compose 项目里新增页面、接好导航并确认能编译时"
        val a = note(
            templateTitle.replace("X", "Android"),
            trigger = templateTrigger,
            body = "1. 在 navigation 图里注册 route\n2. 新建 Screen composable 并绑定 ViewModel\n3. 处理返回栈与默认参数\n4. 跑 compilePureKotlin 与 assemblePure 验证",
        )
        val b = note(
            templateTitle.replace("X", "iOS"),
            trigger = templateTrigger,
            body = "1. 先复现崩溃并抓 stacktrace\n2. 定位到空指针并补判空\n3. 补一条回归测试\n4. 跑 testPureUnitTest 与 assemblePure 验证",
        )
        val metaOnly = SkillNoteRules.similarity(a.copy(body = ""), b.copy(body = ""))
        assertTrue("the shared template alone is similar by design", metaOnly >= SkillNoteRules.DUPLICATE_SIMILARITY)
        assertTrue(
            "different steps must veto the duplicate verdict (metaOnly=$metaOnly, full=${SkillNoteRules.similarity(a, b)})",
            SkillNoteRules.similarity(a, b) < SkillNoteRules.DUPLICATE_SIMILARITY,
        )
        assertTrue(SkillNoteRules.review(listOf(a, b), a.createdAt).duplicates.isEmpty())

        val sameSteps = b.copy(body = a.body)
        assertTrue(
            "same template and same steps must still pair",
            SkillNoteRules.similarity(a, sameSteps) >= SkillNoteRules.DUPLICATE_SIMILARITY,
        )
    }

    @Test
    fun `promotion renders a skill file with frontmatter`() {
        val n = note("做一个页面").copy(status = NoteStatus.VERIFIED, confidence = 90, uses = 2, wins = 2)
        val md = SkillNoteRules.toSkillMarkdown(n, "android-new-page")
        assertTrue(md.startsWith("---"))
        assertTrue(md.contains("name: android-new-page"))
        assertTrue(md.contains("description:"))
        assertTrue(md.contains("## 步骤"))
        assertTrue(md.contains("## 何时使用"))
    }

    @Test
    fun `validate rejects blank bodies and oversized titles`() {
        val bad = note("空正文").copy(body = " ")
        assertNotNull(SkillNoteRules.validate(bad))
        val long = note("长标题").copy(title = "x".repeat(SkillNoteRules.MAX_TITLE_CHARS + 1))
        assertNotNull(SkillNoteRules.validate(long))
        assertNull(SkillNoteRules.validate(note("正常笔记")))
    }
}
