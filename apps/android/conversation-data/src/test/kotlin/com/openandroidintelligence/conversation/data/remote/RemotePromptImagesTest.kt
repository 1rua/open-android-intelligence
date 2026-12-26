package com.openandroidintelligence.conversation.data.remote

import java.io.IOException
import kotlin.test.assertFailsWith
import org.junit.Assert.assertEquals
import org.junit.Test

class RemotePromptImagesTest {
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
