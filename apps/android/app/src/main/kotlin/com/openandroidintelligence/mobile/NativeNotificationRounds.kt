package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.mobile.NativeConversationNotifications.RoundKey

internal fun NativeConversationNotifications.canonicalRound(target: ReplyNotificationTarget, round: String?): String? {
    var current = round ?: return null
    repeat(4) {
        current = roundAliases[RoundKey(target, current)] ?: return current
    }
    return current
}

internal fun durableKeyFor(target: ReplyNotificationTarget, round: String?): String? =
    round?.let { if (it.startsWith("legacy:")) it.removePrefix("legacy:") else replyDigest("${target.identityKey()}\u0000$it") }

/** 将状态占位轮次或临时标识归并到规范轮次，清除活跃集合中的空轮次残留。 */
internal fun NativeConversationNotifications.aliasRound(target: ReplyNotificationTarget, fromRound: String, toRound: String) {
    if (fromRound == toRound) return
    val fromKey = RoundKey(target, fromRound)
    val toKey = RoundKey(target, toRound)
    roundAliases[fromKey] = toRound
    userMessages.move(fromKey, toKey)
    clientMessages.move(fromKey, toKey)
    startedAt.move(fromKey, toKey)
    replies.move(fromKey, toKey)
    if (recoveredRounds.remove(fromKey)) recoveredRounds += toKey
    val rounds = activeRounds[target] ?: return
    val previousStatus = rounds.remove(fromRound) ?: return
    if (toRound !in rounds && toKey !in terminalRounds) rounds[toRound] = previousStatus
}

private fun <T : Any> MutableMap<RoundKey, T>.move(from: RoundKey, to: RoundKey) {
    remove(from)?.let { putIfAbsent(to, it) }
}

private fun isPlaceholderRound(round: String): Boolean =
    round.startsWith("legacy:") || round.startsWith("request:")

private fun NativeConversationNotifications.findRoundByMessageIdentifiers(
    rounds: Map<String, NativeConversationStatus>?,
    target: ReplyNotificationTarget,
    messageId: String,
    clientMessageId: String,
): String? = rounds?.keys?.firstOrNull { candidate ->
    val candidateKey = RoundKey(target, candidate)
    userMessages[candidateKey] == messageId ||
        (clientMessageId.isNotBlank() &&
            (clientMessages[candidateKey] == clientMessageId || candidate == "request:$clientMessageId"))
}

internal fun NativeConversationNotifications.resolveRoundForMessage(
    target: ReplyNotificationTarget,
    kind: NativeNotificationKind,
    rawGeneration: String?,
    previous: NativeConversationSession?,
    messageId: String,
): String? {
    val rounds = activeRounds[target]
    if (rawGeneration == null) {
        if (rounds != null) return rounds.keys.singleOrNull()
        return implicitRound(target, previous, kind)
    }
    val resolved = canonicalRound(target, rawGeneration)!!
    val key = RoundKey(target, resolved)
    if (key in terminalRounds) return resolved
    val sole = rounds?.keys?.singleOrNull()
    if (sole != null && sole != resolved) linkPendingReply(target, sole, resolved, messageId)
    if (!rounds.isNullOrEmpty()) return resolved
    return completedAlias(key, previous, kind, messageId) ?: resolved
}

private fun NativeConversationNotifications.implicitRound(
    target: ReplyNotificationTarget, previous: NativeConversationSession?, kind: NativeNotificationKind,
): String? {
    if (previous?.status == NativeConversationStatus.COMPLETED && kind == NativeNotificationKind.REPLY_COMPLETED &&
        previous.generationId != null && replies[RoundKey(target, previous.generationId)]?.completed != true) return previous.generationId
    return previous?.takeIf { it.isRunning }?.generationId
}

private fun NativeConversationNotifications.linkPendingReply(target: ReplyNotificationTarget, sole: String, resolved: String, messageId: String) {
    val previous = replies[RoundKey(target, sole)]
    if (previous == null || !previous.completed && previous.messageId == messageId) aliasRound(target, sole, resolved)
}

private fun NativeConversationNotifications.completedAlias(key: RoundKey, previous: NativeConversationSession?, kind: NativeNotificationKind, messageId: String): String? {
    if (previous?.status != NativeConversationStatus.COMPLETED || kind != NativeNotificationKind.REPLY_COMPLETED) return null
    val generation = previous.generationId ?: return null
    val snapshot = replies[RoundKey(key.target, generation)] ?: return null
    if (snapshot.completed || snapshot.messageId != messageId) return null
    roundAliases[key] = generation
    return generation
}

