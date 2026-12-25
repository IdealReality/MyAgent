package me.rerere.myagent.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 向量库的一行：一个 chunk 的原文 + 它的稠密向量。
 *
 * 表放在 app 自己的 Room 库里（`/app-db/my_agent`），所以模型既能通过 `vector_*` 工具检索，
 * 也能用 `sqlite3 -readonly /app-db/my_agent 'SELECT ...'` 直接看到它。
 *
 * [embedding] 是 little-endian float32 的裸字节，不是 JSON/CSV：768 维一行约 3 KB，JSON 会
 * 膨胀 8–10 倍，而这张表按 chunk 数增长。读写只在 [me.rerere.myagent.data.vector.VectorCodec]
 * 里做，别的地方不要自己解字节。
 *
 * [model] 是**身份**的一部分，不只是展示：换掉向量模型后，同一个 collection 里的旧行属于另一
 * 个语义空间，与新查询算出的余弦没有意义。检索按 (model, dim) 过滤，旧行留在表里但不参与排序，
 * 直到重建。这就是为什么这里要存文件名而不是一个布尔「已索引」。
 */
@Entity(
    tableName = "vector_chunk",
    indices = [
        Index(value = ["collection"]),
        Index(value = ["collection", "source"]),
        Index(value = ["collection", "model", "dim"]),
    ],
)
data class VectorChunkEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    /** 逻辑集合名，模型自定（默认 `default`）。 */
    @ColumnInfo("collection")
    val collection: String,
    /** 来源标识：Rootfs 绝对路径（`/workspace/x.md`）或模型给的文本名（`note:xxx`）。 */
    @ColumnInfo("source")
    val source: String,
    /** `file` / `text`，只用于展示与统计。 */
    @ColumnInfo("source_kind")
    val sourceKind: String,
    @ColumnInfo("chunk_index")
    val chunkIndex: Int,
    /** chunk 所在的小标题（markdown 标题链），没有则为空。 */
    @ColumnInfo("title")
    val title: String = "",
    @ColumnInfo("text")
    val text: String,
    /** little-endian float32，长度 = [dim] * 4。 */
    @ColumnInfo("embedding")
    val embedding: ByteArray,
    @ColumnInfo("dim")
    val dim: Int,
    /** 生成这一行的模型文件名（含扩展名）。语义空间的身份。 */
    @ColumnInfo("model")
    val model: String,
    @ColumnInfo("created_at")
    val createdAt: Long,
) {
    // data class 里的 ByteArray 默认按引用比较；这里没有按值比较的需求，但错误实现会误导
    // 调用方（复制出来的行看起来"不相等"），所以显式写成内容比较。
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VectorChunkEntity) return false
        return id == other.id &&
            collection == other.collection &&
            source == other.source &&
            sourceKind == other.sourceKind &&
            chunkIndex == other.chunkIndex &&
            title == other.title &&
            text == other.text &&
            dim == other.dim &&
            model == other.model &&
            createdAt == other.createdAt &&
            embedding.contentEquals(other.embedding)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + collection.hashCode()
        result = 31 * result + source.hashCode()
        result = 31 * result + chunkIndex
        result = 31 * result + text.hashCode()
        result = 31 * result + embedding.contentHashCode()
        return result
    }
}
