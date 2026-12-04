package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.TurnFileChangeSummary

internal class WorkbenchTurnFileChanges(private val maxSummaries: Int) {
    private class HistoryRead(val threadId: String, val baseVersion: Long)

    private val summaries = linkedMapOf<Pair<String, String>, TurnFileChangeSummary>()
    private val liveVersions = mutableMapOf<Pair<String, String>, Long>()
    private val pendingReads = mutableSetOf<HistoryRead>()
    private var liveVersion = 0L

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
        while (summaries.size > maxSummaries) {
            val oldest = oldestEvictableSummary(key, snapshotBaseVersion)
            summaries.remove(oldest)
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
        if (merged != null) summaries[targetKey] = merged
    }

    fun project(threadId: String?): Map<String, TurnFileChangeSummary> =
        workbenchProjectTurnFileChanges(threadId, summaries)

    fun removeThread(threadId: String) {
        summaries.keys.removeAll { it.first == threadId }
        liveVersions.keys.removeAll { it.first == threadId }
    }

    fun clear() {
        summaries.clear()
        liveVersions.clear()
    }

    // 历史回填只淘汰未受保护的摘要，全部受保护时舍弃本次回填。
    private fun oldestEvictableSummary(key: Pair<String, String>, snapshotBaseVersion: Long?): Pair<String, String> =
        if (snapshotBaseVersion == null) summaries.keys.first()
        else summaries.keys.firstOrNull { !isProtectedByHistoryRead(it, versionOf(it)) } ?: key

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
