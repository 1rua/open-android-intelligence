package com.openandroidintelligence.conversation.model

import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

/** 本地提交状态与 Agent 投递状态各自保存，HTTP 接受不代表 Agent 已完成。 */
enum class LocalSubmissionState { PREPARED, QUEUED, ACCEPTED, FAILED, OUTCOME_UNKNOWN }

/** 每次明确提交的持久记录；会话和客户端身份在重试、切换和重启后保持稳定。 */
data class LocalSendAtom(
    val conversationId: ConversationId,
    val clientMessageId: ClientMessageId,
    val parts: List<MessagePart>,
    val timestamp: Long,
    val messageId: String? = null,
    val batchId: String? = null,
    val submissionState: LocalSubmissionState = LocalSubmissionState.PREPARED,
    val status: AgentMessageStatus? = null,
    val statusRevision: Long = -1L,
    val errorCode: AgentMessageErrorCode? = null,
    val submissionErrorCode: String? = null,
    val contentRevision: Long = -1L,
    val tombstoneRevision: Long? = null,
    /** 快照明确删除属于身份事实；分页摘要不能用作单条内容修订。 */
    val snapshotDeleted: Boolean = false,
    /** Keep steering and queued corrections distinguishable after recovery. */
    val delivery: MessageDeliveryMode = MessageDeliveryMode.NORMAL,
    val bodyOrigin: MessageBodyOrigin = MessageBodyOrigin.LEGACY_COMPAT,
    val failure: ConversationFailure? = null,
    /** 当前会话已核验的派发轮次，旧记录可从投递回执恢复。 */
    val generationId: String? = null,
    /** 首次提交前已核验的会话归档尾序，空历史为 -1，旧记录未知为 null。 */
    val sentAfterSequence: Long? = null,
    /** 本次提交已确认未派发。旧记录缺少证据时不得推断可以重发。 */
    val confirmedNotDelivered: Boolean = false,
    /** 原提交的命令身份独立于正文，重试时沿用首次派发的词元和目录版本。 */
    val command: MessagePart.Command? = null,
) {
    val isDeleted: Boolean get() = snapshotDeleted || tombstoneRevision != null
    val lacksAcceptanceAfterFailure: Boolean get() =
        submissionState == LocalSubmissionState.FAILED || submissionState == LocalSubmissionState.OUTCOME_UNKNOWN

    fun accepted(serverId: String, serverBatchId: String? = batchId): LocalSendAtom {
        require(serverId.isNotBlank()) { "MESSAGE_ID_MISSING" }
        check(messageId == null || messageId == serverId) { "MESSAGE_ID_CONFLICT" }
        return copy(messageId = serverId, batchId = serverBatchId,
            submissionState = LocalSubmissionState.ACCEPTED, status = status ?: AgentMessageStatus.QUEUED,
            submissionErrorCode = null, confirmedNotDelivered = false)
    }

    /**
     * 事件驱动的身份确认：同一 clientMessageId 可能先后带来客户端占位 id 与服务端真实 id。
     *
     * 客户端 id 只是受理前的占位身份，服务端一旦给出真实 id 就应当升级；而已经绑定到
     * 另一个服务端身份的原子不再改写 id（否则同一条消息会在时间线里被拆成两行），
     * 但状态与投递事实仍需推进。**这里绝不抛异常**：事件链路上的身份分叉不能让进程崩溃。
     */
    fun identified(serverId: String, serverBatchId: String? = batchId): LocalSendAtom {
        if (serverId.isBlank()) return this
        val adopt = hasProvisionalIdentity() || messageId == serverId
        return copy(
            messageId = if (adopt) serverId else messageId,
            batchId = serverBatchId ?: batchId,
            submissionState = LocalSubmissionState.ACCEPTED,
            status = status ?: AgentMessageStatus.QUEUED,
            submissionErrorCode = null,
            confirmedNotDelivered = false,
        )
    }

    private fun hasProvisionalIdentity(): Boolean = messageId == null || messageId == clientMessageId.value ||
        (delivery == MessageDeliveryMode.STEER && isLegacySyntheticSteerId(messageId, clientMessageId))

    // 旧回执的临时编号仍供投递状态查找，归档仅接管展示身份。
    internal val hasAcpEcho get() = messageId?.startsWith("remote-acp-user:") == true

    fun matchesTimelineIdentity(row: TimelineMessage): Boolean {
        if (!row.isInAtomScope(this) || row.clientMessageId?.let { it != clientMessageId } == true) return false
        if (row.id == messageId) return true
        if (row.clientMessageId != clientMessageId) return false
        if (hasAcpEcho) return !row.localPlaceholder && row.historySequence != null
        return hasProvisionalIdentity() && (!row.localPlaceholder || row.isAcpUserEcho())
    }

    /** 明确关联的 Remote 回声只传递身份。非 Remote 的单条修订仍支持显式编辑。 */
    fun reconcileTimelineBody(row: TimelineMessage, revision: Long? = row.contentRevision): LocalSendAtom {
        if (!matchesTimelineIdentity(row) || snapshotDeleted) return this
        if (row.isDeleted) return identified(row.id, row.batchId ?: batchId).copy(parts = emptyList(), command = null, snapshotDeleted = true)
        if (row.localPlaceholder || blocksTimelineBody(revision)) return this
        val updated = identified(row.id, row.batchId ?: batchId)
        if (keepsTimelineBody(row) || hasCurrentContentRevision(revision)) return updated
        return replaceTimelineBody(row, revision, updated)
    }

    private fun blocksTimelineBody(revision: Long?): Boolean =
        tombstoneRevision != null && (revision == null || revision <= tombstoneRevision)

    private fun keepsTimelineBody(row: TimelineMessage): Boolean = when (row.bodyOrigin) {
        MessageBodyOrigin.UNVERIFIED -> true
        // 已修订删除后的重新出现可以恢复展示，正文取自新验证的行。
        MessageBodyOrigin.REMOTE_VISIBLE -> bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION && tombstoneRevision == null
        else -> false
    }

    private fun hasCurrentContentRevision(revision: Long?): Boolean =
        bodyOrigin != MessageBodyOrigin.UNVERIFIED && contentRevision >= (revision ?: 0L)

    private fun replaceTimelineBody(row: TimelineMessage, revision: Long?, updated: LocalSendAtom): LocalSendAtom {
        val versioned = if (row.contentRevision == null && revision != null) row.copy(contentRevision = revision) else row
        val projected = ContextInjectionFilter.projectMessage(versioned) ?: return updated
        if (revision == null && projected.parts.isEmpty()) return updated
        val unchangedLegacyBody = hasUnchangedLegacyBody(row, projected)
        return updated.copy(
            parts = if (unchangedLegacyBody) parts else projected.parts,
            command = command.takeIf { unchangedLegacyBody },
            bodyOrigin = if (unchangedLegacyBody) bodyOrigin else projected.bodyOrigin,
            contentRevision = revision ?: contentRevision,
            tombstoneRevision = null,
        )
    }

    private fun hasUnchangedLegacyBody(row: TimelineMessage, projected: TimelineMessage): Boolean {
        if (bodyOrigin == MessageBodyOrigin.UNVERIFIED || row.bodyOrigin != MessageBodyOrigin.LEGACY_COMPAT) return false
        if (parts == (row.rawParts ?: row.parts)) return true
        return projected.parts == ContextInjectionFilter.sanitizeParts(parts, ContextInjectionFilter.SenderRole.USER).parts
    }

    companion object {
        fun isLegacySyntheticSteerId(id: String?, clientId: ClientMessageId): Boolean =
            id != null && id == "steer_${clientId.value}"
    }
}

