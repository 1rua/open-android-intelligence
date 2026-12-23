package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 每个会话只保存最近的回复位置。 */
const val READING_PROGRESS_MARK_LIMIT = 20

/** 回复实际显示到的位置及对应原文前缀的摘要。 */
data class ReplyReadingMark(
    val key: String,
    val generationId: String?,
    val clientId: String?,
    val offset: Int,
    val prefixDigest: String,
    val historySequence: Long? = null,
    val orderSequence: Long? = null,
    val revision: Long = 0L,
    val placeholder: Boolean = false,
)

/** 最近一批已展示回复的标记，空集合表示曾打开过空会话。 */
data class ConversationReadingProgress(
    val marks: List<ReplyReadingMark>,
    val thoughtMarks: List<ReplyReadingMark> = emptyList(),
) {
    /** 旧窗口退场只更新自己见过的回复，不能抹掉另一窗口已经读到的后续消息。 */
    fun retainingNewerMarks(previous: ConversationReadingProgress?): ConversationReadingProgress {
        if (previous == null) return this
        return ConversationReadingProgress(merge(previous.marks, marks), merge(previous.thoughtMarks, thoughtMarks))
    }

    private fun merge(prior: List<ReplyReadingMark>, marks: List<ReplyReadingMark>): List<ReplyReadingMark> {
        if (marks.isEmpty()) return prior
        if (prior.isEmpty() || prior == marks) return marks
        val combined = prior.toMutableList()
        var insertion = combined.size
        for (mark in marks.asReversed()) {
            val index = combined.indexOfFirst { it.key == mark.key }
            if (index < 0) combined.add(insertion, mark)
            else {
                if (!combined[index].isNewerThan(mark)) combined[index] = mark
                insertion = index
            }
        }
        val ordered = when {
            combined.all { it.historySequence != null } -> combined.sortedBy { it.historySequence }
            combined.all { it.orderSequence != null } -> combined.sortedBy { it.orderSequence }
            else -> combined
        }
        return ordered.takeLast(READING_PROGRESS_MARK_LIMIT)
    }
}

private fun ReplyReadingMark.isNewerThan(other: ReplyReadingMark): Boolean {
    if (generationId.conflictsWith(other.generationId) || clientId.conflictsWith(other.clientId)) return false
    return revision > other.revision || (revision == other.revision && offset > other.offset)
}

private fun String?.conflictsWith(other: String?) = this != null && other != null && this != other

