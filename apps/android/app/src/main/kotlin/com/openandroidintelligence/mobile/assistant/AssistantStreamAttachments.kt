package com.openandroidintelligence.mobile.assistant

import android.content.Context
import android.os.*
import android.util.Log
import com.openandroidintelligence.assistant.AssistantScreenImportIpc
import com.openandroidintelligence.ui.resources.R as UiR
import com.openandroidintelligence.conversation.ports.AttachmentContentSource
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.core.model.MAX_ASSISTANT_AUDIO_BYTES
import com.openandroidintelligence.core.model.MAX_ASSISTANT_AUDIO_DURATION_MS
import kotlinx.coroutines.*
import java.io.ByteArrayInputStream
import java.io.IOException
import com.openandroidintelligence.mobile.assistant.AssistantBridgeClientState as Client

internal const val ATTACHMENT_READ_TIMEOUT_MILLIS = 10_000L

/** 只有发起导入的助理会话仍绑定原控制器时才接收附件及发布结果。 */
internal class AssistantStreamAttachments(
    private val context: Context,
    private val jobs: CoroutineScope,
    private val handler: Handler,
    private val client: Client,
    private val controller: WorkbenchController,
    private val isCurrent: () -> Boolean,
    private val publish: (String?) -> Unit,
) {
    fun readScreenAttachment(body: Bundle) {
        val request = AssistantScreenImportIpc.readRequest(body)
        val fd = body.parcelFileDescriptor("content")
        if (request == null || request.sessionId != client.sessionToken) {
            fd?.close()
            return
        }
        val onPrepared = screenImportReply(request)
        if (fd == null) {
            onPrepared(null)
            error("CONTENT_REQUIRED")
        }
        val size = body.getInt("size")
        if (size !in 1..AssistantScreenImportIpc.MAX_CONTENT_BYTES) {
            fd.close()
            onPrepared(null)
            error("CONTENT_TOO_LARGE")
        }
        val filename = body.getString("filename")
        val failureNotice = context.getString(UiR.string.assistant_screen_attachment_read_failed)
        val batch = client.beginAttachmentImport(controller)
        val finish: (String?) -> Unit = { draftId ->
            if (draftId == null) batch.fail(failureNotice)
            onPrepared(draftId)
        }
        enqueueAttachmentRead(fd, size, failureNotice,
            build = { assistantScreenImportSelection(filename, it) },
            consume = { _, selection, bytes ->
                batch.addScreenAttachment(selection, bytes, finish)
                null
            },
            onReadFailed = {
                finish(null)
                batch.matches(client.sessionToken, controller)
            },
        ).invokeOnCompletion { batch.finishReading() }
    }

    private fun screenImportReply(request: AssistantScreenImportIpc.Request): (String?) -> Unit {
        val token = client.token
        return { draftId ->
            handler.post {
                if (client.token != token || client.sessionToken != request.sessionId || !isCurrent()) return@post
                try {
                    client.reply.send(AssistantScreenImportIpc.resultMessage(request, token, draftId))
                } catch (failure: RemoteException) {
                    Log.w("AssistantBridge", "ASSISTANT_SCREEN_REPLY_FAILED:" + failure.javaClass.simpleName)
                }
            }
        }
    }

    /**
     * 原始语音：字节流 + 时长 + 媒体类型直达附件提交通道。
     *
     * 语音是**一次纯附件提交**，不占用文字草稿；被控制器拒绝（正在生成、会话切换等）
     * 时退回草稿，并明确提示，而不是假装已经发送。
     */
    fun readVoiceAttachment(b: Bundle, readFailure: String, draftNotice: String) {
        val fd = b.parcelFileDescriptor("content") ?: error("CONTENT_REQUIRED")
        val size = b.getInt("size")
        val durationMs = b.getLong("durationMs")
        val mediaType = b.getString("mediaType").orEmpty()
        if (size !in 1..MAX_ASSISTANT_AUDIO_BYTES.toInt()) { fd.close(); error("CONTENT_TOO_LARGE") }
        if (durationMs !in 1L..MAX_ASSISTANT_AUDIO_DURATION_MS) { fd.close(); error("DURATION_INVALID") }
        if (!mediaType.startsWith("audio/")) { fd.close(); error("CONTENT_TYPE_INVALID") }
        enqueueAttachmentRead(fd, size, readFailure,
            build = { bytes ->
                LocalAttachmentSelection(
                    filename = "assist-voice.${audioExtension(mediaType)}",
                    mediaType = mediaType,
                    // 每个 openStream 返回新的读流；字节由本次选择持有到草稿结束。上传失败重试
                    // 仍需同一份原始字节，因此不能提前清零，内存副本随草稿释放而回收。
                    contentSource = AttachmentContentSource { ByteArrayInputStream(bytes) },
                    recoverAfterRestart = false,
                )
            },
            consume = { target, selection, _ ->
                if (target.sendVoiceAttachment(selection, target.state.value.activeThreadId)) null
                else {
                    // 没发出去就必须退回草稿，由草稿重新上传；不能假装已经发送。
                    target.addAttachment(selection)
                    draftNotice
                }
            },
        )
    }

    /**
     * 在 IO 线程读取有长度限制的附件，十秒未读完即关闭管道。
     * 作用域检查通过后，[consume] 接管读出的内容，提前拒绝时负责清零。
     */
    private fun enqueueAttachmentRead(
        fd: ParcelFileDescriptor,
        size: Int,
        failureNotice: String,
        build: (ByteArray) -> LocalAttachmentSelection,
        consume: suspend (WorkbenchController, LocalAttachmentSelection, ByteArray) -> String?,
        onReadFailed: () -> Boolean = { true },
    ): Job = jobs.launch(Dispatchers.IO) {
        var bytes: ByteArray? = null
        var handedOff = false
        val watchdog = Runnable { closePipe(fd) }
        handler.postDelayed(watchdog, ATTACHMENT_READ_TIMEOUT_MILLIS)
        try {
            val content = readAssistantAttachmentBytes(fd, size)
            bytes = content
            val selection = build(content)
            withContext(Dispatchers.Main) {
                check(isCurrent() && client.controller === controller) { "ASSISTANT_SCOPE_CHANGED" }
                // 字节已归 selection 所有（内容源/草稿负责消费或回收），这里不再清零。
                handedOff = true
                consume(controller, selection, content)?.let { notice -> publish(notice) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            publishAttachmentReadFailure(failureNotice, onReadFailed, failure)
        } catch (failure: IllegalStateException) {
            publishAttachmentReadFailure(failureNotice, onReadFailed, failure)
        } finally {
            handler.removeCallbacks(watchdog)
            closePipe(fd)
            if (!handedOff) bytes?.fill(0)
        }
    }

    private suspend fun publishAttachmentReadFailure(
        notice: String, onReadFailed: () -> Boolean, failure: Exception,
    ) = withContext(Dispatchers.Main) {
        if (!isCurrent()) return@withContext
        Log.w("AssistantBridge", "ASSISTANT_ATTACHMENT_READ_FAILED:" + failure.javaClass.simpleName)
        if (onReadFailed()) publish(notice)
    }

    private fun closePipe(fd: ParcelFileDescriptor) {
        try {
            fd.close()
        } catch (failure: IOException) {
            Log.w("AssistantBridge", "ASSISTANT_PIPE_CLOSE_FAILED:" + failure.javaClass.simpleName)
        }
    }
}

/** 语音媒体类型到文件扩展名；未知类型保持 m4a（AAC 容器），不编造格式。 */
internal fun audioExtension(mediaType: String): String = when (mediaType.lowercase()) {
    "audio/mp4", "audio/m4a", "audio/x-m4a" -> "m4a"
    "audio/aac" -> "aac"
    "audio/mpeg" -> "mp3"
    "audio/ogg", "audio/opus" -> "ogg"
    "audio/webm" -> "webm"
    "audio/wav", "audio/x-wav" -> "wav"
    else -> "m4a"
}