/** 只认明确删除与稳定身份，不将空页或缺正文的受理查询当作删除。 */
fun reconcileSnapshotDeletions(remote: List<TimelineMessage>, atoms: List<LocalSendAtom>): List<LocalSendAtom> =
    atoms.map { atom ->
        val deleted = findMatchingRemoteRow(remote, atom)?.takeIf { it.isDeleted }
        if (deleted == null) atom else atom.identified(deleted.id, deleted.batchId ?: atom.batchId)
            .copy(parts = emptyList(), command = null, snapshotDeleted = true)
    }

private fun TimelineMessage.isInAtomScope(atom: LocalSendAtom): Boolean {
    return !conflictsWithRequest(atom.clientMessageId) &&
        ContextInjectionFilter.classifySender(sender) == ContextInjectionFilter.SenderRole.USER &&
        (conversationId == null || conversationId == atom.conversationId) &&
        (isDeleted || !ContextInjectionFilter.isNonConversationalMessage(sender, isMeta, visibility, messageType))
}

private fun findMatchingRemoteRow(rows: Collection<TimelineMessage>, atom: LocalSendAtom): TimelineMessage? {
    val matched = rows.filter(atom::matchesTimelineIdentity)
    return matched.firstOrNull { it.id == atom.messageId } ?: matched.singleOrNull()
}

private fun localPlaceholderId(rows: Map<String, TimelineMessage>, atom: LocalSendAtom): String {
    val baseId = "local_${atom.clientMessageId.value}"
    if (baseId !in rows) return baseId

    var suffix = 1
    while ("${baseId}_$suffix" in rows) suffix++
    return "${baseId}_$suffix"
}

/** 仅凭明确身份回并发送事实；空快照和无正文的受理查询不能抹掉本地内容。 */
fun mergeLocalSendAtoms(
    remote: List<TimelineMessage>, atoms: List<LocalSendAtom>, completeHistory: Boolean = false,
): List<TimelineMessage> {
    val rows = remote.claimUserEchoes(atoms, completeHistory).associateByTo(linkedMapOf()) { it.id }
    atoms.forEach { rows.mergeSendAtom(it) }
    return rows.values.filterNot { it.isDeleted }.reconcileArchivedTurns(atoms, completeHistory).inTimelineOrder().restoreExecutionBoundaries()
}

