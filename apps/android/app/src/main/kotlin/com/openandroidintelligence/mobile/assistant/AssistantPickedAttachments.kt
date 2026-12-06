package com.openandroidintelligence.mobile.assistant

import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.mobile.pickedAttachmentSelection
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 一批选择器结果只进入发起时的助手草稿，按实际准备结果认领缩略图。 */
internal class AssistantPickedAttachments(
    private val context: Context,
    private val jobs: CoroutineScope,
    private val client: AssistantBridgeClientState,
    private val controller: WorkbenchController,
    private val isCurrent: () -> Boolean,
    private val publish: (String?) -> Unit,
) {
    private val sessionId = client.sessionToken
    private val targetRevision = controller.attachmentTargetRevision

    fun enqueue(body: Bundle) {
        val uris = fileAttachmentUris(body.getStringArray("uris"), body.getInt("count", -1))
            ?: error("ATTACHMENT_URIS_INVALID")
        val accepted = uris.take(controller.availableAttachmentSlots)
        // 先登记整批。快速发送和上滑交接都要等选择器解析完成。
        val batch = client.beginAttachmentImport(controller, accepted.size)
        jobs.launch {
            try {
                val notice = if (accepted.isEmpty()) {
                    context.getString(UiR.string.assistant_bridge_attachment_limit_reached, MAX_COMPOSER_ATTACHMENTS)
                } else {
                    val failures = importFiles(batch, accepted)
                    importNotice(failures, accepted.size, uris.size - accepted.size)
                }
                if (notice != null && ownsTarget()) {
                    batch.fail(notice)
                    publish(notice)
                }
            } finally {
                batch.finishReading()
            }
        }
    }

    private suspend fun importFiles(batch: AssistantAttachmentImportBatch, uris: List<String>): Int {
        var failures = 0
        for ((index, raw) in uris.withIndex()) {
            if (!ownsTarget()) break
            val selection = resolveFile(Uri.parse(raw))
            if (selection == null) {
                failures++
                continue
            }
            if (!ownsTarget()) break
            if (controller.availableAttachmentSlots == 0) return failures + (uris.size - index)
            if (!addFile(batch, selection)) failures++
        }
        return failures
    }

    private fun ownsSession(): Boolean = client.sessionToken == sessionId && isCurrent()

    private fun ownsTarget(): Boolean = ownsSession() && controller.attachmentTargetRevision == targetRevision

    private suspend fun resolveFile(uri: Uri): LocalAttachmentSelection? = withContext(Dispatchers.IO) {
        try {
            val selection = pickedAttachmentSelection(context, uri)
            selection.copy(previewBytes = AssistantImageThumbnail.forPickedFile(context.contentResolver, uri, selection))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            Log.w("AssistantBridge", "附件提供方的状态已失效", failure)
            null
        } catch (failure: IOException) {
            Log.w("AssistantBridge", "无法读取所选附件", failure)
            null
        } catch (failure: SecurityException) {
            Log.w("AssistantBridge", "所选附件缺少读取权限", failure)
            null
        } catch (failure: SQLiteException) {
            Log.w("AssistantBridge", "选择器无法读取附件元数据", failure)
            null
        } catch (failure: UnsupportedOperationException) {
            Log.w("AssistantBridge", "选择器未实现附件元数据查询", failure)
            null
        } catch (failure: IllegalArgumentException) {
            Log.w("AssistantBridge", "选择器提供的附件参数无效", failure)
            null
        }
    }

    private fun addFile(batch: AssistantAttachmentImportBatch, selection: LocalAttachmentSelection): Boolean =
        batch.addAttachment(selection) { draftId ->
            if (draftId == null) {
                val notice = context.getString(UiR.string.assistant_attachment_add_to_draft_failed)
                batch.fail(notice)
                Handler(Looper.getMainLooper()).post { if (ownsTarget()) publish(notice) }
            } else {
                selection.previewBytes?.let { publishDraftPreview(draftId, it) }
            }
        }

    private fun publishDraftPreview(draftId: String, preview: ByteArray) {
        // 等控制器提交已准备的草稿，首帧先到时补发同一 ID 的缩略图。
        Handler(Looper.getMainLooper()).post {
            if (!ownsSession()) return@post
            client.cacheComposerPreview(draftId, preview)
            if (controller.state.value.composerAttachments.any { it.id.value == draftId }) publish(null)
        }
    }

    private fun importNotice(failures: Int, accepted: Int, dropped: Int): String? = when {
        failures > 0 && dropped > 0 -> context.getString(UiR.string.assistant_bridge_attachment_read_and_dropped_error, failures, dropped)
        failures > 0 -> context.getString(UiR.string.assistant_bridge_attachment_read_failed, failures)
        dropped > 0 -> context.getString(UiR.string.assistant_bridge_attachment_limit_partial_accepted, accepted)
        else -> null
    }
}
