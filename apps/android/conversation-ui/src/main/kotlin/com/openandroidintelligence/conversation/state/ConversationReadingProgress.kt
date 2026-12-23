package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 每个会话只保存最近的回复位置。 */
const val READING_PROGRESS_MARK_LIMIT = 20
internal const val READING_PROGRESS_READ_FAILED = "READING_PROGRESS_READ_FAILED"
internal const val READING_PROGRESS_WRITE_FAILED = "READING_PROGRESS_WRITE_FAILED"

/** 确认只有这条阅读位置损坏，后续可用新位置覆盖。 */
class LocalReadingProgressCorruptionException(cause: Exception) : IllegalStateException("READING_PROGRESS_CORRUPTED", cause)

private val readingPrefixDigest = Regex("[A-Za-z0-9+/]{43}=")

/** 已展示正文的 SHA-256 摘要使用带填充的单行 Base64，不能保存正文片段。 */
fun String.isReadingPrefixDigest(): Boolean = readingPrefixDigest.matches(this)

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

/** 最近一批已展示的回复和思考，以及曾打开过没有回复的会话这一事实。 */
data class ConversationReadingProgress(
    val marks: List<ReplyReadingMark>,
    val thoughtMarks: List<ReplyReadingMark> = emptyList(),
    val openedWithoutReply: Boolean = marks.isEmpty() && thoughtMarks.isEmpty(),
) {
    /** 旧窗口退场只更新自己见过的回复，不能抹掉另一窗口已经读到的后续消息。 */
    fun retainingNewerMarks(previous: ConversationReadingProgress?): ConversationReadingProgress {
        if (previous == null) return this
        val replies = mergeReplies(previous.marks, marks)
        return ConversationReadingProgress(
            replies,
            mergeThoughts(previous.thoughtMarks, thoughtMarks),
            replies.isEmpty() && (openedWithoutReply || previous.openedWithoutReply),
        )
    }

    private fun mergeReplies(prior: List<ReplyReadingMark>, marks: List<ReplyReadingMark>): List<ReplyReadingMark> {
        if (marks.isEmpty()) return prior
        if (prior.isEmpty() || prior == marks) return marks
        val combined = prior.toMutableList()
        val priorKeys = prior.mapTo(hashSetOf()) { it.key }
        var insertion = combined.size
        for (markIndex in marks.lastIndex downTo 0) {
            val mark = marks[markIndex]
            val index = combined.indexOfFirst { it.key == mark.key }
            if (index < 0) {
                val previousSharedKey = marks.subList(0, markIndex).lastOrNull { it.key in priorKeys }?.key
                val first = (combined.indexOfFirst { it.key == previousSharedKey } + 1).coerceAtMost(insertion)
                // 共同条目之间按顺序号插入，无法比较时保留实时回答作为历史回填后的阅读边界。
                insertion = (first until insertion).firstOrNull { mark.precedes(combined[it]) } ?: insertion
                combined.add(insertion, mark)
            } else {
                if (!combined[index].isNewerThan(mark)) combined[index] = mark
                insertion = index
            }
        }
        return chronologicalReplies(combined).takeLast(READING_PROGRESS_MARK_LIMIT)
    }

    private fun chronologicalReplies(marks: List<ReplyReadingMark>): List<ReplyReadingMark> = when {
        marks.all { it.historySequence != null } -> marks.sortedBy { it.historySequence }
        marks.all { it.orderSequence != null } -> marks.sortedBy { it.orderSequence }
        else -> marks
    }

    private fun mergeThoughts(prior: List<ReplyReadingMark>, marks: List<ReplyReadingMark>): List<ReplyReadingMark> {
        if (marks.isEmpty() || prior == marks) return prior
        val combined = prior.associateByTo(linkedMapOf()) { it.key }
        // 思考按最近实际显示的位置淘汰，不按它所在回复的时间线位置淘汰。
        for (mark in marks) {
            val previous = combined[mark.key]
            if (previous == mark || previous?.isNewerThan(mark) == true) continue
            combined.remove(mark.key)
            combined[mark.key] = mark
        }
        return combined.values.toList().takeLast(READING_PROGRESS_MARK_LIMIT)
    }
}

private fun ReplyReadingMark.precedes(other: ReplyReadingMark): Boolean = when {
    historySequence != null && other.historySequence != null -> historySequence < other.historySequence
    orderSequence != null && other.orderSequence != null -> orderSequence < other.orderSequence
    else -> historySequence != null && other.historySequence == null
}

private fun ReplyReadingMark.isNewerThan(other: ReplyReadingMark): Boolean {
    val conflictingGeneration = generationId.conflictsWith(other.generationId) &&
        !ToolCallPairing.isProvisionalGenerationId(generationId) && !ToolCallPairing.isProvisionalGenerationId(other.generationId)
    if (conflictingGeneration || clientId.conflictsWith(other.clientId)) return false
    return revision > other.revision || (revision == other.revision && offset > other.offset)
}

