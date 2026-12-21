package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.ui.resources.R as UiR
import com.openandroidintelligence.mobile.NativeConversationNotifications.RoundKey
import com.openandroidintelligence.mobile.NativeConversationNotifications.ReplySnapshot

internal enum class NativeConversationStatus {
    QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED, ENDED, DISCONNECTED;
    val isRunning: Boolean get() = this == QUEUED || this == RUNNING || this == DISCONNECTED
}

internal data class NativeConversationSession(
    val target: ReplyNotificationTarget,
    val generationId: String?,
    val title: String = "",
    val status: NativeConversationStatus,
    val latestReply: String = "",
    val lastOutcome: NativeConversationStatus? = null,
    val updatedAt: Long,
) {
    val isRunning: Boolean get() = status.isRunning
}

/** 读取远端会话快照之前的身份围栏。 */
internal data class NotificationReconciliationRequest(
    val session: NativeConversationSession,
    val revision: Long,
)

/** 在发起时间线远端快照读取前捕获的非消耗性围栏，防止旧在途快照误消费后续主动对账配额。 */
internal data class TimelineReconciliationFence(
    val target: ReplyNotificationTarget,
    val revision: Long,
    val requestEpoch: Long,
    val attemptSequence: Long,
)

internal data class NotificationPresenceReconciliationRequest(
    val profileId: String,
    val accountId: String,
    val revisions: Map<ReplyNotificationTarget, Long>,
)

/** 核对开始时记录的会话与迟到的历史响应，处理期间仍持有通知实例的锁。 */
internal fun NativeConversationNotifications.reconcileSession(before: NativeConversationSession, currentGeneration: Pair<String, String>?, messages: List<TimelineMessage>, activityKnown: Boolean) {
    val target = before.target
    val key = RoundKey(target, before.generationId)
    val observed = replies[key]
    val (userIndex, replyIndex) = anchors(messages, key, observed)
    val first = when {
        userIndex >= 0 -> userIndex + 1
        replyIndex >= 0 -> replyIndex
        else -> messages.indexOfFirst { it.timestamp >= (startedAt[key] ?: Long.MAX_VALUE) }
    }
    val finalReply = latestAssistantNotificationReply(messages, first)
    val applied = applySnapshotBody(key, observed, finalReply, messages, replyIndex)
    val preview = replies[key]?.text ?: before.latestReply
    if (currentGeneration == null) {
        if (activityKnown) reconcileIdle(before, key, preview)
        else if (applied && preview != before.latestReply) update(before.copy(latestReply = preview), terminal = false, force = true)
        return
    }
    reconcileActive(before, key, currentGeneration, messages, userIndex, replyIndex, applied, preview)
}

private fun NativeConversationNotifications.reconcileActive(before: NativeConversationSession, key: RoundKey, currentGeneration: Pair<String, String>,
    messages: List<TimelineMessage>, userIndex: Int, replyIndex: Int, applied: Boolean, preview: String) {
    val target = before.target
    val (rawGeneration, remoteState) = currentGeneration
    val generation = canonicalRound(target, rawGeneration) ?: rawGeneration
    val remoteKey = RoundKey(target, generation)
    val terminal = isTerminalSnapshot(remoteKey, rawGeneration)
    val newerUsers = if (terminal) emptyList() else newerUserMessages(messages, userIndex, replyIndex)
    if (terminal || !before.isRunning && !provenNewTurn(before, key, remoteKey, newerUsers)) {
        if (applied) update(before.copy(latestReply = preview), terminal = false, force = true)
        return
    }
    adoptActivity(before, key, remoteKey, remoteState, messages, newerUsers)
}

private fun NativeConversationNotifications.anchors(messages: List<TimelineMessage>, key: RoundKey, observed: ReplySnapshot?): Pair<Int, Int> {
    val userIndex = userMessages[key]?.let { id ->
        messages.indexOfLast { it.id == id && ContextInjectionFilter.classifySender(it.sender) == ContextInjectionFilter.SenderRole.USER }
    } ?: -1
    val replyIndex = observed?.let { reply ->
        messages.indexOfLast { it.id == reply.messageId && ContextInjectionFilter.classifySender(it.sender) == ContextInjectionFilter.SenderRole.ASSISTANT }
    } ?: -1
    return userIndex to replyIndex
}

