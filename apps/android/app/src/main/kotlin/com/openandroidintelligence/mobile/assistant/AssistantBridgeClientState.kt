package com.openandroidintelligence.mobile.assistant

import android.os.Messenger
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.assistant.AssistantSendReceiptDto
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.mobile.RemoteRuntime
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.Job

/** 一个客户端的会话与发布状态。附件批次也会由准备协程结算，其余状态归主线程。 */
internal class AssistantBridgeClientState(
    val reply: Messenger,
    var token: String,
    val scope: AssistantClientScope,
    var account: RemoteActiveAccount?,
    var identity: RemoteRuntime.AssistantWorkspaceIdentity? = null,
    var sendReceipt: AssistantSendReceiptDto? = null,
    var sendNotice: String? = null,
    var handoffJob: Job? = null,
    var sessionToken: String? = null,
    var controller: WorkbenchController? = null,
    var observer: Job? = null,
    /** 界面是否已声明正在展示当前会话（用于抑制原生气泡）。 */
    var visible: Boolean = false,
    /** 单调递增的状态帧序号；接收方据此丢弃乱序帧。 */
    var revision: Long = 0L,
    /** 当前活跃正文延续到终态，避免助理吐字被预算截断。 */
    var protectedReplyId: String? = null,
    var protectedThreadId: String? = null,
    /** 上述结果所属的请求代次；与客户端这一次上滑带来的 `handoffId` 对应。 */
    var handoffId: String? = null,
) {
    /** 最近一次交接尝试的结果；没有请求时不随帧发送。 */
    var handoff: AssistantHandoffResult? = null

    /** 选择批次、失败回执和等待中的发送都由这一助手会话持有。 */
    var attachmentIntentRevision = 0L
    var pendingAttachmentSend: Job? = null
    // 准备协程可以同时结算，发送捕获时仍要看到顺序稳定的一组批次。
    private val attachmentImports = CopyOnWriteArraySet<AssistantAttachmentImportBatch>()

    fun beginAttachmentImport(controller: WorkbenchController, count: Int = 1): AssistantAttachmentImportBatch {
        attachmentIntentRevision++
        return AssistantAttachmentImportBatch(sessionToken, controller, count) { attachmentImports.remove(it) }
            .also { attachmentImports.add(it) }
    }

    fun pendingAttachmentImports(controller: WorkbenchController): List<AssistantAttachmentImportBatch> =
        attachmentImports.filter { it.matches(sessionToken, controller) }

    fun clearAttachmentImports() = attachmentImports.clear()

    private val composerPreviews = linkedMapOf<String, ByteArray>()

    fun cacheComposerPreview(id: String, bytes: ByteArray) {
        removeComposerPreview(id)
        composerPreviews[id] = bytes.copyOf()
        if (composerPreviews.size > MAX_COMPOSER_ATTACHMENTS) {
            removeComposerPreview(composerPreviews.keys.first())
        }
    }

    fun composerPreview(id: String): ByteArray? = composerPreviews[id]

    fun removeComposerPreview(id: String) {
        composerPreviews.remove(id)?.fill(0)
    }

    fun clearComposerPreviews() {
        composerPreviews.values.forEach { it.fill(0) }
        composerPreviews.clear()
    }

    private val loggedEarlyRejections = linkedSetOf<String>()

    fun shouldLogEarlyRejection(handoffId: String): Boolean {
        val session = sessionToken ?: return false
        if (!AssistantHandoffKey(session, handoffId).isValid()) return false
        if (!loggedEarlyRejections.add(handoffId)) return false
        // 在同一会话内只记近期各次早拒；请求代次只用于内存去重。
        if (loggedEarlyRejections.size > MAX_LOGGED_EARLY_REJECTIONS) {
            loggedEarlyRejections.remove(loggedEarlyRejections.first())
        }
        return true
    }

    fun resetHandoff() {
        handoff = null
        handoffId = null
        loggedEarlyRejections.clear()
    }

    private companion object {
        const val MAX_LOGGED_EARLY_REJECTIONS = 64
    }
}