private fun String?.conflictsWith(other: String?) = this != null && other != null && this != other

/** 同一镜像内的各个界面共用进度。保存任务归镜像，界面关闭时仍能完成提交。 */
class ConversationReadingProgressStore(
    val scope: ConversationScope,
    private val readCurrent: (suspend (String, () -> Boolean) -> ConversationReadingProgress?)?,
    private val writeCurrent: (suspend (String, ConversationReadingProgress, () -> Boolean) -> ConversationReadingProgress?)?,
    private val dispatcher: CoroutineDispatcher,
) : AutoCloseable {
    constructor(
        scope: ConversationScope,
        read: (suspend (String) -> ConversationReadingProgress?)? = null,
        write: (suspend (String, ConversationReadingProgress) -> ConversationReadingProgress?)? = null,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        scope = scope,
        readCurrent = if (read == null) null else { id, stillCurrent -> if (stillCurrent()) read(id) else null },
        writeCurrent = if (write == null) null else { id, progress, stillCurrent ->
            if (stillCurrent()) write(id, progress) else null
        },
        dispatcher = dispatcher,
    )

    private val lock = Any()
    private val writeScope = CoroutineScope(dispatcher + SupervisorJob())
    private val recent = LinkedHashMap<String, ConversationReadingProgress>(16, .75f, true)
    private val pending = linkedMapOf<String, PendingWrite>()
    private val invalidated = mutableSetOf<String>()
    private val loading = mutableMapOf<String, MutableSet<Any>>()
    private var closed = false
    private var collecting: WriteTask? = null
    private var latestWrite: WriteTask? = null

    private class PendingWrite(
        val progress: ConversationReadingProgress,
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
        val loadFromDisk = readCurrent ?: return cached(threadId)
        val request = synchronized(lock) {
            if (closed) return null
            currentProgress(threadId)?.let { return it }
            Any().also { loading.getOrPut(threadId, ::mutableSetOf).add(it) }
        }
        return try {
            val stillCurrent = { synchronized(lock) { isCurrentLoad(threadId, request) } }
            val saved = timelineLoadResult { withContext(dispatcher) { loadFromDisk(threadId, stillCurrent) } }
            // 读盘挂起期间可能已有界面提交新位置，不能用磁盘上的旧值覆盖它。
            synchronized(lock) { currentProgress(threadId) ?: finishLoad(threadId, request, saved) }
        } finally {
            synchronized(lock) { forgetLoad(threadId, request) }
        }
    }

    private fun isCurrentLoad(threadId: String, request: Any) = request in loading[threadId].orEmpty()

    private fun forgetLoad(threadId: String, request: Any) {
        val requests = loading[threadId] ?: return
        requests.remove(request)
        if (requests.isEmpty()) loading.remove(threadId)
    }

    private fun finishLoad(threadId: String, request: Any, saved: Result<ConversationReadingProgress?>): ConversationReadingProgress? {
        if (!isCurrentLoad(threadId, request)) return null
        return saved.getOrThrow()?.also {
            invalidated.remove(threadId)
            remember(threadId, it)
        }
    }

    /** 删除事务可能回滚，先丢弃内存位置，后续由磁盘确认能否恢复。 */
    fun invalidate(threadId: String) = synchronized(lock) {
        if (closed) return@synchronized
        invalidated.add(threadId)
        recent.remove(threadId)
        pending.remove(threadId)
        loading.remove(threadId)
        Unit
    }

    /** 已提交的新基线移除旧会话时，丢弃相关内存位置、排队写入和在途读取。 */
    fun retainConversations(ids: Set<String>) = synchronized(lock) {
        (recent.keys + pending.keys + loading.keys).filterNot(ids::contains).forEach(::invalidate)
    }

    internal fun record(
        threadId: String,
        progress: ConversationReadingProgress,
        flush: Boolean,
        entries: List<TimelineEntry>,
        onFailure: (Throwable) -> Unit,
    ) {
        val task = synchronized(lock) {
            if (closed) return
            // 作废已清理旧位置，待确认的新位置可以合并，读接口仍须等磁盘确认。
            val current = pending[threadId]?.progress ?: recent[threadId]
            val updated = progress.copy(
                marks = progress.marks.takeLast(READING_PROGRESS_MARK_LIMIT),
                thoughtMarks = progress.thoughtMarks.takeLast(READING_PROGRESS_MARK_LIMIT),
            )
                .retainingVerifiedSharedPrefixes(current, entries)
                .retainingNewerMarks(current)
            if (updated == current) return@synchronized if (flush) taskForFlush() else null
            val persist = writeCurrent
            if (persist == null) {
                invalidated.remove(threadId)
                remember(threadId, updated)
                return@synchronized null
            }
            if (threadId !in invalidated) remember(threadId, updated)
            pending[threadId] = PendingWrite(updated, onFailure)
            collecting ?: scheduleWrite(persist)
        }
        task?.start(flush)
    }

    internal fun requestFlush() = synchronized(lock) { taskForFlush() }?.start(flush = true)

    internal suspend fun flush() {
        var failure: Throwable? = null
        while (true) {
            val task = synchronized(lock) { taskForFlush() } ?: break
            task.start(flush = true)
            try {
                timelineLoadResult { task.completion.await() }.onFailure { if (failure == null) failure = it }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (synchronized(lock) { closed }) break
                throw cancelled
            }
        }
        failure?.let { throw it }
    }

    /** 镜像同步关闭或擦除时，作废所有尚未提交的位置。 */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            pending.clear()
            recent.clear()
            invalidated.clear()
            loading.clear()
            collecting = null
            latestWrite = null
        }
        writeScope.cancel()
    }

    private fun currentProgress(threadId: String) =
        if (closed || threadId in invalidated) null else pending[threadId]?.progress ?: recent[threadId]

    private fun remember(threadId: String, progress: ConversationReadingProgress) {
        recent[threadId] = progress
        if (recent.size > MAX_CACHED_CONVERSATIONS) recent.remove(recent.keys.first())
    }

    private fun taskForFlush(): WriteTask? =
        latestWrite?.takeUnless { it.completion.isCompleted } ?: writeCurrent?.takeIf { pending.isNotEmpty() }?.let(::scheduleWrite)

    private fun scheduleWrite(
        persist: suspend (String, ConversationReadingProgress, () -> Boolean) -> ConversationReadingProgress?,
    ): WriteTask {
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
        persist: suspend (String, ConversationReadingProgress, () -> Boolean) -> ConversationReadingProgress?,
    ) {
        var failure: Throwable? = null
        batch.forEach { (threadId, item) ->
            // 等候镜像事务时也可能失效，写入端须持有镜像锁再确认一次。
            val stillPending = { synchronized(lock) { pending[threadId] === item } }
            if (!stillPending()) return@forEach
            timelineLoadResult { persist(threadId, item.progress, stillPending) }
                .onSuccess { saved -> finishWrite(threadId, item, saved) }
                .onFailure { cause ->
                    if (!synchronized(lock) { removePending(threadId, item) }) return@onFailure
                    if (failure == null) failure = cause
                    item.onFailure(cause)
                }
        }
        failure?.let { throw it }
    }

    private fun finishWrite(threadId: String, item: PendingWrite, saved: ConversationReadingProgress?) {
        synchronized(lock) {
            if (!removePending(threadId, item)) return
            if (saved == null) invalidate(threadId) else {
                invalidated.remove(threadId)
                remember(threadId, saved)
            }
        }
    }

    private fun removePending(threadId: String, item: PendingWrite): Boolean {
        if (pending[threadId] !== item) return false
        pending.remove(threadId)
        return true
    }

    private companion object {
        const val MAX_CACHED_CONVERSATIONS = 64
        const val WRITE_INTERVAL_MILLIS = 500L
    }
}

