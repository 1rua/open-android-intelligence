package com.openandroidintelligence.mobile

import android.content.SharedPreferences
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

/** 助手正文与用户消息成功回执须属于同一轮。只持久化身份和状态，防止重放后重复提醒。 */
internal class ReplyCompletionObserver(
    private val preferences: SharedPreferences,
    internal val profileId: String,
    internal val accountId: String,
    private val post: (ReplyNotificationTarget, String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val firstEnabledAt = preferences.getLong("first-enabled-at", 0L).takeIf { it > 0L }
        ?: now().also { preferences.edit().putLong("first-enabled-at", it).commitOrLog(TAG) }
    private var nextPruneAt = Long.MIN_VALUE
    private val liveAwaitingRounds = mutableMapOf<String, String>()

    @Synchronized fun accept(input: NativeNotificationInput) {
        if (input.target.profileId != profileId || input.target.accountId != accountId) return
        if (input.kind !in REPLY_EVENTS) return
        val occurredAt = input.occurredAt
        // 首次登录和游标过期后的旧历史不能再次提醒。
        if (expired(occurredAt)) return
        pruneExpired()
        val identity = input.target.identityKey()
        val generationId = input.generationId
        if (generationId == null) return acceptLegacy(input, identity, occurredAt)
        // 有代次的事件不得借用旧轮次的正文。
        clearLegacy(identity, occurredAt)
        val key = replyDigest("$identity\u0000$generationId")
        if (preferences.contains("done.$key")) return
        if (!recordGeneration(input, key, occurredAt)) return
        if (preferences.contains("reply.$key") && preferences.contains("success.$key")) {
            // 先持久化，已关闭通知和当时无权显示的提醒都不能被重放。
            finish(key, occurredAt)
            post(input.target, generationId)
        }
    }

    private fun expired(time: Long) = time < firstEnabledAt - CLOCK_SKEW_MILLIS || time < now() - RETENTION_MILLIS

    private fun recordGeneration(input: NativeNotificationInput, key: String, occurredAt: Long): Boolean {
        val decoded = input.event
        when (input.kind) {
            NativeNotificationKind.REPLY_COMPLETED -> {
                if (!hasAssistantReply(decoded)) return false
                preferences.edit().putLong("reply.$key", occurredAt).commitOrLog(TAG)
            }
            NativeNotificationKind.MESSAGE_STATUS -> {
                val status = decoded as? VerifiedConversationEvent.MessageStatus ?: return false
                when (status.status) {
                    AgentMessageStatus.COMPLETED -> preferences.edit().putLong("success.$key", occurredAt).commitOrLog(TAG)
                    AgentMessageStatus.FAILED -> { finish(key, occurredAt); return false }
                    else -> return false
                }
            }
            NativeNotificationKind.GENERATION_CANCELLED -> { finish(key, occurredAt); return false }
            else -> return false
        }
        return true
    }

    /** 旧协议只从明确的排队或投递状态开始新轮次，按会话内有序事件关联正文。 */
    private fun acceptLegacy(input: NativeNotificationInput, identity: String, occurredAt: Long) {
        val decoded = input.event
        val conversationKey = replyDigest(identity)
        val activeKey = "legacy.current.$conversationKey"
        val awaitingKey = "legacy.awaiting.$conversationKey"
        when (input.kind) {
            NativeNotificationKind.MESSAGE_STATUS -> acceptLegacyStatus(input, identity, occurredAt)
            NativeNotificationKind.REPLY_COMPLETED -> {
                if (!hasAssistantReply(decoded)) return
                val round = preferences.getString(activeKey, null) ?: preferences.getString(awaitingKey, null) ?: return
                if (preferences.contains("done.$round")) return
                preferences.edit().putLong("reply.$round", occurredAt).commitOrLog(TAG)
                if (preferences.contains("success.$round")) {
                    finish(round, occurredAt)
                    removeLegacy(conversationKey)
                    post(input.target, "legacy:$round")
                }
            }
            NativeNotificationKind.GENERATION_CANCELLED -> clearLegacy(identity, occurredAt)
            else -> Unit
        }
    }

    private fun acceptLegacyStatus(input: NativeNotificationInput, identity: String, occurredAt: Long) {
        val status = input.event as? VerifiedConversationEvent.MessageStatus ?: return
        val conversationKey = replyDigest(identity)
        val digests = legacyCompatibleStatusDigests(identity, status)
        val round = digests.first()
        if (alreadyDone(digests, occurredAt)) {
            // 仅清理与当前已终结轮次匹配的 awaiting 槽位，绝不能误清后续新轮次的 awaiting 状态。
            if (status.status in setOf(AgentMessageStatus.QUEUED, AgentMessageStatus.DELIVERED)) {
                clearAwaitingLegacy(conversationKey, occurredAt, digests)
            }
            return
        }
        val activeKey = "legacy.current.$conversationKey"
        val awaitingKey = "legacy.awaiting.$conversationKey"
        when (status.status) {
            AgentMessageStatus.QUEUED, AgentMessageStatus.DELIVERED -> {
                // 若同轮次因终态先到而处于等待正文槽位，重复到达的旧排队/投递帧必须忽略，保留等待槽位。
                if (preferences.getString(awaitingKey, null) == round) return
                if (preferences.getString(activeKey, null) != round) {
                    clearLegacy(identity, occurredAt)
                    preferences.edit().putString(activeKey, round).putLong("legacy.started.$conversationKey", occurredAt).commitOrLog(TAG)
                }
            }
            AgentMessageStatus.COMPLETED -> completeLegacy(input, conversationKey, round, occurredAt)
            AgentMessageStatus.FAILED -> {
                val active = preferences.getString(activeKey, null)
                val awaiting = preferences.getString(awaitingKey, null)
                finish(round, occurredAt)
                if (round in listOf(active, awaiting)) removeLegacy(conversationKey)
            }
        }
    }

    private fun alreadyDone(digests: List<String>, occurredAt: Long): Boolean {
        val round = digests.first()
        val upgradedLegacyHit = digests.drop(1).any { preferences.contains("done.$it") }
        if (upgradedLegacyHit && !preferences.contains("done.$round")) {
            preferences.edit().putLong("done.$round", occurredAt).commitOrLog(TAG)
        }
        return preferences.contains("done.$round") || upgradedLegacyHit
    }

    private fun completeLegacy(input: NativeNotificationInput, conversationKey: String, round: String, occurredAt: Long) {
        val activeKey = "legacy.current.$conversationKey"
        val awaitingKey = "legacy.awaiting.$conversationKey"
        val active = preferences.getString(activeKey, null)
        val awaiting = preferences.getString(awaitingKey, null)
        val matchesRound = active == round || awaiting == round
        val hasReply = matchesRound && preferences.contains("reply.$round")
        if (hasReply) {
            finish(round, occurredAt)
            removeLegacy(conversationKey)
            post(input.target, "legacy:$round")
        } else if (active == round) {
            // 终态先于正文到达时转入等待正文槽位，保留同轮次正文匹配能力，同时脱离活跃队列。
            liveAwaitingRounds[conversationKey] = round
            preferences.edit()
                .remove(activeKey)
                .putString(awaitingKey, round)
                .putLong("success.$round", occurredAt)
                .commitOrLog(TAG)
        } else if (awaiting != round) {
            finish(round, occurredAt)
        }
    }

    private fun hasAssistantReply(decoded: VerifiedConversationEvent): Boolean {
        val raw = (decoded as? VerifiedConversationEvent.TimelineUpsert)?.message ?: return false
        if (ContextInjectionFilter.classifySender(raw.sender) != ContextInjectionFilter.SenderRole.ASSISTANT) return false
        val projected = ContextInjectionFilter.projectMessage(raw)?.takeUnless { it.isDeleted } ?: return false
        return projected.id.isNotBlank() && projected.parts.any {
            it is MessagePart.Attachment || it is MessagePart.Text && it.value.isNotBlank()
        }
    }

    private fun clearLegacy(identity: String, occurredAt: Long) {
        val conversationKey = replyDigest(identity)
        preferences.getString("legacy.current.$conversationKey", null)?.let { finish(it, occurredAt) }
        preferences.getString("legacy.awaiting.$conversationKey", null)?.let { finish(it, occurredAt) }
        removeLegacy(conversationKey)
    }

    private fun clearAwaitingLegacy(conversationKey: String, occurredAt: Long, expectedRounds: List<String>) {
        val awaiting = preferences.getString("legacy.awaiting.$conversationKey", null) ?: return
        if (awaiting !in expectedRounds && liveAwaitingRounds[conversationKey] == awaiting) return
        finish(awaiting, occurredAt)
        liveAwaitingRounds.remove(conversationKey)
        preferences.edit().remove("legacy.awaiting.$conversationKey").commitOrLog(TAG)
    }

    private fun removeLegacy(conversationKey: String) {
        liveAwaitingRounds.remove(conversationKey)
        preferences.edit()
            .remove("legacy.current.$conversationKey")
            .remove("legacy.awaiting.$conversationKey")
            .remove("legacy.started.$conversationKey")
            .commitOrLog(TAG)
    }

    private fun finish(key: String, occurredAt: Long) {
        val edit = preferences.edit().putLong("done.$key", occurredAt).remove("reply.$key").remove("success.$key")
        edit.commitOrLog(TAG)
    }

    private fun pruneExpired() {
        val currentTime = now()
        if (currentTime < nextPruneAt) return
        nextPruneAt = currentTime + PRUNE_INTERVAL_MILLIS
        val expired = preferences.all.filter { (name, value) ->
            !name.startsWith("realtime.") && name != "first-enabled-at" && value is Long && value < currentTime - RETENTION_MILLIS
        }.keys
        if (expired.isNotEmpty()) {
            val edit = preferences.edit()
            expired.forEach { key ->
                edit.remove(key)
                if (key.startsWith("legacy.started.")) {
                    val suffix = key.removePrefix("legacy.started.")
                    edit.remove("legacy.current.$suffix")
                    edit.remove("legacy.awaiting.$suffix")
                }
            }
            edit.commitOrLog(TAG)
        }
    }

    companion object {
        private const val TAG = "ReplyNotifications"
        private const val RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000
        private const val CLOCK_SKEW_MILLIS = 5L * 60 * 1000
        private const val PRUNE_INTERVAL_MILLIS = 30L * 60 * 1000
        private val REPLY_EVENTS = setOf(NativeNotificationKind.REPLY_COMPLETED, NativeNotificationKind.MESSAGE_STATUS, NativeNotificationKind.GENERATION_CANCELLED)
    }
}

internal fun legacyStatusDigest(identity: String, status: VerifiedConversationEvent.MessageStatus): String {
    val stableUserKey = status.clientMessageId.value.takeIf { it.isNotBlank() } ?: status.messageId
    return replyDigest("legacy\u0000$identity\u0000$stableUserKey")
}

/** 兼容升级前基于 messageId+clientMessageId 生成的旧版 legacy 完成围栏摘要，避免重放重复提醒。 */
internal fun legacyCompatibleStatusDigests(
    identity: String,
    status: VerifiedConversationEvent.MessageStatus,
): List<String> {
    val current = legacyStatusDigest(identity, status)
    val previous = replyDigest("legacy\u0000$identity\u0000${status.messageId}\u0000${status.clientMessageId.value}")
    return if (previous == current) listOf(current) else listOf(current, previous)
}
