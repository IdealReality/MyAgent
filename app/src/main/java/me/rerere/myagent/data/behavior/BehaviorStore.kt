package me.rerere.myagent.data.behavior

import me.rerere.myagent.data.memory.MemLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 行为流存储：`files/assistants/memory/<scopeId>/behaviors/YYYY-MM.jsonl`。
 *
 * 与 L2 episodes 同一套落盘纪律（同步 append、按月份分文件、写坏的行读时丢弃），
 * 但多两条约束：
 *  - **单文件上限**：超过 [MAX_FILE_BYTES] 时保留最近 [KEEP_LINES_AFTER_PRUNE] 行重写，
 *    行为流是高频写入的，不设上限会在几个月内把目录撑到几十 MB。
 *  - **读取必须限流**：只从最新月份往前读，累计够 [limit] 就停，避免每次注入都扫全历史。
 *
 * 纯 java.io.File，可 JVM 单测。
 */
class BehaviorStore(
    memoryRoot: File,
) {
    private val root: File = memoryRoot

    companion object {
        private const val TAG = "BehaviorStore"
        const val MAX_FILE_BYTES = 512L * 1024
        const val KEEP_LINES_AFTER_PRUNE = 1500
        /** 单次读取的硬上限（跨所有月份文件）。 */
        const val MAX_READ_EVENTS = 500
    }

    fun dirFor(scopeId: String): File = File(File(root, scopeId), "behaviors")

    private fun monthKey(ts: Long): String =
        SimpleDateFormat("yyyy-MM", Locale.US).format(Date(ts))

    fun append(scopeId: String, event: BehaviorEvent) {
        runCatching {
            val dir = dirFor(scopeId)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "${monthKey(event.ts)}.jsonl")
            file.appendText(BehaviorCodec.encode(event) + "\n")
            if (file.length() > MAX_FILE_BYTES) prune(file)
        }.onFailure { MemLog.w(TAG, "append failed: ${it.message}") }
    }

    /** 超限时保留最后 [KEEP_LINES_AFTER_PRUNE] 行（原子替换）。 */
    private fun prune(file: File) {
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        if (lines.size <= KEEP_LINES_AFTER_PRUNE) return
        val kept = lines.takeLast(KEEP_LINES_AFTER_PRUNE)
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(kept.joinToString("") { it + "\n" })
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    /** 单 scope 最新在前。 */
    fun readScope(scopeId: String, limit: Int): List<BehaviorEvent> {
        if (limit <= 0) return emptyList()
        // 必须从**最新月份**往前读：月份文件按名字升序，早期实现从头（最旧）读并在读满后 break，
        // 会把新月份里更新的行为整段截掉（注入就退化成「几个月前的」）。
        val files = monthFiles(scopeId).asReversed()
        val out = ArrayList<BehaviorEvent>(minOf(limit, 64))
        for (file in files) {
            val events = runCatching { file.readLines() }
                .getOrDefault(emptyList())
                .mapNotNull { BehaviorCodec.parse(it) }
                .sortedByDescending { it.ts }
            out += events
            if (out.size >= limit) break
        }
        return out.sortedByDescending { it.ts }.take(limit)
    }

    /** 多 scope 合并（私有 + 共用），按时间倒序。 */
    fun read(scopeIds: List<String>, limit: Int): List<BehaviorHit> {
        if (scopeIds.isEmpty() || limit <= 0) return emptyList()
        val capped = minOf(limit, MAX_READ_EVENTS)
        val perScope = scopeIds.flatMap { scope ->
            readScope(scope, capped).map { BehaviorHit(scope, it) }
        }
        return perScope.sortedByDescending { it.event.ts }.take(capped)
    }

    /**
     * 关键词检索（行为流不需要向量：条目短、字段固定，包含匹配 + 命中的事件更近优先足够）。
     * query 为空时退化为 [read]。
     */
    fun search(
        scopeIds: List<String>,
        query: String,
        limit: Int,
        sinceDays: Int? = null,
    ): List<BehaviorHit> {
        val capped = minOf(limit, MAX_READ_EVENTS).coerceAtLeast(1)
        val terms = query.lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        val since = sinceDays?.let { System.currentTimeMillis() - it * 86_400_000L }
        val pool = read(scopeIds, MAX_READ_EVENTS)
            .asSequence()
            .filter { since == null || it.event.ts >= since }
        if (terms.isEmpty()) return pool.take(capped).toList()
        return pool
            .mapNotNull { hit ->
                val haystack = buildString {
                    append(hit.event.action.lowercase(Locale.ROOT)).append(' ')
                    append(hit.event.target.lowercase(Locale.ROOT)).append(' ')
                    append(hit.event.detail.lowercase(Locale.ROOT))
                }
                val matched = terms.count { haystack.contains(it) }
                if (matched == 0) null else matched to hit
            }
            // 命中词数优先，其次时间新
            .sortedWith(compareByDescending<Pair<Int, BehaviorHit>> { it.first }
                .thenByDescending { it.second.event.ts })
            .take(capped)
            .map { it.second }
            .toList()
    }

    /** 删掉一条事件（按 id；找到所在月份文件重写）。 */
    fun delete(scopeId: String, id: String): Boolean {
        for (file in monthFiles(scopeId)) {
            val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
            val idx = lines.indexOfFirst { BehaviorCodec.parse(it)?.id == id }
            if (idx < 0) continue
            return runCatching {
                if (lines.size == 1) {
                    file.delete()
                } else {
                    val remaining = lines.toMutableList().apply { removeAt(idx) }
                    val tmp = File(file.parentFile, file.name + ".tmp")
                    tmp.writeText(remaining.joinToString("") { it + "\n" })
                    if (!tmp.renameTo(file)) {
                        file.delete()
                        tmp.renameTo(file)
                    }
                }
                true
            }.getOrDefault(false)
        }
        return false
    }

    /** 清空一个 scope 的全部行为（记忆页「清空」按钮）。 */
    fun clear(scopeId: String): Boolean = runCatching {
        monthFiles(scopeId).forEach { it.delete() }
        true
    }.getOrDefault(false)

    fun sizeOf(scopeId: String): Int =
        monthFiles(scopeId).sumOf { file ->
            runCatching { file.readLines().count { BehaviorCodec.parse(it) != null } }.getOrDefault(0)
        }

    /** 月份文件按名字升序（旧→新）。 */
    private fun monthFiles(scopeId: String): List<File> {
        val dir = dirFor(scopeId)
        if (!dir.exists()) return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
            ?.sortedBy { it.name }
            ?: emptyList()
    }
}
