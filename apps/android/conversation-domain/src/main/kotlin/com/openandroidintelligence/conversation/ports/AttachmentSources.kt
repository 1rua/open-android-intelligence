package com.openandroidintelligence.conversation.ports

import com.openandroidintelligence.conversation.model.*
import java.io.InputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicReference

fun interface AttachmentContentSource {
    /** 每次返回新的流，调用者负责关闭。 */
    fun openStream(): InputStream

    /** 允许编码器直接向输出流写入，避免分配完整的字节数组。 */
    fun writeTo(output: OutputStream) {
        openStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                if (read == 0) {
                    val single = input.read()
                    if (single == -1) break
                    output.write(single)
                } else {
                    output.write(buffer, 0, read)
                }
            }
        }
    }

    companion object {
        fun fromWriter(writer: (OutputStream) -> Unit): AttachmentContentSource = object : AttachmentContentSource {
            override fun openStream(): InputStream {
                val input = PipedInputStream(64 * 1024)
                val output = PipedOutputStream(input)
                val failure = AtomicReference<Throwable?>(null)
                val producer = Thread({
                    try {
                        runCatching { writer(output) }.onFailure(failure::set)
                    } finally {
                        // 读端被文件尾唤醒前先记录生产者错误。
                        runCatching { output.close() }
                    }
                }, "attachment-source-writer").apply {
                    isDaemon = true
                    start()
                }
                return object : FilterInputStream(input) {
                    override fun read(): Int = try {
                        super.read().also { if (it == -1) rethrowProducerFailure(failure.get()) }
                    } catch (cause: IOException) {
                        throwProducerFailureOr(failure.get(), cause)
                    }

                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = try {
                        super.read(buffer, offset, length).also { if (it == -1) rethrowProducerFailure(failure.get()) }
                    } catch (cause: IOException) {
                        throwProducerFailureOr(failure.get(), cause)
                    }

                    override fun close() {
                        super.close()
                        producer.interrupt()
                        try {
                            producer.join(1_000L)
                        } catch (cause: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw IOException("ATTACHMENT_SOURCE_CANCELLED", cause)
                        }
                    }
                }
            }
        }

        private fun rethrowProducerFailure(failure: Throwable?) {
            if (failure != null) throw IOException("ATTACHMENT_READ_FAILED", failure)
        }

        private fun throwProducerFailureOr(failure: Throwable?, fallback: IOException): Nothing =
            throw IOException("ATTACHMENT_READ_FAILED", failure ?: fallback)
    }
}

data class LocalAttachmentSelection(
    val filename: String,
    val mediaType: String,
    val contentSource: AttachmentContentSource,
    /** Bounded, optional display preview; never the upload payload. */
    val previewBytes: ByteArray? = null,
    val recoverAfterRestart: Boolean = true,
)

data class StagedAttachmentContent(val id: String, val sizeBytes: Long, val sha256Hex: String)

interface LocalAttachmentStagingStore {
    fun stage(
        selection: LocalAttachmentSelection,
        onBytesStaged: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): StagedAttachmentContent

    fun openStream(stagedId: String): InputStream
    fun delete(stagedId: String)
    fun cleanupExpired(nowMillis: Long, maxAgeMillis: Long)
    fun cleanup()
}

data class AttachmentDraftState(
    val draftId: AttachmentDraftId,
    val state: AttachmentState,
    val progress: Float = 0f,
    val transferredBytes: Long = 0,
    val totalBytes: Long? = null,
    val errorMessage: String? = null,
)
