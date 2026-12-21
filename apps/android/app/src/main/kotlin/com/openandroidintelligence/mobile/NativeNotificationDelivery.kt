package com.openandroidintelligence.mobile

import android.content.SharedPreferences
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.ports.TimelineMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.openandroidintelligence.mobile.NativeConversationNotifications.RoundKey
import com.openandroidintelligence.mobile.NativeConversationNotifications.ReplySnapshot
import com.openandroidintelligence.mobile.NativeConversationNotifications.MetadataBatch

internal fun NativeConversationNotifications.receive(input: NativeNotificationInput, preferences: SharedPreferences,
    observerKey: String, observer: ReplyCompletionObserver) {
    NotificationDelivery(this, input, preferences, observerKey).deliver(observer)
}

/** 单帧只在当前账号的通知锁内处理。接收前固定轮次、正文和状态，防止同一事件回调重入改变判定。 */
private class NotificationDelivery(
    private val owner: NativeConversationNotifications,
    private val input: NativeNotificationInput,
    private val preferences: SharedPreferences,
    private val observerKey: String,
) {
    private val target = input.target
    private val occurredAt = input.occurredAt
    private val generation = input.generationId
    private val decoded = input.event
    private val previous = owner.sessions.value.firstOrNull { it.target == target }
    private val statusEvent = decoded as? VerifiedConversationEvent.MessageStatus
    private val legacyStatusRound = statusEvent?.let { "legacy:" + legacyStatusDigest(target.identityKey(), it) }
    private val message = (decoded as? VerifiedConversationEvent.TimelineUpsert)?.message
    private val round = with(owner) {
        when {
            statusEvent != null -> resolveRoundForStatus(target, statusEvent, generation, legacyStatusRound!!)
            input.kind == NativeNotificationKind.GENERATION_CANCELLED -> resolveRoundForCancelled(target, generation, previous)
            message != null -> resolveRoundForMessage(target, input.kind, generation, previous, message.id)
            else -> canonicalRound(target, generation) ?: previous?.generationId
        }
    }
    private val durableKey = durableKeyFor(target, round)
    private val roundKey = RoundKey(target, round)
    private val knownRound = owner.startedAt.containsKey(roundKey)
    private val terminal = owner.terminalRounds[roundKey]
    private val alreadyFinished = isFinished()
    // 不同端点可以使用完全相同的原生事件 ID，去重也必须包含端点归属。
    private val seenKey = input.eventId.takeIf { it.isNotBlank() }?.let {
        "realtime.event." + replyDigest(if (input.endpointId == null) it else "${target.identityKey()}\u0000$it")
    }
    // 旧帧保持纯会话身份，新帧将端点一并纳入修订围栏。
    private val revisionIdentity = when (decoded) {
        is VerifiedConversationEvent.TimelineUpsert -> "body\u0000${target.identityKey()}\u0000${decoded.message.id}"
        is VerifiedConversationEvent.MessageStatus -> "status\u0000${target.identityKey()}\u0000${decoded.clientMessageId.value.ifBlank { decoded.messageId }}"
        else -> null
    }
    private val revisionKey = revisionIdentity?.let { "realtime.revision." + replyDigest(it) }
    private val revision = when (decoded) {
        is VerifiedConversationEvent.TimelineUpsert -> decoded.revision
        is VerifiedConversationEvent.MessageStatus -> decoded.revision
        else -> null
    }
    private val previousReply = owner.replies[roundKey]

    private fun isFinished(): Boolean {
        val legacyOldKeys = if (statusEvent != null && generation == null) {
            legacyCompatibleStatusDigests(target.identityKey(), statusEvent).drop(1)
        } else emptyList()
        val upgradedLegacyFinished = legacyOldKeys.any {
            preferences.contains("done.$it") || preferences.contains("realtime.terminal.$it")
        }
        val alreadyFinished = upgradedLegacyFinished || (durableKey != null &&
            (preferences.contains("done.$durableKey") || preferences.contains("realtime.terminal.$durableKey")))
        if (upgradedLegacyFinished && durableKey != null && !preferences.contains("realtime.terminal.$durableKey")) {
            preferences.edit().putLong("realtime.terminal.$durableKey", occurredAt).commitOrLog("NativeConversationNotifications")
        }
        return alreadyFinished
    }

    fun deliver(observer: ReplyCompletionObserver) = with(owner) {
        if (isStaleRevision() || staleUnknownRound()) return@with
        val deferred = if (shouldApply()) applyEvent() else null
        if (input.kind != NativeNotificationKind.REPLY_DELTA) flushMetadata(observerKey)
        notifyCompletion(observer, resolvedInput(), deferred)
    }

    private fun resolvedInput() = when {
        round != null && round.startsWith("legacy:") && generation != null -> input.copy(resolvedGenerationId = null, forceLegacy = true)
        round != null && !round.startsWith("legacy:") && round != generation -> input.copy(resolvedGenerationId = round)
        else -> input
    }

    // 正文是累计快照，允许相同修订补写终稿。状态必须严格前进。
    private fun isStaleRevision(): Boolean {
        val key = revisionKey ?: return false
        val incoming = revision ?: return false
        val prior = owner.metadata[observerKey]?.changes?.get(key) ?: preferences.getLong(key, -1L)
        return if (statusEvent != null) prior >= incoming else prior > incoming
    }

    private fun staleUnknownRound(): Boolean {
        if (previous == null || occurredAt >= previous.updatedAt || round == previous.generationId || knownRound) return false
        return previous.isRunning || alreadyFinished || terminal != null ||
            statusEvent?.status !in setOf(AgentMessageStatus.QUEUED, AgentMessageStatus.DELIVERED)
    }

    private fun alreadySeen() = seenKey != null &&
        (owner.metadata[observerKey]?.changes?.containsKey(seenKey) == true || preferences.contains(seenKey))

    private fun shouldApply(): Boolean {
        if (alreadySeen()) return false
        val refinesRecoveredOutcome = knownRound && terminal == NativeConversationStatus.ENDED &&
            input.kind in setOf(NativeNotificationKind.MESSAGE_STATUS, NativeNotificationKind.GENERATION_CANCELLED)
        if (alreadyFinished && !(knownRound && message != null) && !refinesRecoveredOutcome) return false
        return message == null || (!staleDelta() && !olderPreview(message))
    }

    private fun staleDelta(): Boolean {
        if (input.kind != NativeNotificationKind.REPLY_DELTA) return false
        if (terminal != null || alreadyFinished || previousReply?.completed == true) return true
        if (previous == null || previous.isRunning) return false
        return round == null || round == previous.generationId || owner.roundAliases.containsKey(roundKey) || occurredAt < previous.updatedAt
    }

    // 终态可能比最后一帧正文先到，正文只与已有正文比较时间。
    private fun olderPreview(message: TimelineMessage): Boolean {
        val preview = previousReply ?: return false
        if (occurredAt >= preview.occurredAt) return false
        if (message.id != preview.messageId) return true
        if (revision != null && revision > preview.revision) return false
        return input.kind != NativeNotificationKind.REPLY_COMPLETED || preview.completed
    }

    private fun NativeConversationNotifications.recordProgress() {
        if (statusEvent != null || input.kind == NativeNotificationKind.GENERATION_CANCELLED || message != null) {
            lastObservedAt[target] = now()
            forcedReconciliation.remove(target)
            reconciliationDueAt.remove(target)
            reconciliationAttemptCounts.remove(target)
        }
        if (seenKey == null && revisionKey == null) return
        val batch = metadata.getOrPut(observerKey) { MetadataBatch(preferences) }
        if (seenKey != null) batch.changes[seenKey] = occurredAt
        if (revisionKey != null && revision != null) {
            batch.changes[revisionKey] = revision
            batch.changes[revisionKey.replace("realtime.revision.", "realtime.revisionTime.")] = occurredAt
        }
        if (batch.flushJob == null) batch.flushJob = scope.launch {
            delay(metadataFlushMillis)
            synchronized(owner) { flushMetadata(observerKey) }
        }
    }

    private fun NativeConversationNotifications.applyEvent(): NativeConversationSession? {
        recordProgress()
        if (generation != null) activeRounds[target]?.keys?.removeAll { it.startsWith("legacy:") && replies[RoundKey(target, it)] == null }
        var next = previous ?: NativeConversationSession(target, round, sessionTitle(target), NativeConversationStatus.RUNNING, updatedAt = occurredAt)
        startedAt.putIfAbsent(roundKey, occurredAt)
        sanitizedTitleFor(target)?.let { next = next.copy(title = it) }
        when (input.kind) {
            NativeNotificationKind.REPLY_DELTA, NativeNotificationKind.REPLY_COMPLETED -> applyPreview(next)
            NativeNotificationKind.MESSAGE_STATUS -> return applyStatus(next, statusEvent ?: return null)
            NativeNotificationKind.GENERATION_CANCELLED -> finish(terminalSession(next, NativeConversationStatus.CANCELLED), durableKey)
            else -> Unit
        }
        return null
    }

    private fun NativeConversationNotifications.applyPreview(current: NativeConversationSession) {
        if (message == null || round == null && previous?.generationId?.startsWith("legacy:") == false) return
        val text = extractNotificationReplyText(message)
        val completed = input.kind == NativeNotificationKind.REPLY_COMPLETED
        if (text.isBlank() || repeatedFinal(message, text, completed)) return
        replies[roundKey] = ReplySnapshot(message.id, text, revision ?: 0L, occurredAt, completed)
        if (superseded()) return
        publishPreview(current, text, completed)
    }

    private fun NativeConversationNotifications.publishPreview(current: NativeConversationSession, text: String, completed: Boolean) {
        if (terminal == null && round != null) activeRounds.getOrPut(target) { linkedMapOf() }[round] = NativeConversationStatus.RUNNING
        var next = current.copy(generationId = round, status = terminal ?: NativeConversationStatus.RUNNING, latestReply = text,
            lastOutcome = terminal, updatedAt = maxOf(current.updatedAt, occurredAt))
        if (terminal != null) next = withRemainingRounds(next, next.updatedAt)
        update(next, terminal = false, force = terminal != null || completed)
    }

    // 不同事件标识可能指向同一终稿，不再次弹出已被用户处理的通知。
    private fun repeatedFinal(message: TimelineMessage, text: String, completed: Boolean): Boolean =
        terminal != null && completed && previousReply?.completed == true && previousReply.messageId == message.id &&
            previousReply.revision == (revision ?: 0L) && previousReply.text == text

    private fun superseded() = terminal != null && previous != null && round != previous.generationId &&
        (owner.startedAt[roundKey] ?: occurredAt) < previous.updatedAt && previous.latestReply.isNotBlank()

    private fun NativeConversationNotifications.applyStatus(next: NativeConversationSession, status: VerifiedConversationEvent.MessageStatus): NativeConversationSession? {
        userMessages[roundKey] = status.messageId
        if (status.clientMessageId.value.isNotBlank()) clientMessages[roundKey] = status.clientMessageId.value
        // 缺少轮次的旧正文可由首条用户消息状态给出归属。
        if (generation == null && replies[roundKey] == null && previous?.generationId == null) {
            replies[RoundKey(target, null)]?.let { replies[roundKey] = it }
        }
        when (status.status) {
            AgentMessageStatus.QUEUED, AgentMessageStatus.DELIVERED -> applyRunning(next, status.status)
            AgentMessageStatus.FAILED -> finish(terminalSession(next, NativeConversationStatus.FAILED), durableKey)
            AgentMessageStatus.COMPLETED -> {
                // 先落盘，若观察器当场触发完成提醒则只发布一次。
                val completed = terminalSession(next, NativeConversationStatus.COMPLETED).copy(lastOutcome = NativeConversationStatus.COMPLETED)
                if (persistTerminal(completed, durableKey, alert = false)) return completed
            }
        }
        return null
    }

    private fun terminalSession(next: NativeConversationSession, status: NativeConversationStatus) = next.copy(
        generationId = round, status = status, latestReply = owner.replies[roundKey]?.text.orEmpty(), updatedAt = maxOf(next.updatedAt, occurredAt),
    )

    private fun staleReopen(next: NativeConversationSession): Boolean {
        if (terminal != null || alreadyFinished) return true
        if (previous == null) return false
        if (!next.isRunning && (round == null || previous.generationId == round)) return true
        return !previous.isRunning && (round == previous.generationId || knownRound && occurredAt < previous.updatedAt)
    }

    private fun NativeConversationNotifications.applyRunning(next: NativeConversationSession, status: AgentMessageStatus) {
        if (staleReopen(next)) return
        val startsNewLegacy = generation == null && previous?.generationId != legacyStatusRound
        val rounds = activeRounds.getOrPut(target) { linkedMapOf() }
        if (startsNewLegacy) rounds.keys.removeAll { it.startsWith("legacy:") && it != round }
        rounds[round!!] = if (status == AgentMessageStatus.QUEUED) NativeConversationStatus.QUEUED else NativeConversationStatus.RUNNING
        val active = rounds.entries.firstOrNull { it.value == NativeConversationStatus.RUNNING } ?: rounds.entries.first()
        update(next.copy(generationId = active.key, status = active.value,
            latestReply = replies[RoundKey(target, active.key)]?.text.orEmpty(), lastOutcome = null,
            updatedAt = maxOf(next.updatedAt, occurredAt)), terminal = false)
    }
}
