package com.openandroidintelligence.mobile.assistant

import android.content.Context
import android.os.Bundle
import com.openandroidintelligence.conversation.assistant.AssistantSendReceiptDto
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.mobile.RemoteRuntime
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

internal const val MAX_DRAFT_CHARS = 50_000

/** 助手的发送回执只在真正冻结了本次草稿后才确认接纳。 */
internal class AssistantDraftSend(
    private val context: Context,
    private val jobs: CoroutineScope,
    private val client: AssistantBridgeClientState,
    private val access: () -> RemoteRuntime.AssistantAccess,
    private val controllerFor: (RemoteRuntime.AssistantAccess) -> WorkbenchController?,
    private val publish: (String?) -> Unit,
) {
    fun enqueue(body: Bundle, timeoutMillis: Long) {
        val requestId = body.getString("sendRequestId")?.takeIf(String::isNotBlank)
        if (hasPendingOrRepeats(requestId)) {
            publish(null)
            return
        }
        val current = access()
        val controller = controllerFor(current)
        val original = body.getString("text")
        val error = validate(current.connected, controller, original)
        if (controller == null || error != null) {
            publishResult(requestId, null, error)
            return
        }
        // 失败可先于发送命令到达，草稿就绪时仍须读取这次发送捕获的结果。
        val target = PendingAssistantAttachmentSend.capture(client, controller, original ?: controller.state.value.draft)
        original?.let(controller::editDraft)
        if (controller.isAssistantHandoffReady()) finish(controller, target, requestId, ready = true)
        else awaitPreparation(controller, target, requestId, timeoutMillis)
    }

    private fun hasPendingOrRepeats(requestId: String?): Boolean = client.pendingAttachmentSend?.isActive == true ||
        (requestId != null && client.sendReceipt?.requestId == requestId)

    private fun validate(connected: Boolean, controller: WorkbenchController?, original: String?): String? = when {
        controller == null -> AssistantHandoffReasons.workbenchNotReady(context)
        !connected -> AssistantHandoffReasons.notConnected(context)
        original != null && original.length > MAX_DRAFT_CHARS ->
            context.getString(UiR.string.assistant_draft_exceed_limit, MAX_DRAFT_CHARS)
        else -> null
    }

    private fun awaitPreparation(
        controller: WorkbenchController,
        target: PendingAssistantAttachmentSend,
        requestId: String?,
        timeoutMillis: Long,
    ) {
        client.pendingAttachmentSend = jobs.launch(start = CoroutineStart.LAZY) {
            val ready = controller.awaitAssistantAttachmentPreparation(timeoutMillis)
            finish(controller, target, requestId, ready)
        }.also { it.start() }
    }

    private fun finish(
        controller: WorkbenchController, target: PendingAssistantAttachmentSend, requestId: String?, ready: Boolean,
    ) {
        val current = access()
        if (controllerFor(current) !== controller || target.sessionId != client.sessionToken) return
        val error = when {
            !current.connected -> AssistantHandoffReasons.notConnected(context)
            target.selectionChanged(client, controller) -> context.getString(UiR.string.assistant_attachment_add_to_draft_failed)
            // 只有同一发送意图明确拒绝时才消费失败，下一次显式发送可重试。
            else -> client.consumeAttachmentImportFailure(controller, target.attachmentImport) ?: preparationNotice(ready)
        }
        if (error != null) publishResult(requestId, null, error) else submit(controller, requestId)
    }

    private fun preparationNotice(ready: Boolean): String? =
        if (ready) null else context.getString(UiR.string.conv_composer_attachment_preparing)

    private fun submit(controller: WorkbenchController, requestId: String?) {
        val clientMessageId = controller.enqueueDraft()
        val error = controller.state.value.notice.takeIf { clientMessageId == null }
        publishResult(requestId, clientMessageId, error)
    }

    private fun publishResult(requestId: String?, clientMessageId: String?, error: String?) {
        client.sendReceipt = requestId?.let { AssistantSendReceiptDto(it, clientMessageId) }
        client.sendNotice = error
        publish(error)
    }
}

/** 延后发送期间只接纳点击时同一会话、同一批选择和同一份草稿。 */
private data class PendingAssistantAttachmentSend(
    val sessionId: String?,
    val attachmentImport: AssistantAttachmentImportResult?,
    private val attachmentRevision: Long,
    private val attachmentIntentRevision: Long,
    private val draft: String,
) {
    fun selectionChanged(client: AssistantBridgeClientState, controller: WorkbenchController): Boolean =
        attachmentRevision != controller.attachmentTargetRevision || attachmentIntentRevision != client.attachmentIntentRevision ||
            draft != controller.state.value.draft

    companion object {
        fun capture(client: AssistantBridgeClientState, controller: WorkbenchController, draft: String) =
            PendingAssistantAttachmentSend(
                client.sessionToken, client.captureAttachmentImportResult(controller), controller.attachmentTargetRevision,
                client.attachmentIntentRevision, draft,
            )
    }
}
