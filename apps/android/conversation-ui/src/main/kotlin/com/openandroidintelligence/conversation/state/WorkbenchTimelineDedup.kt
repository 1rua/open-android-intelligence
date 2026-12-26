package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ToolCallPairing

private const val LEGACY_USER_REPLAY_WINDOW_MS = 10_000L
private const val ASSISTANT_REPLAY_TOLERANCE_MS = 5_000L

internal fun normalizeEntryKey(key: String): String =
    key.removePrefix("local_")
        .removePrefix("stream_")
        .removePrefix("asst_")
        .removePrefix("msg_")
        .removePrefix("cconv_")

internal fun distinctAssistantIdentity(
    authoritativeMessageIds: Boolean,
    firstId: String,
    firstClientId: ClientMessageId?,
    firstLocal: Boolean,
    secondId: String,
    secondClientId: ClientMessageId?,
    secondLocal: Boolean,
): Boolean {
    if (firstId == secondId) return false
    // ACP 实时与归档分别编号，不同消息键缺少可供正文折叠的关联。
    if (isLocalAcpReply(firstId, firstLocal) || isLocalAcpReply(secondId, secondLocal)) return true
    if (firstLocal || secondLocal) return false
    if (authoritativeMessageIds) return true
    // 旧 Gateway 的无身份行仍按占位前缀识别。原生行仅按真实 ID 区分。
    return (firstClientId != null || secondClientId != null) &&
        !isTemporaryAssistantId(firstId) && !isTemporaryAssistantId(secondId)
}

private fun isLocalAcpReply(id: String, local: Boolean): Boolean =
    local && id.startsWith("remote-acp-stream:")

private fun isTemporaryAssistantId(id: String): Boolean =
    id.startsWith("local_") || id.startsWith("stream_") || id.startsWith("asst_")

internal fun deduplicateTimelineEntries(
    entries: List<TimelineEntry>,
    authoritativeMessageIds: Boolean,
): List<TimelineEntry> {
    if (entries.size <= 1) return entries
    val result = mutableListOf<TimelineEntry>()
    var index = 0
    while (index < entries.size) {
        val entry = entries[index]
        if (entry.isUser) {
            appendUserRow(result, entry, authoritativeMessageIds)
            index++
            continue
        }
        // 用户行是分界，只有同轮助手正文可以合并。
        val assistantGroup = mutableListOf<TimelineEntry>()
        while (index < entries.size && !entries[index].isUser) {
            assistantGroup.add(entries[index++])
        }
        result.addAll(deduplicateAssistantGroup(assistantGroup, authoritativeMessageIds))
    }
    return deduplicateUserIdentities(result, authoritativeMessageIds)
}

private fun appendUserRow(result: MutableList<TimelineEntry>, entry: TimelineEntry, authoritative: Boolean) {
    val last = result.lastOrNull()
    if (last == null || !isDuplicateUser(entry, last, authoritative)) {
        result.add(entry)
    } else if (preferUserRow(entry, last)) {
        result[result.lastIndex] = entry
    }
}

private fun isDuplicateUser(entry: TimelineEntry, last: TimelineEntry, authoritative: Boolean): Boolean {
    if (!last.isUser || differentClientIds(entry, last)) return false
    val sameClientId = sameClientIdentity(entry, last)
    if (authoritative) {
        if (hasDistinctNativeUserIds(entry, last)) return false
        return sameClientId || entry.key == last.key || sameEphemeralUserEcho(entry, last, adjacent = true)
    }
    return sameClientId || normalizeEntryKey(entry.key) == normalizeEntryKey(last.key) || isLegacyUserReplay(entry, last)
}

/** 识别实时临时用户回显（本地占位或尚无归档序号的 ACP 临时用户行）。 */
internal fun isEphemeralUserEcho(entry: TimelineEntry): Boolean =
    entry.localPlaceholder || (entry.key.startsWith("remote-acp-user:") && entry.historySequence == null)

