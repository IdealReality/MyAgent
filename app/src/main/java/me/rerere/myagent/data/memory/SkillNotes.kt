package me.rerere.myagent.data.memory

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 技能笔记（Skill Notes）—— 记忆引擎里的一层「可自写、可检验、可升级」的笔记。
 *
 * 与 L3 文档的区别：文档是资料，笔记是**做法**。它记的是「什么情况下、按什么步骤、
 * 哪一步容易踩坑」，由模型自己在完成一次任务后写下来，用过之后回填成功/失败，
 * 置信度据此升降；长时间不验证会衰减；攒够证据后可以一键升级成正式技能（SKILL.md）。
 *
 * 与 Skill（SKILL.md）的区别：技能是「挂着就能被 load 的资产」，要人确认才进工具面；
 * 笔记是模型自己的笔记本，随手写、随手改、随时复核。升级是显式的、有证据门槛的动作。
 *
 * 存储：`memory/<scope>/notes/<id>.md`，正文前面是一段极简 frontmatter（`key: value`），
 * 解析与渲染都在本对象里完成，不依赖 YAML 库，可 JVM 单测。
 */
enum class NoteStatus(val wire: String) {
    DRAFT("draft"),
    ACTIVE("active"),
    VERIFIED("verified"),
    DEPRECATED("deprecated");

    companion object {
        fun fromWire(value: String?): NoteStatus =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) } ?: DRAFT
    }
}

/**
 * 一条技能笔记。
 *
 * [trigger] 是「什么时候该想起这条」的判据，检索时它和正文一起进索引 —— 模型写检索词时
 * 往往说的是场景而不是标题，没有 trigger 的笔记几乎只能靠正文撞词命中。
 *
 * [confidence] 0-100，由使用反馈驱动（见 [SkillNoteRules.applyFeedback]），不是用户打分。
 * [verifiedAt] 最近一次「用了并且有效」的时间；衰减从这里算，防止一条笔记靠年头活着。
 */
data class SkillNote(
    val id: String,
    val title: String,
    val description: String = "",
    val trigger: String = "",
    val body: String = "",
    val status: NoteStatus = NoteStatus.DRAFT,
    val confidence: Int = SkillNoteRules.initialConfidence(NoteStatus.DRAFT),
    val uses: Int = 0,
    val wins: Int = 0,
    val losses: Int = 0,
    val tags: List<String> = emptyList(),
    val source: String = "",
    val promotedSkill: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val verifiedAt: Long = 0L,
) {
    /** 是否还该被当作「可用的做法」：废弃的不算。 */
    val active: Boolean get() = status != NoteStatus.DEPRECATED

    val successRate: Double get() = if (uses <= 0) 0.0 else wins.toDouble() / uses
}

/**
 * 技能笔记的纯规则：解析/渲染/命名/反馈/衰减/复核/重复判定。
 *
 * 所有需要「现在」的函数都显式接收 [nowMs]，不在内部读时钟 —— 否则单测只能靠 sleep
 * 或祈祷，衰减与状态迁移这类时间相关逻辑就没法钉死。
 */
object SkillNoteRules {

    const val MAX_TITLE_CHARS = 120
    const val MAX_DESCRIPTION_CHARS = 400
    const val MAX_TRIGGER_CHARS = 400
    const val MAX_BODY_CHARS = 12_000
    const val MAX_TAGS = 8
    const val MAX_ID_CHARS = 64

    /** 复核窗口：超过这么多天没被验证过的 active/verified 笔记算「待复核」。 */
    const val STALE_DAYS = 60L
    /** 升级为技能的最低证据：verified + 至少用成 2 次 + 正文有实际步骤。 */
    const val PROMOTE_MIN_USES = 2
    const val PROMOTE_MIN_BODY_CHARS = 200
    /** 重复笔记判定阈值（标题+触发场景+描述的 token Jaccard）。 */
    const val DUPLICATE_SIMILARITY = 0.55
    /** 正文少于这么多 token 时不参与判重（短正文的 Jaccard 噪声太大）。 */
    const val MIN_BODY_TOKENS = 6

    fun initialConfidence(status: NoteStatus): Int = when (status) {
        NoteStatus.DRAFT -> 45
        NoteStatus.ACTIVE -> 60
        NoteStatus.VERIFIED -> 85
        NoteStatus.DEPRECATED -> 0
    }

    // ---------- 命名 ----------