/** 同一镜像内的各个界面共用进度。保存任务归镜像，界面关闭时仍能完成提交。 */
class ConversationReadingProgressStore(
    val scope: ConversationScope,
    private val read: (suspend (String) -> ConversationReadingProgress?)? = null,
    private val write: (suspend (String, ConversationReadingProgress) -> ConversationReadingProgress?)? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Any()
    private val writeScope = CoroutineScope(dispatcher + SupervisorJob())
    private val recent = LinkedHashMap<String, ConversationReadingProgress>(16, .75f, true)
    private val pending = linkedMapOf<String, PendingWrite>()
    private val invalidated = mutableMapOf<String, Any>()
    private var collecting: WriteTask? = null
    private var latestWrite: WriteTask? = null

    private class PendingWrite(
        val progress: ConversationReadingProgress,
        val invalidation: Any?,
        val onFailure: (Throwable) -> Unit,
    )
    private class WriteTask(val urgent: CompletableDeferred<Unit>, val completion: Deferred<Unit>) {
        fun start(flush: Boolean) {
            if (flush) urgent.complete(Unit)
            completion.start()
        }
    }

    internal fun cached(threadId: String): ConversationReadingProgress? = synchronized(lock) { currentProgress(threadId) }

    suspend fun load(threadId: String): ConversationReadingProgress? {
        val invalidation = synchronized(lock) {
            currentProgress(threadId)?.let { return it }
            invalidated[threadId]
        }
        val loadFromDisk = read ?: return null
        val saved = timelineLoadResult { withContext(dispatcher) { loadFromDisk(threadId) } }
        // 读盘挂起期间可能已有界面提交新位置，不能用磁盘上的旧值覆盖它。
        return synchronized(lock) {
            currentProgress(threadId)?.let { return it }
            if (invalidation !== invalidated[threadId]) return null
            saved.getOrThrow()?.let {
                invalidated.remove(threadId)
                currentProgress(threadId) ?: it.also { remember(threadId, it) }
            }
        }
    }

    /** 删除事务可能回滚，先丢弃内存位置，后续由磁盘确认能否恢复。 */
    fun invalidate(threadId: String) = synchronized(lock) {
        invalidated[threadId] = Any()
        recent.remove(threadId)
        Unit
    }

    internal fun record(
        threadId: String,
        progress: ConversationReadingProgress,
        flush: Boolean,
        onFailure: (Throwable) -> Unit,
    ) {
        val task = synchronized(lock) {
            val current = pending[threadId]?.progress ?: currentProgress(threadId)
            val updated = progress.copy(
                marks = progress.marks.takeLast(READING_PROGRESS_MARK_LIMIT),
                thoughtMarks = progress.thoughtMarks.takeLast(READING_PROGRESS_MARK_LIMIT),
            )
                .retainingNewerMarks(current)
            if (updated == current) return@synchronized if (flush) taskForFlush() else null
            remember(threadId, updated)
            val persist = write ?: return@synchronized null
            pending[threadId] = PendingWrite(updated, invalidated[threadId], onFailure)
            collecting ?: scheduleWrite(persist)
        }
        task?.start(flush)
    }

    internal fun requestFlush() = synchronized(lock) { taskForFlush() }?.start(flush = true)

    internal suspend fun flush() {
        val task = synchronized(lock) { taskForFlush() } ?: return
        task.start(flush = true)
        task.completion.await()
    }

    private fun currentProgress(threadId: String) =
        if (threadId in invalidated) null else pending[threadId]?.progress ?: recent[threadId]

    private fun remember(threadId: String, progress: ConversationReadingProgress) {
        recent[threadId] = progress
        if (recent.size > MAX_CACHED_CONVERSATIONS) recent.remove(recent.keys.first())
    }

    private fun taskForFlush(): WriteTask? =
        latestWrite?.takeUnless { it.completion.isCompleted } ?: write?.takeIf { pending.isNotEmpty() }?.let(::scheduleWrite)

    private fun scheduleWrite(persist: suspend (String, ConversationReadingProgress) -> ConversationReadingProgress?): WriteTask {
        val previous = latestWrite?.completion
        val urgent = CompletableDeferred<Unit>()
        val completion = writeScope.async(start = CoroutineStart.LAZY) {
            previous?.join()
            withTimeoutOrNull(WRITE_INTERVAL_MILLIS) { urgent.await() }
            val batch = synchronized(lock) {
                collecting = null
                pending.toMap()
            }
            writeBatch(batch, persist)
        }
        return WriteTask(urgent, completion).also {
            collecting = it
            latestWrite = it
        }
    }

    private suspend fun writeBatch(
        batch: Map<String, PendingWrite>,
        persist: suspend (String, ConversationReadingProgress) -> ConversationReadingProgress?,
    ) {
        var failure: Throwable? = null
        batch.forEach { (threadId, item) ->
            timelineLoadResult { persist(threadId, item.progress) }
                .onSuccess { saved -> finishWrite(threadId, item, saved) }
                .onFailure { cause ->
                    if (failure == null) failure = cause
                    item.onFailure(cause)
                }
        }
        failure?.let { throw it }
    }

    private fun finishWrite(threadId: String, item: PendingWrite, saved: ConversationReadingProgress?) {
        synchronized(lock) {
            if (pending[threadId] !== item) return
            pending.remove(threadId)
            if (saved == null) invalidate(threadId) else {
                // 删除可能发生在写事务提交和回调之间，此时不能把旧值放回缓存。
                if (item.invalidation === invalidated[threadId]) {
                    invalidated.remove(threadId)
                    remember(threadId, saved)
                }
            }
        }
    }

    private companion object {
        const val MAX_CACHED_CONVERSATIONS = 64
        const val WRITE_INTERVAL_MILLIS = 500L
    }
}

internal suspend fun WorkbenchSession.loadReadingProgress(threadId: String): ConversationReadingProgress? {
    if (!canReadReadingProgress(threadId)) return null
    return timelineLoadResult { readingProgress.load(threadId) }
        .onFailure { if (canReadReadingProgress(threadId)) reportReadingProgressFailure(it) }
        .getOrThrow()
        ?.takeIf { canReadReadingProgress(threadId) }
}

internal fun WorkbenchSession.recordReadingProgress(threadId: String, progress: ConversationReadingProgress, flush: Boolean) {
    if (!canReadReadingProgress(threadId)) return
    readingProgress.record(threadId, progress, flush) { failure ->
        workScope.launch { reportReadingProgressFailure(failure) }
    }
}

private fun WorkbenchSession.canReadReadingProgress(threadId: String) =
    !closed && !retiring && threadId !in deletedThreads && readingProgress.scope == localConversationScope

internal fun WorkbenchSession.reportReadingProgressFailure(failure: Throwable) {
    val notice = "LOCAL_SAVE_FAILED:READING_PROGRESS"
    if (mutableState.value.notice != notice) {
        GatewayLog.w("OaiPersistence", "phase=READING_PROGRESS result=failed kind=${failure.javaClass.simpleName}")
        mutableState.update { it.copy(notice = notice) }
    }
}
