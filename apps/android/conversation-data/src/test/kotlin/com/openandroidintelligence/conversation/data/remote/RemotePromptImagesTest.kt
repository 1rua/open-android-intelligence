package com.openandroidintelligence.conversation.data.remote

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import kotlin.test.assertFailsWith
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePromptImagesTest {
    @Test fun `直发校验保留各合法 PNG 色型位深和交错图片的原字节`() {
        val depths = mapOf(0 to listOf(1, 2, 4, 8, 16), 2 to listOf(8, 16), 3 to listOf(1, 2, 4, 8),
            4 to listOf(8, 16), 6 to listOf(8, 16))
        val samples = mapOf(0 to 1, 2 to 3, 3 to 1, 4 to 2, 6 to 4)
        for ((type, allowed) in depths) {
            for (depth in allowed) {
                val pixels = ByteArray(1 + (depth * samples.getValue(type) + 7) / 8)
                val original = png(type, depth, pixels, interlace = 1)
                val result = prepareRemoteImage(RemoteImageLimits()) { original.inputStream() }
                assertTrue(result.original)
                assertArrayEquals(original, result.bytes)
            }
        }
    }

    @Test fun `直发前拒绝校验码不符或解压后扫描行损坏的 PNG`() {
        val badCrc = png(0, 8, byteArrayOf(0, 1)).also { it[29]++ }
        val malformed = listOf(badCrc, png(0, 8, byteArrayOf(5, 1)), png(0, 8, byteArrayOf(0)),
            png(0, 8, byteArrayOf(0, 1, 2)), png(1, 8, byteArrayOf(0, 1)), png(3, 16, byteArrayOf(0, 1, 2)))
        for (bytes in malformed) {
            val failure = assertFailsWith<IOException> { prepareRemoteImage(RemoteImageLimits()) { bytes.inputStream() } }
            assertEquals("IMAGE_FORMAT_UNSUPPORTED", failure.message)
        }
    }

    // 单像素样本的压缩流分成两个连续 IDAT 块，验证跨块读取不会重置解码器。
    private fun png(type: Int, depth: Int, pixels: ByteArray, interlace: Int = 0): ByteArray {
        val bytes = ByteArrayOutputStream()
        val output = DataOutputStream(bytes)
        fun chunk(tag: String, data: ByteArray) {
            val body = tag.toByteArray() + data
            output.writeInt(data.size)
            output.write(body)
            output.writeInt(CRC32().apply { update(body) }.value.toInt())
        }
        output.write(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
        chunk("IHDR", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, depth.toByte(), type.toByte(), 0, 0, interlace.toByte()))
        if (type == 3) chunk("PLTE", byteArrayOf(0, 0, 0))
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { it.write(pixels) }
        val data = compressed.toByteArray()
        chunk("IDAT", data.copyOfRange(0, 3))
        chunk("IDAT", data.copyOfRange(3, data.size))
        chunk("IEND", byteArrayOf())
        return bytes.toByteArray()
    }

    @Test fun `尺寸头与实际数据长度不符时统一拒绝截断帧`() {
        for ((type, length) in listOf("png" to 33, "gif" to 10, "jpeg" to 2)) {
            val header = RemoteImageHeader("image/$type", 1, 1)
            for (count in 0..length) {
                val failure = assertFailsWith<IOException> { header.requireImageData(ByteArray(count)) }
                assertEquals("IMAGE_FORMAT_UNSUPPORTED", failure.message)
            }
        }
    }

    @Test fun `预估大图编码长度超过整数范围时在打开图片前拒绝分片`() {
        for (size in listOf(1_700_000_000, Int.MAX_VALUE)) {
            val body = RemoteTransferBody()
            val image = ImageSource(size, byteArrayOf()) { error("不应读取图片") }
            val failure = assertFailsWith<RemoteSessionException> { body.appendImage(image) }
            assertEquals("REMOTE_TRANSFER_TOO_LARGE", failure.code)
            assertEquals(0, body.size)
        }
    }
}
