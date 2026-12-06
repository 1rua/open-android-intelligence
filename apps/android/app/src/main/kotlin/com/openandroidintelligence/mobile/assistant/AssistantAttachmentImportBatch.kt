package com.openandroidintelligence.mobile.assistant

import com.openandroidintelligence.conversation.ports.AttachmentContentSource
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.state.WorkbenchController
import java.util.concurrent.atomic.AtomicInteger

/** 一次选择的读取与暂存共用一份结果。等待中的发送只持有自己捕获的批次。 */
internal class AssistantAttachmentImportBatch(
    private val sessionId: String?,
    private val controller: WorkbenchController,
    private val readCount: Int,
    private val onSettled: (AssistantAttachmentImportBatch) -> Unit,
) {
    private val targetRevision = controller.attachmentTargetRevision
    // 读取先持有一份登记，每个进入控制器准备的附件再各自持有一份。
    private val outstanding = AtomicInteger(1)
    @Volatile var failureNotice: String? = null
        private set

    init {
        controller.beginAttachmentImport(readCount)
    }

    fun matches(sessionId: String?, controller: WorkbenchController): Boolean =
        this.sessionId == sessionId && this.controller === controller && targetRevision == controller.attachmentTargetRevision

    fun fail(notice: String) {
        failureNotice = notice
    }

    fun addAttachment(selection: LocalAttachmentSelection, onPrepared: (String?) -> Unit): Boolean {
        if (targetRevision != controller.attachmentTargetRevision) return false
        outstanding.incrementAndGet()
        val source = AssistantAttachmentImportSource(selection.contentSource) { draftId ->
            try {
                onPrepared(draftId)
            } finally {
                // 协调器在 Workbench 释放准备计数之前回调，失败需在这里同步写入批次。
                release()
            }
        }
        var accepted = false
        try {
            accepted = controller.addAttachment(selection.copy(contentSource = source))
            return accepted
        } finally {
            if (!accepted) release()
        }
    }

    fun finishReading() {
        release()
        controller.finishAttachmentImport(readCount)
    }

    private fun release() {
        if (outstanding.decrementAndGet() == 0) onSettled(this)
    }
}

/** 内容源把这一个附件的草稿 ID 或准备失败带回所属批次。 */
internal class AssistantAttachmentImportSource(
    content: AttachmentContentSource,
    val onPrepared: (String?) -> Unit,
) : AttachmentContentSource by content
