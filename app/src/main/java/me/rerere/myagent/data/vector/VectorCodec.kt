package me.rerere.myagent.data.vector

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * 向量与字节之间的唯一转换点，外加排序要用的点积/余弦。
 *
 * 存储格式固定为 little-endian float32：SQLite 里全是字节，谁都能用 `sqlite3` 读出来，但只有
 * 这里的读写两端一致时那些字节才有意义。大端设备会在这里被纠正，调用方不需要知道。
 *
 * 索引里的向量一律 L2 归一化后写入（编码器已保证），所以检索走 [dot] 就够；[cosine] 只是给
 * 非归一化输入的兜底口径，两者不混用。
 */
object VectorCodec {

    /** 一个 [dim] 维向量的字节长度。 */
    fun byteSize(dim: Int): Int = dim * Float.SIZE_BYTES

    fun encode(values: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(byteSize(values.size)).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(values)
        return buffer.array()
    }

    fun decode(bytes: ByteArray): FloatArray {
        require(bytes.size % Float.SIZE_BYTES == 0) {
            "embedding blob is ${bytes.size} bytes, not a whole number of float32 values"
        }
        val floats = FloatArray(bytes.size / Float.SIZE_BYTES)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
        return floats
    }

    /** 原地 L2 归一化；零向量原样返回（归一化对它没有意义，也不该把它变成 NaN）。 */
    fun normalize(values: FloatArray): FloatArray {
        var sum = 0.0
        for (v in values) sum += v.toDouble() * v
        if (sum <= 0.0) return values
        val inv = (1.0 / sqrt(sum)).toFloat()
        for (i in values.indices) values[i] *= inv
        return values
    }

    /** 点积。两侧都归一化时等于余弦。 */
    fun dot(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "dimension mismatch: ${a.size} vs ${b.size}" }
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }

    /** 任意输入的余弦；用于自检和单元测试，检索路径用 [dot]。 */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        var dotProduct = 0.0
        var normA = 0.0
        var normB = 0.0
        require(a.size == b.size) { "dimension mismatch: ${a.size} vs ${b.size}" }
        for (i in a.indices) {
            dotProduct += a[i].toDouble() * b[i]
            normA += a[i].toDouble() * a[i]
            normB += b[i].toDouble() * b[i]
        }
        if (normA <= 0.0 || normB <= 0.0) return 0f
        return (dotProduct / (sqrt(normA) * sqrt(normB))).toFloat()
    }
}