/** 判定列表中某一行是否为未及时清理、已有权威用户行对应的重复临时回显。 */
internal fun isStaleDuplicateUserEcho(entries: List<TimelineEntry>, index: Int): Boolean {
    val candidate = entries[index]
    if (!candidate.isUser || candidate.pendingAcceptance || !isEphemeralUserEcho(candidate)) return false
    return entries.indices.any { otherIndex ->
        otherIndex != index && matchesAuthoritativeUserEcho(entries, index, otherIndex, candidate, entries[otherIndex])
    }
}

private fun matchesAuthoritativeUserEcho(
    entries: List<TimelineEntry>,
    echoIndex: Int,
    otherIndex: Int,
    echo: TimelineEntry,
    other: TimelineEntry,
): Boolean {
    if (!other.isUser || isEphemeralUserEcho(other) || differentClientIds(echo, other)) return false
    if (sameClientIdentity(echo, other)) return true
    return sameEphemeralUserEcho(echo, other, adjacent = noTurnBoundaryBetween(entries, echoIndex, otherIndex))
}

private fun noTurnBoundaryBetween(entries: List<TimelineEntry>, firstIndex: Int, secondIndex: Int): Boolean {
    val start = minOf(firstIndex, secondIndex) + 1
    val end = maxOf(firstIndex, secondIndex)
    return (start until end).all { mid ->
        val row = entries[mid]
        !row.isUser && row.approval == null && row.systemThreadId == null && !row.failureDiagnostic && row.text.isBlank()
    }
}

private fun isEphemeralUserKey(key: String): Boolean =
    key.startsWith("remote-acp-user:") || key.startsWith("local_")

private fun hasDistinctNativeUserIds(first: TimelineEntry, second: TimelineEntry): Boolean =
    !isEphemeralUserEcho(first) && !isEphemeralUserEcho(second) && first.key != second.key

private fun sameEphemeralUserEcho(first: TimelineEntry, second: TimelineEntry, adjacent: Boolean): Boolean {
    if (!isComparableEchoPair(first, second)) return false
    if (echoSentAfterArchive(first, second)) return false
    val firstGen = first.generationId?.takeIf(String::isNotBlank)
    val secondGen = second.generationId?.takeIf(String::isNotBlank)
    if (firstGen != null && firstGen == secondGen) {
        return !ToolCallPairing.isProvisionalGenerationId(firstGen) || adjacent
    }
    if (!adjacent || first.clientMessageId != null || second.clientMessageId != null) return false
    // 仅在相邻且至少一方带归档序号、且无两个冲突权威轮次 ID 时收敛无客户端 ID 的临时回显。
    return hasCompatibleArchiveTurn(first, second, firstGen, secondGen)
}

/** 临时回显明确晚于归档消息边界发出时，视为新一轮同文提问，绝不与旧归档用户行合并。 */
private fun echoSentAfterArchive(first: TimelineEntry, second: TimelineEntry): Boolean {
    val echo = if (isEphemeralUserEcho(first)) first else second
    val archived = if (echo === first) second else first
    val boundary = echo.sentAfterSequence ?: return false
    val archivedSeq = archived.historySequence ?: return false
    return archivedSeq <= boundary
}

private fun isComparableEchoPair(first: TimelineEntry, second: TimelineEntry): Boolean =
    !first.pendingAcceptance && !second.pendingAcceptance &&
        isEphemeralUserEcho(first) != isEphemeralUserEcho(second) &&
        (first.text.isNotBlank() || first.attachments.isNotEmpty()) &&
        first.text == second.text && first.attachments == second.attachments

private fun hasCompatibleArchiveTurn(
    first: TimelineEntry,
    second: TimelineEntry,
    firstGen: String?,
    secondGen: String?,
): Boolean {
    val hasArchive = first.historySequence != null || second.historySequence != null
    val eitherProvisional = firstGen == null || secondGen == null ||
        ToolCallPairing.isProvisionalGenerationId(firstGen) || ToolCallPairing.isProvisionalGenerationId(secondGen)
    return hasArchive && eitherProvisional
}

private fun sameClientIdentity(first: TimelineEntry, second: TimelineEntry): Boolean =
    first.clientMessageId != null && first.clientMessageId == second.clientMessageId

private fun isLegacyUserReplay(entry: TimelineEntry, last: TimelineEntry): Boolean =
    entry.text == last.text && entry.attachments == last.attachments &&
        Math.abs(entry.timestamp - last.timestamp) <= LEGACY_USER_REPLAY_WINDOW_MS

