package me.rerere.myagent.data.memory

/**
 * 技能笔记的存取层：`memory/<scope>/notes/<id>.md`。
 *
 * 只做 IO 与 id 分配，规则全在 [SkillNoteRules]（纯函数，可单测）。写入走
 * [AssistantMemoryStore.writeNoteAtomic] 的 tmp+rename，进程被杀不会留下半截笔记。
 *
 * id 冲突的处理是「重名不是错，覆盖才是」：模型两次写同一主题时多半想写两条不同场景的
 * 做法，所以 `write` 发现 id 已存在就分配 `-2`、`-3` 后缀；明确要改某一条时走 `patch`。
 */
class SkillNoteStore(private val store: AssistantMemoryStore) {

    fun list(scopeId: String): List<SkillNote> =
        store.listNoteFiles(scopeId)
            .mapNotNull { file ->
                val fallbackId = file.name.removeSuffix(".md")
                store.readNoteText(scopeId, file.name)?.let {
                    SkillNoteRules.parse(it, fallbackId).copy(id = fallbackId)
                }
            }
            .sortedByDescending { it.updatedAt }

    fun read(scopeId: String, id: String): SkillNote? {
        if (!SkillNoteRules.isValidId(id)) return null
        val text = store.readNoteText(scopeId, "$id.md") ?: return null
        return SkillNoteRules.parse(text, id).copy(id = id)
    }

    fun exists(scopeId: String, id: String): Boolean =
        SkillNoteRules.isValidId(id) && store.readNoteText(scopeId, "$id.md") != null

    /**
     * 新建一条笔记。[requestedId] 缺省由标题生成；已存在时自动加序号后缀。
     * 返回实际落盘的笔记（id 可能与入参不同）。
     */
    fun create(scopeId: String, note: SkillNote): SkillNote {
        val base = if (SkillNoteRules.isValidId(note.id)) note.id else SkillNoteRules.slugOf(note.title)
        var candidate = base
        var suffix = 2
        while (exists(scopeId, candidate)) {
            candidate = "$base-$suffix"
            suffix += 1
        }
        val stored = note.copy(id = candidate)
        val error = SkillNoteRules.validate(stored)
        require(error == null) { error ?: "" }
        store.writeNoteAtomic(scopeId, "$candidate.md", SkillNoteRules.render(stored))
        return stored
    }

    /** 覆盖写入（id 必须已存在，或调用方明确 upsert）。 */
    fun write(scopeId: String, note: SkillNote, upsert: Boolean = false): SkillNote {
        val error = SkillNoteRules.validate(note)
        require(error == null) { error ?: "" }
        if (!upsert && !exists(scopeId, note.id)) {
            throw IllegalArgumentException("note '${note.id}' does not exist; use write with upsert or create")
        }
        store.writeNoteAtomic(scopeId, "${note.id}.md", SkillNoteRules.render(note))
        return note
    }

    fun delete(scopeId: String, id: String): Boolean {
        if (!SkillNoteRules.isValidId(id)) return false
        return store.deleteNote(scopeId, "$id.md")
    }

    /** 复核（不落盘）：把当前所有笔记按时间衰减一遍再看问题。 */
    fun review(scopeId: String, nowMs: Long): SkillNoteRules.ReviewReport =
        SkillNoteRules.review(list(scopeId), nowMs)

    fun reviewAll(scopeIds: List<String>, nowMs: Long): SkillNoteRules.ReviewReport =
        SkillNoteRules.review(scopeIds.flatMap { list(it) }, nowMs)
}