internal fun WorkbenchSession.cachedReadingProgress(threadId: String): ConversationReadingProgress? =
    if (canReadReadingProgress(threadId)) readingProgress.cached(threadId) else null

internal suspend fun WorkbenchSession.loadReadingProgress(threadId: String): ConversationReadingProgress? {
    if (!canReadReadingProgress(threadId)) return null
    return timelineLoadResult { readingProgress.load(threadId) }
        .onFailure { if (canReadReadingProgress(threadId)) reportReadingProgressFailure(READING_PROGRESS_READ_FAILED, it) }
        .getOrElse { failure -> if (failure is LocalReadingProgressCorruptionException) null else throw failure }
        ?.takeIf { canReadReadingProgress(threadId) }
}

internal fun WorkbenchSession.recordReadingProgress(threadId: String, progress: ConversationReadingProgress, flush: Boolean) {
    if (!canReadReadingProgress(threadId)) return
    val snapshot = state.value
    // 切换会话时仍可提交旧会话已显示的位置，只使用同一会话的正文校验共享位置。
    val entries = (snapshot.displayedTimeline as? Loadable.Ready)?.value.takeIf { snapshot.activeThreadId == threadId }.orEmpty()
    readingProgress.record(threadId, progress, flush, entries) { failure ->
        workScope.launch {
            if (ownsReadingProgress(threadId)) reportReadingProgressFailure(READING_PROGRESS_WRITE_FAILED, failure)
        }
    }
}

private fun WorkbenchSession.canReadReadingProgress(threadId: String) =
    !retiring && ownsReadingProgress(threadId)

private fun WorkbenchSession.ownsReadingProgress(threadId: String) =
    !closed && threadId !in deletedThreads && readingProgress.scope == localConversationScope

internal fun WorkbenchSession.reportReadingProgressFailure(notice: String, failure: Throwable) {
    if (mutableState.value.notice != notice) {
        GatewayLog.w("OaiPersistence", "code=$notice result=failed kind=${failure.javaClass.simpleName}")
        mutableState.update { it.copy(notice = notice) }
    }
}