private fun differentClientIds(first: TimelineEntry, second: TimelineEntry): Boolean =
    first.clientMessageId != null && second.clientMessageId != null && first.clientMessageId != second.clientMessageId

private fun deduplicateUserIdentities(entries: List<TimelineEntry>, authoritative: Boolean): List<TimelineEntry> {
    if (entries.size <= 1) return entries
    val keep = BooleanArray(entries.size) { true }
    val indexByIdentity = mutableMapOf<String, Int>()
    val nativeIdsByClient = if (authoritative) distinctNativeIdsByClient(entries) else emptyMap()
    entries.forEachIndexed { index, entry ->
        if (!entry.isUser) return@forEachIndexed
        val identity = userRowIdentity(entry, authoritative, nativeIdsByClient) ?: return@forEachIndexed
        val previous = indexByIdentity[identity]
        if (previous == null) {
            indexByIdentity[identity] = index
        } else if (preferUserRow(entry, entries[previous])) {
            keep[previous] = false
            indexByIdentity[identity] = index
        } else {
            keep[index] = false
        }
    }
    val deduped = if (keep.all { it }) entries else entries.filterIndexed { index, _ -> keep[index] }
    return if (authoritative) collapseSameTurnEphemeralUsers(deduped) else deduped
}

private fun collapseSameTurnEphemeralUsers(entries: List<TimelineEntry>): List<TimelineEntry> {
    val authoritativeUsers = entries.filter { it.isUser && !isEphemeralUserEcho(it) && !it.generationId.isNullOrBlank() }
    if (authoritativeUsers.isEmpty()) return entries
    return entries.filterNot { entry ->
        entry.isUser && isEphemeralUserEcho(entry) && authoritativeUsers.any { auth ->
            !differentClientIds(entry, auth) && sameEphemeralUserEcho(entry, auth, adjacent = false)
        }
    }
}

private fun distinctNativeIdsByClient(entries: List<TimelineEntry>): Map<String, List<String>> = entries.asSequence()
    .filter { it.isUser && !isEphemeralUserEcho(it) && it.clientMessageId != null }
    .groupBy { requireNotNull(it.clientMessageId).value }
    .mapValues { (_, rows) -> rows.map { it.key }.distinct() }

private fun userRowIdentity(entry: TimelineEntry, authoritative: Boolean, nativeIds: Map<String, List<String>>): String? {
    val clientId = entry.clientMessageId?.value?.takeIf { it.isNotBlank() }
    if (!authoritative) return clientId ?: normalizeEntryKey(entry.key).takeIf { it.isNotBlank() }
    // 客户端身份可替换占位行。已经存在多条原生行时，每条仍有独立身份。
    if (clientId != null && nativeIds[clientId].orEmpty().size <= 1) return "client:$clientId"
    return entry.key.takeIf { it.isNotBlank() }?.let { "message:$it" }
}

private fun preferUserRow(candidate: TimelineEntry, current: TimelineEntry): Boolean {
    // 先保留已确认且具归档主干顺序的用户行，避免被仅有墙钟时间的实时回显替换。
    preferAuthoritativeUser(candidate, current)?.let { return it }
    val candidateTimed = candidate.timestamp > 0L
    val currentTimed = current.timestamp > 0L
    if (candidateTimed != currentTimed) return candidateTimed
    if (candidateTimed && currentTimed && candidate.timestamp != current.timestamp) {
        return candidate.timestamp < current.timestamp
    }
    return candidate.text.length > current.text.length
}

private fun preferAuthoritativeUser(candidate: TimelineEntry, current: TimelineEntry): Boolean? {
    if (candidate.localPlaceholder != current.localPlaceholder) return current.localPlaceholder
    if (current.pendingAcceptance != candidate.pendingAcceptance) return current.pendingAcceptance
    val candidateArchived = candidate.historySequence != null
    val currentArchived = current.historySequence != null
    if (candidateArchived != currentArchived) return candidateArchived
    val candidateEphemeral = isEphemeralUserKey(candidate.key)
    val currentEphemeral = isEphemeralUserKey(current.key)
    if (candidateEphemeral != currentEphemeral) return currentEphemeral
    return null
}