internal fun NativeConversationNotifications.resolveRoundForStatus(
    target: ReplyNotificationTarget,
    status: VerifiedConversationEvent.MessageStatus,
    rawGeneration: String?,
    legacyStatusRound: String,
): String {
    val isTerminalStatus = status.status in setOf(AgentMessageStatus.COMPLETED, AgentMessageStatus.FAILED)
    val rounds = activeRounds[target]
    if (rawGeneration == null) return findRoundByMessageIdentifiers(rounds, target, status.messageId, status.clientMessageId.value)
        ?: canonicalRound(target, legacyStatusRound)!!
    val resolved = canonicalRound(target, rawGeneration)!!
    if (rounds == null) return resolved
    if (isTerminalStatus) return terminalRound(target, status, resolved, rounds)
    if (!rawGeneration.startsWith("request:") || rawGeneration in rounds) return resolved
    val sole = rounds.keys.singleOrNull() ?: return resolved
    val key = RoundKey(target, sole)
    if (userMessages[key] != null || clientMessages[key] != null) return resolved
    roundAliases[RoundKey(target, rawGeneration)] = sole
    return sole
}

private fun NativeConversationNotifications.terminalRound(target: ReplyNotificationTarget, status: VerifiedConversationEvent.MessageStatus, resolved: String,
    rounds: Map<String, NativeConversationStatus>): String {
    val key = RoundKey(target, resolved)
    if (resolved in rounds || key in terminalRounds || key in replies) return resolved
    val matched = findRoundByMessageIdentifiers(rounds, target, status.messageId, status.clientMessageId.value)
    if (matched != null) {
        roundAliases[key] = matched
        return matched
    }
    rounds.keys.singleOrNull()?.takeIf(::isPlaceholderRound)?.let { aliasRound(target, it, resolved) }
    return resolved
}

internal fun NativeConversationNotifications.resolveRoundForCancelled(
    target: ReplyNotificationTarget,
    rawGeneration: String?,
    previous: NativeConversationSession?,
): String? {
    if (rawGeneration != null) {
        val resolved = canonicalRound(target, rawGeneration)!!
        val rounds = activeRounds[target]
        if (rounds != null && resolved !in rounds && RoundKey(target, resolved) !in terminalRounds && rounds.size == 1) {
            val sole = rounds.keys.single()
            if (isPlaceholderRound(sole) || replies[RoundKey(target, sole)] == null) {
                aliasRound(target, sole, resolved)
            }
        }
        return resolved
    }
    return activeRounds[target]?.keys?.singleOrNull() ?: previous?.generationId
}

internal fun NativeConversationNotifications.withRemainingRounds(terminal: NativeConversationSession, finishedAt: Long = terminal.updatedAt): NativeConversationSession {
    val rounds = activeRounds[terminal.target] ?: return terminal
    terminal.generationId?.let(rounds::remove)
    val terminalKey = terminal.generationId?.let { RoundKey(terminal.target, it) }
    val terminalStart = terminalKey?.let { startedAt[it] } ?: finishedAt
    rounds.keys.removeAll { candidate ->
        obsoleteRound(RoundKey(terminal.target, candidate), terminalKey, terminalStart)
    }
    if (rounds.isEmpty()) { activeRounds.remove(terminal.target); return terminal }
    val active = rounds.entries.firstOrNull { it.value == NativeConversationStatus.RUNNING } ?: rounds.entries.first()
    return terminal.copy(generationId = active.key, status = active.value,
        latestReply = replies[RoundKey(terminal.target, active.key)]?.text.orEmpty())
}

private fun NativeConversationNotifications.obsoleteRound(key: RoundKey, ended: RoundKey?, start: Long): Boolean {
    if (key in roundAliases || key in terminalRounds) return true
    if (key in replies) return false
    val earlier = startedAt[key] ?: 0L
    val unowned = !hasOwner(key)
    if (unowned && earlier < start) return true
    return isPlaceholderRound(key.generationId!!) && earlier <= start && (unowned || sharesOwner(key, ended))
}

private fun NativeConversationNotifications.hasOwner(key: RoundKey) = key in clientMessages || key in userMessages

private fun NativeConversationNotifications.sharesOwner(candidate: RoundKey, ended: RoundKey?): Boolean {
    if (ended == null) return false
    val client = clientMessages[ended]
    val user = userMessages[ended]
    return client != null && clientMessages[candidate] == client || user != null && userMessages[candidate] == user
}