private fun NativeConversationNotifications.applySnapshotBody(key: RoundKey, observed: ReplySnapshot?, finalReply: TimelineMessage?, messages: List<TimelineMessage>, replyIndex: Int): Boolean {
    val reply = finalReply ?: return false
    val text = extractNotificationReplyText(reply)
    if (text.isBlank()) return false
    val complete = reply.state.uppercase() in setOf("CONFIRMED", "COMPLETED")
    if (observed != null && !canReplaceBody(reply, text, complete, observed, messages, replyIndex)) return false
    replies[key] = ReplySnapshot(reply.id, text, reply.contentRevision ?: observed?.revision ?: 0L,
        maxOf(reply.timestamp, observed?.occurredAt ?: 0L), completed = complete)
    return true
}

private fun canReplaceBody(finalReply: TimelineMessage, snapshotText: String, snapshotCompleted: Boolean,
    observed: ReplySnapshot, messages: List<TimelineMessage>, replyIndex: Int): Boolean {
    val snapshotRevision = finalReply.contentRevision
    return when {
        finalReply.id != observed.messageId -> replyIndex >= 0 && messages.indexOf(finalReply) >= replyIndex ||
            finalReply.timestamp > observed.occurredAt
        snapshotRevision != null && snapshotRevision != observed.revision -> snapshotRevision > observed.revision
        else -> snapshotCompleted && !observed.completed || snapshotText.length >= observed.text.length
    }
}

private fun NativeConversationNotifications.reconcileIdle(before: NativeConversationSession, key: RoundKey, preview: String) {
    val target = before.target
    // 空闲只能证明任务结束，不能将其视为成功。
    val outcome = terminalRounds[key] ?: before.status.takeUnless { it.isRunning } ?: NativeConversationStatus.ENDED
    if (outcome == NativeConversationStatus.ENDED) recoveredRounds += key
    terminalRounds[key] = outcome
    activeRounds.remove(target)
    // 终态可能先于正文到达，保留短时间的核对窗口。
    reconciliationPending += target
    if (reconciliationDeadlines.putIfAbsent(target, now() + FINAL_RECONCILIATION_WINDOW) == null) {
        reconciliationAttemptCounts[target] = 1
        reconciliationDueAt[target] = now() + 5_000L
    }
    val preferences = preferencesFor(target.profileId, target.accountId)
    durableKeyFor(target, before.generationId)?.let { durable ->
        flushMetadata("${target.profileId}\u0000${target.accountId}")
        // 防止迟到的活动快照复活终态。
        if (!preferences.contains("realtime.terminal.$durable")) {
            check(preferences.edit().putLong("realtime.terminal.$durable", now()).commit())
        }
    }
    val next = before.copy(status = outcome, latestReply = preview, lastOutcome = outcome)
    if (next != before) update(next, terminal = false, force = true)
}

private fun NativeConversationNotifications.isTerminalSnapshot(remoteKey: RoundKey, rawGeneration: String): Boolean {
    val target = remoteKey.target
    val preferences = preferencesFor(target.profileId, target.accountId)
    val remoteDurable = durableKeyFor(target, remoteKey.generationId)
    val rawDurable = durableKeyFor(target, rawGeneration)
    return terminalRounds.containsKey(remoteKey) ||
        terminalRounds.containsKey(RoundKey(target, rawGeneration)) ||
        (remoteDurable != null && preferences.contains("realtime.terminal.$remoteDurable")) ||
        (rawDurable != null && preferences.contains("realtime.terminal.$rawDurable"))
}

private fun newerUserMessages(messages: List<TimelineMessage>, userIndex: Int, replyIndex: Int): List<TimelineMessage> {
    val anchorIndex = if (userIndex >= 0) userIndex else replyIndex
    return if (anchorIndex >= 0) {
        messages.drop(anchorIndex + 1).filter {
            ContextInjectionFilter.classifySender(it.sender) == ContextInjectionFilter.SenderRole.USER
        }
    } else emptyList()
}

/** 终态后只有严格识别出新一轮用户消息，才可再次显示进行中。 */
private fun NativeConversationNotifications.provenNewTurn(before: NativeConversationSession, key: RoundKey, remoteKey: RoundKey, newerUsers: List<TimelineMessage>): Boolean {
    if (remoteKey.generationId == before.generationId) return false
    if (userMessages[remoteKey] != null && (startedAt[remoteKey] ?: 0L) > before.updatedAt) return true
    val user = newerUsers.singleOrNull() ?: return false
    return user.id != userMessages[key] && (user.timestamp == 0L || user.timestamp >= (startedAt[key] ?: 0L))
}

