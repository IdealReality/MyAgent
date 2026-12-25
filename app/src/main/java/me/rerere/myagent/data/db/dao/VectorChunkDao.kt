package me.rerere.myagent.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import me.rerere.myagent.data.db.entity.VectorChunkEntity

/** 向量库的读写。检索本身在 Kotlin 里算（见 `VectorStore`），这里只提供分页读。 */
@Dao
interface VectorChunkDao {

    @Insert
    suspend fun insertAll(rows: List<VectorChunkEntity>): List<Long>

    /** 重建单条来源前先删掉它的旧行：索引是幂等的，重复索引同一文件不会翻倍。 */
    @Query("DELETE FROM vector_chunk WHERE collection = :collection AND source = :source")
    suspend fun deleteSource(collection: String, source: String): Int

    @Query("DELETE FROM vector_chunk WHERE collection = :collection")
    suspend fun clearCollection(collection: String): Int

    @Query("DELETE FROM vector_chunk")
    suspend fun clearAll(): Int

    @Query("DELETE FROM vector_chunk WHERE collection = :collection AND model = :model")
    suspend fun clearCollectionModel(collection: String, model: String): Int

    @Query(
        """
        SELECT collection AS collection,
               COUNT(*) AS chunks,
               COUNT(DISTINCT source) AS sources,
               MIN(dim) AS minDim,
               MAX(dim) AS maxDim,
               MAX(model) AS model,
               MAX(created_at) AS updatedAt
        FROM vector_chunk
        GROUP BY collection
        ORDER BY collection
        """
    )
    suspend fun collectionStats(): List<VectorCollectionRow>

    @Query(
        """
        SELECT source AS source,
               source_kind AS sourceKind,
               COUNT(*) AS chunks,
               MAX(dim) AS dim,
               MAX(model) AS model,
               MAX(created_at) AS updatedAt
        FROM vector_chunk
        WHERE collection = :collection
        GROUP BY source
        ORDER BY updatedAt DESC
        LIMIT :limit
        """
    )
    suspend fun sources(collection: String, limit: Int): List<VectorSourceRow>

    @Query("SELECT COUNT(*) FROM vector_chunk WHERE collection = :collection AND model = :model AND dim = :dim")
    suspend fun countForModel(collection: String, model: String, dim: Int): Int

    @Query("SELECT COUNT(*) FROM vector_chunk WHERE (:collection IS NULL OR collection = :collection)")
    suspend fun countInCollection(collection: String?): Int

    /**
     * 替换一条来源的全部行。删除与插入必须同事务：中途崩溃留下「已删未插」的来源，检索会
     * 永久丢掉这部分内容，而用户看到的只是一次失败的工具调用。
     */
    @Transaction
    suspend fun replaceSource(collection: String, source: String, rows: List<VectorChunkEntity>) {
        deleteSource(collection, source)
        if (rows.isNotEmpty()) insertAll(rows)
    }

    /**
     * 检索扫描的一页。`collection` 传 null 表示扫全部集合。
     *
     * 只取排序需要的列，不带 `source_kind`/`created_at`（一次检索要过几千行，宽行只是多读页）。
     */
    @Query(
        """
        SELECT id AS id,
               collection AS collection,
               source AS source,
               chunk_index AS chunkIndex,
               title AS title,
               text AS text,
               embedding AS embedding,
               dim AS dim
        FROM vector_chunk
        WHERE (:collection IS NULL OR collection = :collection)
          AND model = :model
          AND dim = :dim
        ORDER BY id
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun page(
        collection: String?,
        model: String,
        dim: Int,
        limit: Int,
        offset: Int,
    ): List<VectorScanRow>

    @Query(
        """
        SELECT COUNT(*) FROM vector_chunk
        WHERE (:collection IS NULL OR collection = :collection)
          AND model = :model
          AND dim = :dim
        """
    )
    suspend fun countForScan(collection: String?, model: String, dim: Int): Int

    /**
     * 前缀扫描的一页：记忆集合按 `memory:<scopeId>` 命名，一次检索要跨多个 scope，而
     * `collection` 精确匹配只能一个个查、`collection` 传 null 又会把工作区文档也扫进来。
     * 前缀把范围钉在「这条检索关心的那族集合」上，查询向量只算一次。
     */
    @Query(
        """
        SELECT id AS id,
               collection AS collection,
               source AS source,
               chunk_index AS chunkIndex,
               title AS title,
               text AS text,
               embedding AS embedding,
               dim AS dim
        FROM vector_chunk
        WHERE collection LIKE :prefix || '%'
          AND model = :model
          AND dim = :dim
        ORDER BY id
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun pageInPrefix(
        prefix: String,
        model: String,
        dim: Int,
        limit: Int,
        offset: Int,
    ): List<VectorScanRow>

    @Query(
        """
        SELECT COUNT(*) FROM vector_chunk
        WHERE collection LIKE :prefix || '%'
          AND model = :model
          AND dim = :dim
        """
    )
    suspend fun countInPrefixForScan(prefix: String, model: String, dim: Int): Int

    @Query("SELECT COUNT(*) FROM vector_chunk WHERE collection LIKE :prefix || '%'")
    suspend fun countInPrefix(prefix: String): Int
}

/** 每个集合的一行统计。 */
data class VectorCollectionRow(
    val collection: String,
    val chunks: Int,
    val sources: Int,
    val minDim: Int,
    val maxDim: Int,
    val model: String,
    val updatedAt: Long,
)

data class VectorSourceRow(
    val source: String,
    val sourceKind: String,
    val chunks: Int,
    val dim: Int,
    val model: String,
    val updatedAt: Long,
)

/** 检索扫描行的投影。 */
data class VectorScanRow(
    val id: Long,
    val collection: String,
    val source: String,
    val chunkIndex: Int,
    val title: String,
    val text: String,
    val embedding: ByteArray,
    val dim: Int,
)
