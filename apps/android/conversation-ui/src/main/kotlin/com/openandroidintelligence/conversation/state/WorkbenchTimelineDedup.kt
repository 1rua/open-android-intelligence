package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ClientMessageId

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
        return sameClientId || entry.key == last.key
    }
    return sameClientId || normalizeEntryKey(entry.key) == normalizeEntryKey(last.key) || isLegacyUserReplay(entry, last)
}

private fun hasDistinctNativeUserIds(first: TimelineEntry, second: TimelineEntry): Boolean =
    !first.localPlaceholder && !second.localPlaceholder && first.key != second.key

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
    return if (keep.all { it }) entries else entries.filterIndexed { index, _ -> keep[index] }
}

private fun distinctNativeIdsByClient(entries: List<TimelineEntry>): Map<String, List<String>> = entries.asSequence()
    .filter { it.isUser && !it.localPlaceholder && it.clientMessageId != null }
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
    // 先保留已确认的行，再比较真实时间戳及正文完整度。
    if (candidate.localPlaceholder != current.localPlaceholder) return current.localPlaceholder
    if (current.pendingAcceptance != candidate.pendingAcceptance) return current.pendingAcceptance
    val candidateTimed = candidate.timestamp > 0L
    val currentTimed = current.timestamp > 0L
    if (candidateTimed != currentTimed) return candidateTimed
    if (candidateTimed && currentTimed && candidate.timestamp != current.timestamp) {
        return candidate.timestamp < current.timestamp
    }
    return candidate.text.length > current.text.length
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
    if (confirmed.timestamp - current.timestamp < -ASSISTANT_REPLAY_TOLERANCE_MS) return false
    return coversStreamingBody(confirmed, current) || isStalePlaceholder(confirmed, current)
}

private fun coversStreamingBody(confirmed: TimelineEntry, current: TimelineEntry): Boolean =
    (current.text.isNotBlank() && confirmed.text.startsWith(current.text)) ||
        (current.attachments.isNotEmpty() && current.attachments == confirmed.attachments)

private fun isStalePlaceholder(confirmed: TimelineEntry, current: TimelineEntry): Boolean =
    current.text.isBlank() && current.attachments.isEmpty() && confirmed.timestamp >= current.timestamp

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
