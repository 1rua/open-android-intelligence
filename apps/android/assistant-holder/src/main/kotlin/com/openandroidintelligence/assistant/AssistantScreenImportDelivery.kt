package com.openandroidintelligence.assistant

import android.graphics.Bitmap
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.util.Log
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException

/** 在工作线程编码，返回主线程核对会话后才发送管道。 */
internal fun encodeAndDeliverAssistantScreen(
    bitmap: Bitmap,
    handler: Handler,
    canDeliver: () -> Boolean,
    deliver: (ParcelFileDescriptor, Int) -> Boolean,
    onAdvisory: (Int) -> Unit,
    onComplete: (Boolean) -> Unit,
) {
    encodeAssistantScreen(bitmap) { bytes ->
        val posted = handler.post {
            val delivered = canDeliver() && deliverScreenBytes(bytes, handler, deliver, onAdvisory)
            if (!delivered) bytes?.fill(0)
            onComplete(delivered)
        }
        if (!posted) {
            bytes?.fill(0)
            onComplete(false)
        }
    }
}

private fun deliverScreenBytes(
    bytes: ByteArray?,
    handler: Handler,
    deliver: (ParcelFileDescriptor, Int) -> Boolean,
    onAdvisory: (Int) -> Unit,
): Boolean {
    if (bytes == null) {
        onAdvisory(UiR.string.assistant_screen_attachment_encode_failed)
        return false
    }
    if (bytes.size > AssistantScreenImportIpc.MAX_CONTENT_BYTES) {
        onAdvisory(UiR.string.assistant_screen_selection_image_too_large)
        return false
    }
    val pipe = try {
        ParcelFileDescriptor.createPipe()
    } catch (failure: IOException) {
        Log.w("AssistantBridge", "无法创建截图导入管道", failure)
        onAdvisory(UiR.string.assistant_screen_attachment_read_failed)
        return false
    }
    if (!deliver(pipe[0], bytes.size)) {
        pipe.forEach { runCatching { it.close() } }
        return false
    }
    writeScreenPipe(pipe, bytes, handler)
    return true
}

private fun writeScreenPipe(pipe: Array<ParcelFileDescriptor>, bytes: ByteArray, handler: Handler) {
    val timeout = Runnable { runCatching { pipe[1].close() } }
    handler.postDelayed(timeout, SCREEN_DELIVERY_TIMEOUT_MILLIS)
    Thread({
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) }
        } catch (failure: IOException) {
            Log.d("AssistantBridge", "截图导入管道已关闭", failure)
        } finally {
            handler.removeCallbacks(timeout)
            bytes.fill(0)
            runCatching { pipe[0].close() }
        }
    }, "assistant-screen-delivery").start()
}

private const val SCREEN_DELIVERY_TIMEOUT_MILLIS = 10_000L
