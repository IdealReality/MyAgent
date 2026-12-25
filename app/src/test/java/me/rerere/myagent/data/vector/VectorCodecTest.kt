package me.rerere.myagent.data.vector

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 字节格式与相似度的判定表。
 *
 * 存储格式是「little-endian float32」这一事实分散在写入与读取两端，任何一端单独看都像对的；
 * 这里同时钉住 roundtrip、归一化与点积=余弦这三个前提，否则一次端序错误只会表现为
 * 「检索结果很奇怪」，而不会报错。
 */
class VectorCodecTest {

    @Test
    fun `encode and decode round-trip exactly`() {
        val values = floatArrayOf(0.5f, -1.25f, 3.0f, 0.0f, 1e-3f)
        val bytes = VectorCodec.encode(values)

        assertEquals(values.size * Float.SIZE_BYTES, bytes.size)
        assertArrayEquals(values, VectorCodec.decode(bytes), 0f)
    }

    @Test
    fun `byte layout is little-endian float32`() {
        val bytes = VectorCodec.encode(floatArrayOf(1.0f))

        // 1.0f 的 IEEE-754 是 0x3F800000；little-endian 的首字节是 0x00。
        assertEquals(1.0f, VectorCodec.decode(bytes)[0], 0f)
        assertEquals(listOf(0, 0, 0x80, 0x3F), bytes.map { it.toInt() and 0xFF })
    }

    @Test
    fun `normalized vectors have a dot product equal to cosine`() {
        val a = VectorCodec.normalize(floatArrayOf(3f, 4f))
        val b = VectorCodec.normalize(floatArrayOf(-4f, 3f))

        assertEquals(0f, VectorCodec.dot(a, b), 1e-6f)
        assertEquals(0f, VectorCodec.cosine(floatArrayOf(3f, 4f), floatArrayOf(-4f, 3f)), 1e-6f)
        assertEquals(1f, VectorCodec.dot(a, a), 1e-6f)
    }

    @Test
    fun `a zero vector is returned unchanged instead of becoming NaN`() {
        val zero = VectorCodec.normalize(floatArrayOf(0f, 0f))

        assertArrayEquals(floatArrayOf(0f, 0f), zero, 0f)
        assertEquals(0f, VectorCodec.cosine(floatArrayOf(0f, 0f), floatArrayOf(1f, 2f)), 0f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `decoding a partial float is refused`() {
        VectorCodec.decode(byteArrayOf(0, 0, 0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `dot refuses mismatched dimensions`() {
        VectorCodec.dot(floatArrayOf(1f, 2f), floatArrayOf(1f))
    }

    @Test
    fun `byteSize matches the encoded size`() {
        assertTrue(VectorCodec.byteSize(768) == 768 * 4)
    }
}