private fun MutableMap<String, TimelineMessage>.mergeSendAtom(atom: LocalSendAtom) {
    val matching = findMatchingRemoteRow(values, atom)
    if (atom.isDeleted || matching?.isDeleted == true) {
        matching?.let { remove(it.id) }
        return
    }
    // 失败记录和断线后的查询凭据只用于恢复，不能单独证明 Agent 收到过这条消息。
    if (atom.lacksAcceptanceAfterFailure) return removeUnacceptedPlaceholder(atom)
    val syntheticSteer = atom.isSyntheticSteer()
    val proposedId = matching?.id ?: atom.messageId.takeUnless { syntheticSteer } ?: "local_${atom.clientMessageId.value}"
    val idConflict = matching == null && proposedId in this
    val id = if (idConflict) localPlaceholderId(this, atom) else proposedId
    val isPlaceholder = matching?.localPlaceholder ?: atom.isTimelinePlaceholder(syntheticSteer, idConflict)
    this[id] = atom.toMergedTimelineMessage(id, matching, isPlaceholder)
}

private fun LocalSendAtom.isSyntheticSteer(): Boolean =
    delivery == MessageDeliveryMode.STEER && LocalSendAtom.isLegacySyntheticSteerId(messageId, clientMessageId)

/** 补存原件使用发送日志，不依赖这些消息是否在时间线上可见。 */
fun LocalSendAtom.recoverableMediaMessage(): TimelineMessage? {
    if (isDeleted || bodyOrigin == MessageBodyOrigin.UNVERIFIED || !lacksAcceptanceAfterFailure) return null
    val attachments = parts.filterIsInstance<MessagePart.Attachment>()
    if (attachments.isEmpty()) return null
    return toMergedTimelineMessage(messageId ?: "local_${clientMessageId.value}", null, true).copy(parts = attachments)
}

private fun MutableMap<String, TimelineMessage>.removeUnacceptedPlaceholder(atom: LocalSendAtom) {
    // 旧镜像可能保存了尚未受理的本地占位，按原请求和会话过滤，保留真实回显。
    val placeholder = get("local_${atom.clientMessageId.value}") ?: return
    if (placeholder.clientMessageId == atom.clientMessageId && placeholder.isInAtomScope(atom) &&
        placeholder.bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION) remove(placeholder.id)
}

/** 本地投递终态不能作为取得权威消息编号的证据。 */
private fun LocalSendAtom.isTimelinePlaceholder(syntheticSteer: Boolean, idConflict: Boolean): Boolean =
    messageId == null || messageId == clientMessageId.value || hasAcpEcho || syntheticSteer || idConflict

private fun LocalSendAtom.toMergedTimelineMessage(
    id: String, matching: TimelineMessage?, isPlaceholder: Boolean,
): TimelineMessage {
    val matchingBody = matching?.let(::verifiedTimelineBody)
    return TimelineMessage(
        id = id,
        sender = "user",
        parts = matchingBody?.parts ?: parts,
        bodyOrigin = matchingBody?.bodyOrigin ?: bodyOrigin,
        rawParts = matchingBody?.rawParts,
        timestamp = matching?.timestamp?.takeIf { it > 0L } ?: timestamp,
        state = mergedTimelineState(matching),
        conversationId = conversationId,
        errorCode = errorCode?.wireValue,
        failure = failure ?: matching?.failure,
        batchId = batchId ?: matching?.batchId,
        clientMessageId = clientMessageId,
        localPlaceholder = isPlaceholder,
        generationId = matching?.generationId ?: generationId,
        historySequence = matching?.historySequence,
        localSubmissionFailure = submissionErrorCode.takeIf { submissionState == LocalSubmissionState.FAILED },
        contentRevision = contentRevision.takeIf { it >= 0L } ?: matching?.contentRevision,
        archiveRequestIds = matching?.archiveRequestIds.orEmpty(),
        olderHistoryOnly = matching?.olderHistoryOnly == true,
        sentAfterSequence = matching?.sentAfterSequence ?: sentAfterSequence,
        localOrderSource = matching?.localOrderSource,
        orderSequence = matching?.orderSequence,
    )
}

private fun LocalSendAtom.verifiedTimelineBody(row: TimelineMessage): TimelineMessage? {
    if (row.bodyOrigin == MessageBodyOrigin.UNVERIFIED || bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION) return null
    if (bodyOrigin == MessageBodyOrigin.UNVERIFIED || contentRevision < 0L && row.parts.isNotEmpty()) {
        return ContextInjectionFilter.projectMessage(row)
    }
    return null
}

/** 真实用户行确认消息存在。投递状态优先使用明确的 Agent 回执。 */
private fun LocalSendAtom.mergedTimelineState(matching: TimelineMessage?): String {
    val remote = matching?.takeUnless { it.localPlaceholder }?.state?.takeIf(String::isNotBlank)
    return status?.wireValue ?: remote ?: when (submissionState) {
        LocalSubmissionState.ACCEPTED -> "queued"
        LocalSubmissionState.FAILED -> "FAILED"
        else -> "PENDING"
    }
}