private fun NativeConversationNotifications.adoptActivity(before: NativeConversationSession, key: RoundKey, remoteKey: RoundKey, remoteState: String,
    messages: List<TimelineMessage>, newerUsers: List<TimelineMessage>) {
    val target = before.target
    val generation = requireNotNull(remoteKey.generationId)
    val status = snapshotStatus(remoteState)
    val changed = generation != before.generationId
    if (changed && newerUsers.isEmpty()) adoptAlias(before, remoteKey, generation)
    activeRounds[target] = linkedMapOf(generation to status)
    reconciliationPending.remove(target)
    reconciliationDeadlines.remove(target)
    if (changed && userMessages[remoteKey] == null) bindNewUser(remoteKey, messages, newerUsers.singleOrNull())
    val text = replies[remoteKey]?.text ?: previousPreview(before, key, changed && newerUsers.isNotEmpty())
    if (changed || before.status != status || text != before.latestReply) {
        update(before.copy(generationId = generation, status = status, latestReply = text, lastOutcome = null,
            updatedAt = maxOf(before.updatedAt, now())), terminal = false)
    }
}

private fun snapshotStatus(remoteState: String) = when (remoteState) {
    "queued" -> NativeConversationStatus.QUEUED
    "running" -> NativeConversationStatus.RUNNING
    else -> NativeConversationStatus.DISCONNECTED
}

private fun NativeConversationNotifications.adoptAlias(before: NativeConversationSession, key: RoundKey, generation: String) {
    if (before.isRunning && before.generationId != null && replies[key] == null) aliasRound(before.target, before.generationId, generation)
}

private fun NativeConversationNotifications.previousPreview(before: NativeConversationSession, key: RoundKey, newUser: Boolean) =
    if (newUser) "" else replies[key]?.text ?: before.latestReply

/** 新一轮可能在核对前就写完正文，只有一条新增用户消息时才能明确归属。 */
private fun NativeConversationNotifications.bindNewUser(remoteKey: RoundKey, messages: List<TimelineMessage>, user: TimelineMessage?) {
    if (user == null) return
    userMessages[remoteKey] = user.id
    user.timestamp.takeIf { it > 0L }?.let { startedAt.putIfAbsent(remoteKey, it) }
    val userIndexInTimeline = messages.indexOf(user)
    val body = latestAssistantNotificationReply(
        messages = messages,
        startIndex = if (userIndexInTimeline >= 0) userIndexInTimeline + 1 else -1,
    )
    val text = body?.let(::extractNotificationReplyText)
    if (body != null && !text.isNullOrBlank()) {
        replies[remoteKey] = ReplySnapshot(body.id, text, body.contentRevision ?: 0L, body.timestamp,
            completed = body.state.uppercase() in setOf("CONFIRMED", "COMPLETED"))
    }
}

private fun NativeConversationNotifications.latestAssistantNotificationReply(
    messages: List<TimelineMessage>,
    startIndex: Int,
): TimelineMessage? = if (startIndex < 0) null else {
    messages.drop(startIndex)
        .takeWhile { ContextInjectionFilter.classifySender(it.sender) != ContextInjectionFilter.SenderRole.USER }
        .lastOrNull {
            ContextInjectionFilter.classifySender(it.sender) == ContextInjectionFilter.SenderRole.ASSISTANT &&
                it.state.uppercase() in setOf("CONFIRMED", "COMPLETED", "STREAMING") &&
                extractNotificationReplyText(it).isNotBlank()
        }
}

internal fun NativeConversationNotifications.extractNotificationReplyText(message: TimelineMessage): String {
    val projected = ContextInjectionFilter.projectMessage(message)?.takeUnless { it.isDeleted } ?: return ""
    val rawJoined = projected.parts.filterIsInstance<MessagePart.Text>().joinToString("\n") { it.value }
    val hasAttachments = projected.parts.any { it is MessagePart.Attachment }
    val cleanPreview = ContextInjectionFilter.filterNotificationPreview(
        sender = projected.sender,
        isMeta = projected.isMeta,
        visibility = projected.visibility,
        messageType = projected.messageType,
        rawText = rawJoined,
        hasAttachments = hasAttachments,
    ) ?: return ""
    return cleanPreview.ifBlank {
        if (hasAttachments) context.getString(UiR.string.notif_reply_attachment_placeholder) else ""
    }
}