    /**
     * 由标题生成稳定的 id：小写、空白与下划线变 `-`、只留字母/数字/CJK 与 `-`。
     *
     * 中文标题会原样保留（Android 文件名支持 UTF-8），不做无意义的拼音转写：
     * 转写要额外词典、还会把「上下文管理」和「上下文管理器」撞成同一个 slug。
     */
    fun slugOf(title: String): String {
        val lowered = title.trim().lowercase(Locale.ROOT)
        val sb = StringBuilder()
        for (c in lowered) {
            when {
                c.isLetterOrDigit() -> sb.append(c)
                c == '-' || c == '_' || c.isWhitespace() -> sb.append('-')
                else -> Unit
            }
        }
        val slug = sb.toString().trim('-').replace(Regex("-{2,}"), "-")
        return slug.take(MAX_ID_CHARS).ifBlank { "note" }
    }

    fun isValidId(id: String): Boolean {
        val trimmed = id.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_ID_CHARS) return false
        if (trimmed.contains("..")) return false
        return trimmed.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    }

    // ---------- 解析 / 渲染 ----------

    /**
     * 解析一篇笔记。frontmatter 缺失或损坏时**不抛错**：把全文当正文、标题取首个标题行，
     * 状态按 draft 处理。笔记是模型自己写的，读到半截文件不能连带把检索打挂。
     */
    fun parse(text: String, fallbackId: String): SkillNote {
        val normalized = text.replace("\r\n", "\n")
        val lines = normalized.lines()
        val start = lines.indexOfFirst { it.trim() == "---" }
        val fields = LinkedHashMap<String, String>()
        var bodyStart = 0
        if (start == 0) {
            val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
            if (end >= 0) {
                val endIndex = end + 1
                for (i in 1 until endIndex) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    if (key.isNotEmpty()) fields[key] = value
                }
                bodyStart = endIndex + 1
            }
        }
        val body = lines.drop(bodyStart).joinToString("\n").trim()
        val title = fields["title"].orEmpty().ifBlank {
            body.lineSequence().firstOrNull { it.startsWith("#") }?.trimStart('#', ' ')?.trim()
                ?: fallbackId
        }
        return SkillNote(
            id = fields["id"]?.takeIf { isValidId(it) } ?: fallbackId,
            title = title.take(MAX_TITLE_CHARS),
            description = fields["description"].orEmpty().take(MAX_DESCRIPTION_CHARS),
            trigger = fields["trigger"].orEmpty().take(MAX_TRIGGER_CHARS),
            body = body.take(MAX_BODY_CHARS),
            status = NoteStatus.fromWire(fields["status"]),
            confidence = fields["confidence"]?.toIntOrNull()?.coerceIn(0, 100)
                ?: initialConfidence(NoteStatus.fromWire(fields["status"])),
            uses = fields["uses"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            wins = fields["wins"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            losses = fields["losses"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            tags = fields["tags"].orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(MAX_TAGS),
            source = fields["source"].orEmpty(),
            promotedSkill = fields["promoted_skill"].orEmpty(),
            createdAt = fields["created"]?.toLongOrNull() ?: 0L,
            updatedAt = fields["updated"]?.toLongOrNull() ?: 0L,
            verifiedAt = fields["verified"]?.toLongOrNull() ?: 0L,
        )
    }

    /** 渲染成落盘文本。frontmatter 的每个值都压成单行，避免标题里的换行把结构打断。 */
    fun render(note: SkillNote): String = buildString {
        appendLine("---")
        appendLine("id: ${note.id}")
        appendLine("title: ${oneLine(note.title)}")
        if (note.description.isNotBlank()) appendLine("description: ${oneLine(note.description)}")
        if (note.trigger.isNotBlank()) appendLine("trigger: ${oneLine(note.trigger)}")
        appendLine("status: ${note.status.wire}")
        appendLine("confidence: ${note.confidence.coerceIn(0, 100)}")
        appendLine("uses: ${note.uses}")
        appendLine("wins: ${note.wins}")
        appendLine("losses: ${note.losses}")
        if (note.tags.isNotEmpty()) appendLine("tags: ${note.tags.joinToString(", ")}")
        if (note.source.isNotBlank()) appendLine("source: ${oneLine(note.source)}")
        if (note.promotedSkill.isNotBlank()) appendLine("promoted_skill: ${oneLine(note.promotedSkill)}")
        appendLine("created: ${note.createdAt}")
        appendLine("updated: ${note.updatedAt}")
        appendLine("verified: ${note.verifiedAt}")
        appendLine("---")
        appendLine()
        append(note.body.trim())
        appendLine()
    }

    private fun oneLine(value: String): String = value.replace('\n', ' ').trim()

    /** 校验写入边界：内容问题返回人话原因，返回 null 表示通过。 */
    fun validate(note: SkillNote): String? = when {
        !isValidId(note.id) -> "invalid id: '${note.id}' (letters/digits/-/_ only, ≤$MAX_ID_CHARS chars)"
        note.title.isBlank() -> "title is blank"
        note.title.length > MAX_TITLE_CHARS -> "title too long (${note.title.length} > $MAX_TITLE_CHARS)"
        note.trigger.length > MAX_TRIGGER_CHARS -> "trigger too long (${note.trigger.length} > $MAX_TRIGGER_CHARS)"
        note.description.length > MAX_DESCRIPTION_CHARS ->
            "description too long (${note.description.length} > $MAX_DESCRIPTION_CHARS)"
        note.body.length > MAX_BODY_CHARS -> "body too long (${note.body.length} > $MAX_BODY_CHARS)"
        note.tags.size > MAX_TAGS -> "too many tags (${note.tags.size} > $MAX_TAGS)"
        note.body.isBlank() -> "body is blank — a note with no steps is not reusable"
        else -> null
    }

    // ---------- 生命周期 ----------

    /** 新建草稿：置信度从 DRAFT 起步，时间戳由调用方给。 */
    fun newNote(
        title: String,
        trigger: String,
        body: String,
        nowMs: Long,
        id: String = slugOf(title),
        description: String = "",
        tags: List<String> = emptyList(),
        source: String = "",
    ): SkillNote = SkillNote(
        id = if (isValidId(id)) id else slugOf(title),
        title = title.trim().take(MAX_TITLE_CHARS),
        description = description.trim().take(MAX_DESCRIPTION_CHARS),
        trigger = trigger.trim().take(MAX_TRIGGER_CHARS),
        body = body.trim().take(MAX_BODY_CHARS),
        status = NoteStatus.DRAFT,
        confidence = initialConfidence(NoteStatus.DRAFT),
        tags = tags.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_TAGS),
        source = source,
        createdAt = nowMs,
        updatedAt = nowMs,
        verifiedAt = 0L,
    )

    /**
     * 回填一次使用结果。成功 +10、失败 -15（失败比成功信息量大：一次踩坑就该按住它）。
     *
     * 状态迁移只看本条的累计证据，不看全局：`confidence >= 75 && uses >= 2` → verified；
     * `confidence <= 20` → deprecated；用户手动废弃的不因为一次成功自动复活。
     */
    fun applyFeedback(note: SkillNote, worked: Boolean, nowMs: Long, detail: String = ""): SkillNote {
        val uses = note.uses + 1
        val wins = note.wins + if (worked) 1 else 0
        val losses = note.losses + if (worked) 0 else 1
        val delta = if (worked) 10 else -15
        val confidence = (note.confidence + delta).coerceIn(0, 100)
        val status = when {
            note.status == NoteStatus.DEPRECATED && confidence > 20 -> NoteStatus.ACTIVE
            confidence <= 20 -> NoteStatus.DEPRECATED
            confidence >= 75 && uses >= 2 -> NoteStatus.VERIFIED
            note.status == NoteStatus.DRAFT && confidence >= 55 -> NoteStatus.ACTIVE
            else -> note.status
        }
        // 失败必须留痕（哪怕调用方没给 detail）：下一次读这条笔记时，最先要知道的是
        // 「它上回翻车了」，而不是它原本步骤写得多漂亮。
        val body = if (detail.isBlank() && worked) {
            note.body
        } else {
            val suffix = if (worked) "有效" else "失效"
            val tail = detail.trim().take(200).ifBlank { "（未记录原因）" }
            "${note.body.trimEnd()}\n\n- ${formatDay(nowMs)} $suffix：$tail"
        }
        return note.copy(
            body = body.take(MAX_BODY_CHARS),
            status = status,
            confidence = confidence,
            uses = uses,
            wins = wins,
            losses = losses,
            updatedAt = nowMs,
            verifiedAt = if (worked) nowMs else note.verifiedAt,
        )
    }

    /**
     * 时间衰减：每满 30 天未验证 -8，并做状态降级。
     *
     * 衰减是「复核提醒」的替代品：用户不会主动来点验证，笔记必须自己变旧。
     * 连续多次衰减不能把置信度扣成负数，`coerceAtLeast(0)` 兜底。
     */
    fun decay(note: SkillNote, nowMs: Long): SkillNote {
        if (note.status == NoteStatus.DEPRECATED) return note
        val anchor = maxOf(note.verifiedAt, note.updatedAt, note.createdAt)
        if (anchor <= 0L) return note
        val ageDays = (nowMs - anchor) / DAY_MS
        val steps = (ageDays / 30L).toInt()
        if (steps <= 0) return note
        val confidence = (note.confidence - steps * 8).coerceAtLeast(0)
        val status = when {
            confidence <= 20 -> NoteStatus.DEPRECATED
            note.status == NoteStatus.VERIFIED && ageDays > STALE_DAYS -> NoteStatus.ACTIVE
            note.status == NoteStatus.ACTIVE && ageDays > 2 * STALE_DAYS -> NoteStatus.DRAFT
            note.status == NoteStatus.DRAFT && note.uses == 0 && ageDays > 3 * STALE_DAYS ->
                NoteStatus.DEPRECATED
            else -> note.status
        }
        return note.copy(confidence = confidence, status = status)
    }

    /** 复核报告：只指出问题与建议，不偷偷改数据（改由 tool/UI 显式执行）。 */
    data class ReviewReport(
        val total: Int,
        val active: Int,
        val stale: List<SkillNote>,
        val lowConfidence: List<SkillNote>,
        val duplicates: List<Pair<SkillNote, SkillNote>>,
        val promotable: List<SkillNote>,
        val deprecatedCandidates: List<SkillNote>,
    )

    fun review(notes: List<SkillNote>, nowMs: Long): ReviewReport {
        val decayed = notes.map { decay(it, nowMs) }.filter { it.status != NoteStatus.DEPRECATED }
        val stale = decayed.filter { n ->
            val anchor = maxOf(n.verifiedAt, n.updatedAt, n.createdAt)
            anchor > 0L && (nowMs - anchor) / DAY_MS > STALE_DAYS
        }
        val lowConfidence = decayed.filter { it.confidence < 40 }
        val duplicates = ArrayList<Pair<SkillNote, SkillNote>>()
        for (i in decayed.indices) {
            for (j in i + 1 until decayed.size) {
                if (similarity(decayed[i], decayed[j]) >= DUPLICATE_SIMILARITY) {
                    duplicates.add(decayed[i] to decayed[j])
                }
            }
        }
        val promotable = decayed.filter {
            it.status == NoteStatus.VERIFIED &&
                it.uses >= PROMOTE_MIN_USES &&
                it.body.length >= PROMOTE_MIN_BODY_CHARS
        }
        val deprecatedCandidates = decayed.filter { it.status == NoteStatus.DRAFT && it.uses == 0 &&
            it.confidence < 30 }
        return ReviewReport(
            total = notes.size,
            active = decayed.size,
            stale = stale,
            lowConfidence = lowConfidence,
            duplicates = duplicates,
            promotable = promotable,
            deprecatedCandidates = deprecatedCandidates,
        )
    }

    /**
     * 两条笔记的相似度。
     *
     * 只看标题+触发场景会误报：同一句长模板（「给 X 项目加一个页面，并在导航图里注册路由，
     * 最后跑一次编译验证」）只要换个对象名，metadata 的 Jaccard 就会很高，但正文步骤可能
     * 完全不同。所以两边正文都够长时，取 **metadata 相似度与正文相似度的较小值** ——
     * 判重要求「说的场景一样」且「做的步骤也一样」；正文太短的笔记退化成只看 metadata。
     *
     * 分词复用 [MemoryTokenizer]（CJK 二元组 + 拉丁词），与检索侧同一套切法，
     * 避免「搜得到但判重判不出」这类两套规则打架。
     */
    fun similarity(a: SkillNote, b: SkillNote): Double {
        val metaA = MemoryTokenizer.tokenize("${a.title} ${a.trigger} ${a.description}").toSet()
        val metaB = MemoryTokenizer.tokenize("${b.title} ${b.trigger} ${b.description}").toSet()
        val meta = jaccard(metaA, metaB)
        val bodyA = MemoryTokenizer.tokenize(a.body).toSet()
        val bodyB = MemoryTokenizer.tokenize(b.body).toSet()
        val bodyComparable = bodyA.size >= MIN_BODY_TOKENS && bodyB.size >= MIN_BODY_TOKENS
        return if (bodyComparable) minOf(meta, jaccard(bodyA, bodyB)) else meta
    }

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }.toDouble()
        val union = (a + b).size.toDouble()
        return if (union <= 0.0) 0.0 else inter / union
    }

    /**
     * 把一条笔记转成 SKILL.md 文本（不含 frontmatter 里的 name/description 缺失风险：
     * 两者都补默认值，因为 SkillManager 的解析要求它们存在）。
     */
    fun toSkillMarkdown(note: SkillNote, skillName: String): String = buildString {
        appendLine("---")
        appendLine("name: $skillName")
        appendLine("description: ${oneLine(note.description.ifBlank { note.title }).take(200)}")
        appendLine("---")
        appendLine()
        appendLine("# ${note.title}")
        appendLine()
        if (note.trigger.isNotBlank()) {
            appendLine("## 何时使用")
            appendLine(note.trigger.trim())
            appendLine()
        }
        appendLine("## 步骤")
        appendLine()
        appendLine(note.body.trim())
        appendLine()
        appendLine("> 由技能笔记 `${note.id}` 升级（置信度 ${note.confidence}，用过 ${note.uses} 次，成功 ${note.wins} 次）。")
    }

    fun formatDay(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))

    fun formatDayTime(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ms))

    private const val DAY_MS = 24L * 60L * 60L * 1000L
}
