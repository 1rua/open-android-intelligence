package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.TurnFileChangeSummary

internal class WorkbenchTurnFileChanges(private val maxSummaries: Int) {
    private class HistoryRead(val threadId: String, val baseVersion: Long)
    private data class FirstObservation(val order: Long, val live: Boolean)

    private val summaries = linkedMapOf<Pair<String, String>, TurnFileChangeSummary>()
    private val liveVersions = mutableMapOf<Pair<String, String>, Long>()
    private val firstObservations = mutableMapOf<Pair<String, String>, FirstObservation>()
    private val pendingReads = mutableSetOf<HistoryRead>()
    private var liveVersion = 0L
    private var observationOrder = 0L

    /** 版本从读取前一直保留到应用完成，包括期间的本地落盘。 */
    suspend fun <T> withHistoryRead(threadId: String, readAndApply: suspend (Long) -> T): T {
        val read = HistoryRead(threadId, liveVersion)
        pendingReads += read
        return try {
            readAndApply(read.baseVersion)
        } finally {
            pendingReads -= read
            liveVersions.entries.removeAll { (key, version) -> key.first == threadId && canForgetVersion(key, version) }
        }
    }

    fun aliases(
        threadId: String,
        generationId: String,
        stepIds: Set<String>,
        knownAliases: Map<Pair<String, String>, String>,
    ): Set<String> = workbenchFileChangeAliases(threadId, generationId, stepIds, knownAliases, summaries)

    fun record(key: Pair<String, String>, summary: TurnFileChangeSummary, snapshotBaseVersion: Long?) {
        if (snapshotBaseVersion == null) {
            liveVersions[key] = ++liveVersion
        } else if (versionOf(key) > snapshotBaseVersion) {
            return
        }
        val merged = workbenchMergeTurnFileChangeSummary(summaries[key], summary)
        if (merged == null) {
            pruneVersion(key)
            return
        }
        summaries[key] = merged
        // 记录轮次首次出现的位置，之后的回填和补丁修订都沿用这个位置。
        firstObservations.getOrPut(key) { FirstObservation(++observationOrder, live = snapshotBaseVersion == null) }
        while (summaries.size > maxSummaries) {
            val oldest = oldestEvictableSummary(key, snapshotBaseVersion)
            summaries.remove(oldest)
            firstObservations.remove(oldest)
            pruneVersion(oldest)
        }
    }

    fun migrateAlias(threadId: String, provisionalGenId: String, authoritativeGenId: String) {
        val provisionalKey = threadId to provisionalGenId
        val targetKey = threadId to authoritativeGenId
        val provisionalVersion = liveVersions.remove(provisionalKey) ?: 0L
        val targetVersion = versionOf(targetKey)
        if (provisionalVersion > targetVersion) liveVersions[targetKey] = provisionalVersion

        val provisional = summaries.remove(provisionalKey) ?: return
        val current = summaries[targetKey]
        val merged = when {
            targetVersion <= provisionalVersion -> workbenchMergeTurnFileChangeSummary(current, provisional)
            current != null -> workbenchMergeTurnFileChangeSummary(provisional, current)
            else -> null
        }
        val provisionalObservation = firstObservations.remove(provisionalKey)
        if (merged == null) return
        summaries[targetKey] = merged
        moveFirstObservation(targetKey, provisionalObservation)
    }

    private fun moveFirstObservation(targetKey: Pair<String, String>, earlierAlias: FirstObservation?) {
        if (earlierAlias == null) return
        val target = firstObservations[targetKey]
        if (target == null || earlierAlias.order < target.order) firstObservations[targetKey] = earlierAlias
    }

    fun project(threadId: String?, recentLiveIds: List<String>): Map<String, TurnFileChangeSummary> {
        val projected = workbenchProjectTurnFileChanges(threadId, summaries)
        if (recentLiveIds.isEmpty()) return projected
        val liveIds = recentLiveIds.toSet()
        // 纯 Diff 没有消息锚点，旧历史应排在本次会话已观察到的实时轮次之前。
        return buildMap(projected.size) {
            projected.forEach { (id, summary) -> if (id !in liveIds) put(id, summary) }
            recentLiveIds.asReversed().forEach { id -> put(id, projected.getValue(id)) }
        }
    }

    fun recentLiveGenerationIds(threadId: String?): List<String> = firstObservations.asSequence()
        .filter { (key, first) -> key.first == threadId && first.live }
        .sortedByDescending { it.value.order }
        .map { it.key.second }
        .toList()

    fun removeThread(threadId: String) {
        summaries.keys.removeAll { it.first == threadId }
        firstObservations.keys.removeAll { it.first == threadId }
        liveVersions.keys.removeAll { it.first == threadId }
    }

    fun clear() {
        summaries.clear()
        firstObservations.clear()
        liveVersions.clear()
    }

    // 历史回填优先淘汰当前会话的旧历史，已看到的实时轮次继续保留。
    private fun oldestEvictableSummary(key: Pair<String, String>, snapshotBaseVersion: Long?): Pair<String, String> =
        if (snapshotBaseVersion == null) summaries.keys.first()
        else summaries.keys.firstOrNull { canEvictForHistory(it, key.first) } ?: key

    private fun canEvictForHistory(candidate: Pair<String, String>, readingThread: String): Boolean =
        !isProtectedByHistoryRead(candidate, versionOf(candidate)) &&
            (candidate.first != readingThread || firstObservations[candidate]?.live != true)

    private fun versionOf(key: Pair<String, String>): Long = liveVersions[key] ?: 0L

    private fun pruneVersion(key: Pair<String, String>) {
        val version = liveVersions[key] ?: return
        if (canForgetVersion(key, version)) liveVersions.remove(key)
    }

    // 待应用的历史仍可能包含已从投影淘汰的轮次，先保留其版本。
    private fun canForgetVersion(key: Pair<String, String>, version: Long): Boolean =
        key !in summaries && !isProtectedByHistoryRead(key, version)

    private fun isProtectedByHistoryRead(key: Pair<String, String>, version: Long): Boolean =
        pendingReads.any { it.threadId == key.first && it.baseVersion < version }
}
