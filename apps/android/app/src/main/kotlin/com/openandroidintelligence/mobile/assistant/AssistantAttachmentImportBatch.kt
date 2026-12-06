package com.openandroidintelligence.mobile.assistant

import com.openandroidintelligence.conversation.ports.AttachmentContentSource
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.state.WorkbenchController

/** 会话和控制器相同，也只能用当前草稿目标的附件结果。 */
internal data class AssistantAttachmentImportTarget(
    val sessionId: String?,
    val controller: WorkbenchController,
    val revision: Long = controller.attachmentTargetRevision,
) {
    fun matches(sessionId: String?, controller: WorkbenchController): Boolean =
        this.sessionId == sessionId && this.controller === controller && revision == controller.attachmentTargetRevision
}

/** 每次明确选择变更创建一份结果，客户端在同一把锁下记录和消费失败。 */
internal class AssistantAttachmentImportResult(val target: AssistantAttachmentImportTarget) {
    var failureNotice: String? = null
}

/** 一次导入从读取到暂存始终属于同一草稿目标。 */
internal class AssistantAttachmentImportBatch(
    private val target: AssistantAttachmentImportTarget,
    private val readCount: Int,
    private val reportFailure: (AssistantAttachmentImportTarget, String) -> Unit,
) {
    private val controller get() = target.controller

    init {
        controller.beginAttachmentImport(readCount)
    }

    fun matches(sessionId: String?, controller: WorkbenchController): Boolean = target.matches(sessionId, controller)

    fun fail(notice: String) = reportFailure(target, notice)

    fun addAttachment(selection: LocalAttachmentSelection, onPrepared: (String?) -> Unit): Boolean {
        if (target.revision != controller.attachmentTargetRevision) return false
        // 协调器在 Workbench 释放准备计数之前回调，失败在此同步记录。
        val source = AssistantAttachmentImportSource(selection.contentSource, onPrepared)
        return controller.addAttachment(selection.copy(contentSource = source))
    }

    fun finishReading() = controller.finishAttachmentImport(readCount)
}

/** 内容源把这一个附件的草稿 ID 或准备失败带回所属批次。 */
internal class AssistantAttachmentImportSource(
    content: AttachmentContentSource,
    val onPrepared: (String?) -> Unit,
) : AttachmentContentSource by content