private fun deduplicateAssistantGroup(group: List<TimelineEntry>, authoritative: Boolean): List<TimelineEntry> {
    if (group.size <= 1) return group
    val (confirmed, streaming) = group.partition { !it.isStreaming }
    val keptStreaming = if (confirmed.isNotEmpty()) {
        streaming.filter { row -> confirmed.none { coversStreamingRow(it, row, authoritative) } }
    } else {
        reduceStreamingRows(streaming, authoritative)
    }
    val keptConfirmed = mutableListOf<TimelineEntry>()
    for (row in confirmed) {
        if (keptConfirmed.none { isConfirmedReplay(row, it, authoritative) }) keptConfirmed.add(row)
    }
    // 按原始位置保留正文，避免改变同时间戳消息的显示顺序。
    val kept = (keptConfirmed + keptStreaming).toSet()
    return group.filter { it in kept }
}

private fun distinctAssistantRows(first: TimelineEntry, second: TimelineEntry, authoritative: Boolean): Boolean =
    distinctAssistantIdentity(
        authoritative, first.key, first.clientMessageId, first.localPlaceholder,
        second.key, second.clientMessageId, second.localPlaceholder,
    )

private fun sameLegacyKey(first: TimelineEntry, second: TimelineEntry): Boolean {
    val key = normalizeEntryKey(first.key)
    return key.isNotBlank() && key == normalizeEntryKey(second.key)
}

private fun coversStreamingRow(confirmed: TimelineEntry, current: TimelineEntry, authoritative: Boolean): Boolean {
    if (distinctAssistantRows(current, confirmed, authoritative)) return false
    if (sameLegacyKey(current, confirmed)) return true
    if (sameClientIdentity(current, confirmed)) return true
    if (differentClientIds(current, confirmed)) return false
    // 任一方缺少真实时间戳（如零时间戳原生归档）时，不按负时间差拒绝覆盖。
    val bothTimed = confirmed.timestamp > 0L && current.timestamp > 0L
    if (bothTimed && confirmed.timestamp - current.timestamp < -ASSISTANT_REPLAY_TOLERANCE_MS) return false
    return coversStreamingBody(confirmed, current) || isStalePlaceholder(confirmed, current, bothTimed)
}

private fun coversStreamingBody(confirmed: TimelineEntry, current: TimelineEntry): Boolean =
    (current.text.isNotBlank() && confirmed.text.startsWith(current.text)) ||
        (current.attachments.isNotEmpty() && current.attachments == confirmed.attachments)

private fun isStalePlaceholder(confirmed: TimelineEntry, current: TimelineEntry, bothTimed: Boolean): Boolean =
    current.text.isBlank() && current.attachments.isEmpty() && (!bothTimed || confirmed.timestamp >= current.timestamp)

private fun reduceStreamingRows(streaming: List<TimelineEntry>, authoritative: Boolean): List<TimelineEntry> {
    val kept = mutableListOf<TimelineEntry>()
    for (row in streaming) {
        val duplicateIndex = kept.indexOfFirst { existing -> isDuplicateStream(row, existing, authoritative) }
        if (duplicateIndex == -1) {
            kept.add(row)
        } else if (row.text.length > kept[duplicateIndex].text.length) {
            kept[duplicateIndex] = row
        }
    }
    return kept
}

private fun isDuplicateStream(row: TimelineEntry, existing: TimelineEntry, authoritative: Boolean): Boolean =
    !distinctAssistantRows(row, existing, authoritative) &&
        (sameLegacyKey(row, existing) || existing.text.startsWith(row.text) || row.text.startsWith(existing.text))

private fun isConfirmedReplay(row: TimelineEntry, existing: TimelineEntry, authoritative: Boolean): Boolean {
    if (distinctAssistantRows(row, existing, authoritative)) return false
    if (sameLegacyKey(row, existing)) return true
    if (differentClientIds(row, existing)) return false
    return (row.text.isNotEmpty() || row.attachments.isNotEmpty()) &&
        row.text == existing.text && row.attachments == existing.attachments
}
