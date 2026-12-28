package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.DataInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 本次提交独享的图片引用。大图只在发送分片时重读，不同时驻留全部 Base64 和完整请求。 */
internal class RemotePromptImages : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RemotePromptImages>
    private val sources = linkedMapOf<String, ImageSource>()
    private var totalBytes = 0L
    private var encodedBytes = 0L

    fun register(bytes: ByteArray, limits: RemoteImageLimits, open: () -> InputStream): String {
        totalBytes += bytes.size
        encodedBytes += base64Length(bytes.size)
        if (totalBytes > limits.maxMessageImageBytes || encodedBytes >= RemoteCarrierWire.MAX_BYTES) {
            throw unsentPromptError("IMAGE_TOO_LARGE")
        }
        // 小图可直接内联，所有引用在提交前展开，避免把本机标识发给宿主。
        if (bytes.size <= 256 * 1024) return Base64.getEncoder().encodeToString(bytes)
        val token = "@image-${UUID.randomUUID()}"
        sources[token] = ImageSource(bytes.size, MessageDigest.getInstance("SHA-256").digest(bytes), open)
        return token
    }

    fun byteCount(data: String): Long? = sources[data]?.size?.toLong()

    /** 时间线按原始文件摘要关联本机条目，避免再次解码传输中的大图。 */
    fun forEcho(content: List<JsonValue>): List<JsonValue> = if (sources.isEmpty()) content else content.map { block ->
        val image = block.text("data")?.let(sources::get)
        if (image == null) block else obj("type" to "image", "sha256" to image.digestText())
    }

    fun plan(json: String): RemoteTransferBody {
        val body = RemoteTransferBody()
        var start = 0
        for ((token, source) in sources) {
            val field = "\"data\":\"$token\""
            val index = json.indexOf(field, start)
            if (index < 0) throw unsentPromptError("IMAGE_FORMAT_UNSUPPORTED")
            val offset = index + field.length - token.length - 1
            body.append(json.substring(start, offset))
            body.appendImage(source)
            start = offset + token.length
        }
        body.append(json.substring(start))
        return body
    }
}

private fun base64Length(size: Int): Long = (size + 2L) / 3 * 4

internal class ImageSource(val size: Int, private val digest: ByteArray, private val open: () -> InputStream) {
    fun digestText() = "sha256:" + digest.joinToString("") { "%02x".format(it) }

    /** 每段输入为三字节的倍数，只有末段可带补位。重读期间若文件变化，永不提交。 */
    suspend fun writeTo(append: suspend (ByteArray) -> Unit) = withContext(Dispatchers.IO) {
        val hash = MessageDigest.getInstance("SHA-256")
        DataInputStream(open()).use { input ->
            var remaining = size
            val buffer = ByteArray(96 * 1024)
            try {
                while (remaining > 0) {
                    val length = minOf(remaining, buffer.size)
                    input.readFully(buffer, 0, length)
                    hash.update(buffer, 0, length)
                    val data = if (length == buffer.size) buffer else buffer.copyOf(length)
                    append(Base64.getEncoder().encode(data))
                    remaining -= length
                }
                if (input.read() != -1 || !hash.digest().contentEquals(digest)) {
                    throw unsentPromptError("ENCRYPTED_ATTACHMENT_CORRUPTED")
                }
            } finally {
                buffer.fill(0)
            }
        }
    }
}

/** 请求各段共用一个固定分片缓冲区，字节计数与实际写出的 UTF-8 和 Base64 一致。 */
internal class RemoteTransferBody {
    private val textParts = mutableListOf<ByteArray>()
    private val parts = mutableListOf<suspend (suspend (ByteArray) -> Unit) -> Unit>()
    var size = 0
        private set

    fun append(text: String) {
        val bytes = text.toByteArray()
        count(bytes.size.toLong())
        textParts.add(bytes)
        parts.add { write -> write(bytes) }
    }

    fun clear() {
        textParts.forEach { it.fill(0) }
        textParts.clear()
        parts.clear()
    }

    fun appendImage(image: ImageSource) {
        count(base64Length(image.size))
        parts.add(image::writeTo)
    }

    private fun count(length: Long) {
        if (length > RemoteCarrierWire.MAX_BYTES - size) throw unsentPromptError("REMOTE_TRANSFER_TOO_LARGE")
        // 只有确认未超出传输上限后，才可收窄为分片接口使用的整数。
        size += length.toInt()
    }

    suspend fun sendChunks(capacity: Int, send: suspend (Int, ByteArray) -> Unit) {
        val chunk = ByteArray(minOf(size, capacity))
        var used = 0
        var index = 0
        suspend fun append(data: ByteArray) {
            var offset = 0
            while (offset < data.size) {
                val count = minOf(data.size - offset, chunk.size - used)
                data.copyInto(chunk, used, offset, offset + count)
                used += count
                offset += count
                if (used == chunk.size) {
                    send(index++, chunk)
                    used = 0
                }
            }
        }
        try {
            for (part in parts) part(::append)
            if (used > 0) send(index, chunk.copyOf(used))
        } finally {
            chunk.fill(0)
        }
    }
}
