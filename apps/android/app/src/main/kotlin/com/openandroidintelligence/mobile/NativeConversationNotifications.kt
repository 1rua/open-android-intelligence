package com.openandroidintelligence.mobile

import android.content.Context
import android.content.SharedPreferences
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.openandroidintelligence.ui.resources.R as UiR

internal const val FINAL_RECONCILIATION_WINDOW = 120_000L
/** 进程内共享的公开助手消息投影，同时供系统气泡使用。 */
internal class NativeConversationNotifications(
    internal val context: Context,
    internal val scope: CoroutineScope,
    private val publish: (NativeConversationSession, Boolean) -> Unit,
    private val titleFor: (ReplyNotificationTarget) -> String? = { null },
    internal val now: () -> Long = System::currentTimeMillis,
    private val throttleMillis: Long = 750L,
    private val cancel: (ReplyNotificationTarget) -> Unit = {},
    internal val preferencesFor: (String, String) -> SharedPreferences = { profile, account -> replyCompletionPreferences(context, profile, account) },
    internal val metadataFlushMillis: Long = 750L,
    private val forget: (ReplyNotificationTarget) -> Unit = cancel,
) {
    private val _sessions = MutableStateFlow<List<NativeConversationSession>>(emptyList())
    val sessions = _sessions.asStateFlow()
    private val pending = mutableMapOf<ReplyNotificationTarget, Job>()
    private val lastPublished = mutableMapOf<ReplyNotificationTarget, Long>()
    private val observers = mutableMapOf<String, ReplyCompletionObserver>()
    internal val activeRounds = mutableMapOf<ReplyNotificationTarget, LinkedHashMap<String, NativeConversationStatus>>()
    internal data class RoundKey(val target: ReplyNotificationTarget, val generationId: String?)
    internal data class ReplySnapshot(val messageId: String, val text: String, val revision: Long, val occurredAt: Long, val completed: Boolean)
    internal val replies = mutableMapOf<RoundKey, ReplySnapshot>()
    internal val terminalRounds = mutableMapOf<RoundKey, NativeConversationStatus>()
    internal val recoveredRounds = mutableSetOf<RoundKey>()
    internal val userMessages = mutableMapOf<RoundKey, String>()
    internal val clientMessages = mutableMapOf<RoundKey, String>()
    internal val roundAliases = mutableMapOf<RoundKey, String>()
    internal val startedAt = mutableMapOf<RoundKey, Long>()
    internal val reconciliationPending = mutableSetOf<ReplyNotificationTarget>()
    internal val reconciliationDeadlines = mutableMapOf<ReplyNotificationTarget, Long>()
    private val reconciliationAttempts = mutableMapOf<ReplyNotificationTarget, Long>()
    internal val reconciliationAttemptCounts = mutableMapOf<ReplyNotificationTarget, Int>()
    private val reconciliationAttemptSequences = mutableMapOf<ReplyNotificationTarget, Long>()
    internal val reconciliationDueAt = mutableMapOf<ReplyNotificationTarget, Long>()
    internal val lastObservedAt = mutableMapOf<ReplyNotificationTarget, Long>()
    internal val forcedReconciliation = mutableSetOf<ReplyNotificationTarget>()
    private val sessionRevisions = mutableMapOf<ReplyNotificationTarget, Long>()
    private val pendingRevisions = mutableMapOf<ReplyNotificationTarget, Long>()
    private val deletedTargets = mutableSetOf<ReplyNotificationTarget>()
    private var revisionSequence = 0L
    private var reconciliationRequestEpoch = 0L
    internal class MetadataBatch(val preferences: SharedPreferences) {
        val changes = linkedMapOf<String, Long>()
        var flushJob: Job? = null
    }
    internal val metadata = mutableMapOf<String, MetadataBatch>()
    private val lastPrunedAt = mutableMapOf<String, Long>()
    private var activeProfile: String? = null
    private var activeAccount: String? = null
    private var deliveryOccurredAt: Long = 0L
    private var activeAcceptTarget: ReplyNotificationTarget? = null
    private var activeAcceptCompletedRound: String? = null

    @Synchronized fun bind(profileId: String, accountId: String) {
        if (activeProfile == profileId && activeAccount == accountId) return
        leave()
        activeProfile = profileId
        activeAccount = accountId
    }

    /** 暂时断连保留会话身份，恢复订阅后仍可处理新帧。 */
    @Synchronized fun disconnect() {
        disconnectMatching { true }
    }

    /** 仅将指定端点的运行中通知标记为断连，避免切换工作区或掉线时 Live Update 卡在虚假进行中。 */
    @Synchronized fun disconnectEndpoint(profileId: String, accountId: String, agentId: String?) {
        disconnectMatching { it.profileId == profileId && it.accountId == accountId && it.agentId == agentId }
    }

    private fun disconnectMatching(matches: (ReplyNotificationTarget) -> Boolean) {
        pending.entries.filter { matches(it.key) }.toList().forEach { (target, job) ->
            job.cancel()
            pending.remove(target)
            pendingRevisions.remove(target)
        }
        val interrupted = _sessions.value.filter {
            it.isRunning && it.status != NativeConversationStatus.DISCONNECTED && matches(it.target)
        }
        if (interrupted.isEmpty()) return
        val interruptedTargets = interrupted.map { it.target }.toSet()
        _sessions.value = _sessions.value.map {
            if (it.target in interruptedTargets) it.copy(status = NativeConversationStatus.DISCONNECTED) else it
        }
        interrupted.forEach {
            sessionRevisions[it.target] = ++revisionSequence
            reconciliationPending += it.target
            forcedReconciliation += it.target
            reconciliationDueAt[it.target] = now()
            publishNow(it.copy(status = NativeConversationStatus.DISCONNECTED), false)
        }
        reconciliationRequestEpoch++
    }

    /** 退出或切换账号时清理仍在运行的气泡。 */
    @Synchronized fun leave() {
        reconciliationRequestEpoch++
        pending.values.forEach(Job::cancel)
        pending.clear()
        pendingRevisions.clear()
        deletedTargets.clear()
        metadata.keys.toList().forEach(::flushMetadata)
        _sessions.value.filter { it.isRunning }.forEach { cancel(it.target) }
        _sessions.value = emptyList()
        activeRounds.clear()
        clearSessionData { true }
        lastPublished.clear()
        activeProfile = null
        activeAccount = null
    }

    @Synchronized fun eraseAccount(profileId: String, accountId: String) {
        reconciliationRequestEpoch++
        fun belongs(target: ReplyNotificationTarget) = target.profileId == profileId && target.accountId == accountId
        _sessions.value.filter { belongs(it.target) }.forEach {
            pending.remove(it.target)?.cancel()
            cancel(it.target)
        }
        _sessions.value = _sessions.value.filterNot { belongs(it.target) }
        activeRounds.keys.removeAll(::belongs)
        clearSessionData(::belongs)
        pendingRevisions.keys.removeAll(::belongs)
        deletedTargets.removeAll(::belongs)
        val key = "$profileId\u0000$accountId"
        observers.remove(key)
        metadata.remove(key)?.flushJob?.cancel()
        lastPrunedAt.remove(key)
    }

    private fun clearSessionData(remove: (ReplyNotificationTarget) -> Boolean) {
        replies.keys.removeAll { remove(it.target) }
        terminalRounds.keys.removeAll { remove(it.target) }
        recoveredRounds.removeAll { remove(it.target) }
        userMessages.keys.removeAll { remove(it.target) }
        clientMessages.keys.removeAll { remove(it.target) }
        roundAliases.keys.removeAll { remove(it.target) }
        startedAt.keys.removeAll { remove(it.target) }
        reconciliationPending.removeAll(remove)
        reconciliationDeadlines.keys.removeAll(remove)
        reconciliationAttempts.keys.removeAll(remove)
        reconciliationAttemptCounts.keys.removeAll(remove)
        reconciliationAttemptSequences.keys.removeAll(remove)
        reconciliationDueAt.keys.removeAll(remove)
        lastObservedAt.keys.removeAll(remove)
        forcedReconciliation.removeAll(remove)
        sessionRevisions.keys.removeAll(remove)
    }

    /** 授权或偏好恢复时只恢复运行中的任务。 */
    fun refreshActive() {
        val active = synchronized(this) {
            pending.values.forEach(Job::cancel)
            pending.clear()
            pendingRevisions.clear()
            _sessions.value.filter { it.isRunning && it.target.profileId == activeProfile && it.target.accountId == activeAccount }
                .onEach { lastPublished[it.target] = now() }
        }
        // 系统发布可能长时间挂起，不持有会话锁。期间退出、删除或收到终态时以最新状态为准。
        for (session in active) {
            if (_sessions.value.none { it === session }) continue
            publish(session, false)
            val latest = _sessions.value.firstOrNull { it.target == session.target }
            if (latest == null) cancel(session.target) else if (latest !== session) publish(latest, false)
        }
    }

    @Synchronized fun hasPendingReconciliation(): Boolean = _sessions.value.any { eligibleForReconciliation(it, now()) }

    @Synchronized fun requestReconciliation() {
        reconciliationRequestEpoch++
        _sessions.value.filter { it.isRunning || now() <= (reconciliationDeadlines[it.target] ?: 0L) }.forEach {
            forcedReconciliation += it.target
            reconciliationDueAt[it.target] = now()
        }
    }

    @Synchronized fun capturePresenceReconciliation(): NotificationPresenceReconciliationRequest? {
        val profile = activeProfile ?: return null
        val account = activeAccount ?: return null
        return NotificationPresenceReconciliationRequest(profile, account,
            _sessions.value.associate { it.target to (sessionRevisions[it.target] ?: 0L) })
    }

    /** 仅用经过认证、未过滤的完整会话列表移除缺失目标。 */
    @Synchronized fun retireMissingTargets(expected: NotificationPresenceReconciliationRequest?, page: ConversationPage) {
        if (!page.authoritative || page.nextCursor != null || expected == null ||
            activeProfile != expected.profileId || activeAccount != expected.accountId) return
        val allConversationIds = page.conversations.map { it.id.value }.toSet()
        expected.revisions.forEach { (target, revision) ->
            // 原生 Agent 会话的列表来自另一个 Agent，本轮列表不能为它们作证。
            if (target.agentId != null) return@forEach
            if (target.conversationId !in allConversationIds && sessionRevisions[target] == revision) retireTarget(target, now())
        }
    }

    private fun retireTarget(target: ReplyNotificationTarget, occurredAt: Long) {
        val preferences = preferencesFor(target.profileId, target.accountId)
        preferences.edit().putLong("realtime.deleted." + replyDigest(target.identityKey()), occurredAt)
            .commitOrLog("NativeConversationNotifications")
        deletedTargets += target
        pending.remove(target)?.cancel()
        pendingRevisions.remove(target)
        _sessions.value = _sessions.value.filterNot { it.target == target }
        activeRounds.remove(target)
        clearSessionData { it == target }
        lastPublished.remove(target)
        forget(target)
    }

    private fun eligibleForReconciliation(session: NativeConversationSession, time: Long): Boolean {
        if (time < (reconciliationDueAt[session.target] ?: 0L)) return false
        return if (session.isRunning) session.target in forcedReconciliation ||
            time - (lastObservedAt[session.target] ?: session.updatedAt) >= ACTIVE_RECONCILIATION_INTERVAL
        else session.target in reconciliationPending && time <= (reconciliationDeadlines[session.target] ?: 0L)
    }

    /** 轮流核对繁忙会话，每批限制请求数量。 */
    @Synchronized fun reconciliationRequests(agentId: String? = null): List<NotificationReconciliationRequest> {
        val currentTime = now()
        val candidates = _sessions.value
            .filter { (agentId == null || it.target.agentId == agentId) && eligibleForReconciliation(it, currentTime) }
            .sortedBy { reconciliationAttempts[it.target] ?: Long.MIN_VALUE }.take(8)
        return candidates.map { createReconciliationRequest(it, currentTime) }
    }

    /** 针对单个会话生成快照核对请求，避免影响其它待核对会话的重试计时。 */
    @Synchronized fun reconciliationRequestFor(target: ReplyNotificationTarget): NotificationReconciliationRequest? {
        val currentTime = now()
        val session = _sessions.value.firstOrNull { it.target == target } ?: return null
        if (!eligibleForReconciliation(session, currentTime)) return null
        return createReconciliationRequest(session, currentTime)
    }

    /** 在发起时间线远端快照读取前捕获当前会话围栏，不提前消耗重试配额。 */
    @Synchronized fun captureTimelineReconciliationFence(target: ReplyNotificationTarget): TimelineReconciliationFence? {
        val currentTime = now()
        val session = _sessions.value.firstOrNull { it.target == target } ?: return null
        if (!eligibleForReconciliation(session, currentTime)) return null
        return TimelineReconciliationFence(
            target = target,
            revision = sessionRevisions[target] ?: 0L,
            requestEpoch = reconciliationRequestEpoch,
            attemptSequence = reconciliationAttemptSequences[target] ?: 0L,
        )
    }

    /** 仅当远端读取期间会话修订、主动对账代际与该会话对账尝试序号均未推进时，才消费对账配额并应用快照。 */
    @Synchronized fun reconcileWithFence(
        fence: TimelineReconciliationFence,
        currentGeneration: Pair<String, String>?,
        messages: List<TimelineMessage>,
        activityKnown: Boolean = true,
    ): Boolean {
        if (reconciliationRequestEpoch != fence.requestEpoch) return false
        if ((sessionRevisions[fence.target] ?: 0L) != fence.revision) return false
        if ((reconciliationAttemptSequences[fence.target] ?: 0L) != fence.attemptSequence) return false
        val request = reconciliationRequestFor(fence.target) ?: return false
        if (request.revision != fence.revision) return false
        return reconcile(request, currentGeneration, messages, activityKnown = activityKnown)
    }

    private fun createReconciliationRequest(session: NativeConversationSession, currentTime: Long): NotificationReconciliationRequest {
        reconciliationAttempts[session.target] = currentTime
        reconciliationAttemptSequences[session.target] = (reconciliationAttemptSequences[session.target] ?: 0L) + 1L
        val attempt = reconciliationAttemptCounts[session.target] ?: 0
        reconciliationAttemptCounts[session.target] = (attempt + 1).coerceAtMost(4)
        reconciliationDueAt[session.target] = currentTime + if (session.isRunning) ACTIVE_RECONCILIATION_INTERVAL
            else (5_000L shl attempt.coerceAtMost(3)).coerceAtMost(30_000L)
        forcedReconciliation.remove(session.target)
        return NotificationReconciliationRequest(session, sessionRevisions[session.target] ?: 0L)
    }

    internal fun sanitizedTitleFor(target: ReplyNotificationTarget): String? =
        titleFor(target)?.let { ContextInjectionFilter.sanitizeSummaryText(it, maxLength = 80) }
            ?.takeIf { it.isNotBlank() }

    /** 成功读取快照后才允许结束任务，同时核对发起读取时的身份与修订。 */
    @Synchronized fun reconcile(
        expected: NotificationReconciliationRequest,
        currentGeneration: Pair<String, String>?,
        messages: List<TimelineMessage>,
        activityKnown: Boolean = true,
    ): Boolean {
        val before = expected.session
        val target = before.target
        if (activeProfile != target.profileId || activeAccount != target.accountId || target in deletedTargets || sessionRevisions[target] != expected.revision) return false
        val current = _sessions.value.firstOrNull { it.target == target } ?: return false
        if (current != before) return false
        reconcileSession(before, currentGeneration, messages, activityKnown)
        return true
    }

    @Synchronized fun accept(input: NativeNotificationInput) {
        val target = input.target
        val profileId = target.profileId
        val accountId = target.accountId
        if (activeProfile != profileId || activeAccount != accountId) return
        val occurredAt = input.occurredAt
        val decoded = input.event
        val preferences = preferencesFor(profileId, accountId)
        val observerKey = "$profileId\u0000$accountId"
        // 首帧可能是历史重放，先持久化启用时间。
        val observer = observers.getOrPut(observerKey) {
            ReplyCompletionObserver(preferences, profileId, accountId, ::complete, now)
        }
        val firstEnabled = preferences.getLong("first-enabled-at", 0L)
        if (occurredAt < now() - RETENTION || firstEnabled > 0L && occurredAt < firstEnabled - 300_000L) return
        val deletedKey = "realtime.deleted." + replyDigest(target.identityKey())
        if (input.kind == NativeNotificationKind.CONVERSATION_DELETED) {
            retireTarget(target, occurredAt)
            return
        }
        if (target in deletedTargets || preferences.contains(deletedKey)) return
        if (decoded is VerifiedConversationEvent.TitleUpdated) return applyTitle(target, decoded.newTitle)
        pruneRealtimeMetadata(preferences, observerKey)
        receive(input, preferences, observerKey, observer)
    }

    private fun applyTitle(target: ReplyNotificationTarget, raw: String) {
        _sessions.value.firstOrNull { it.target == target }?.let {
            val title = ContextInjectionFilter.sanitizeSummaryText(raw, maxLength = 80)
                .ifBlank { sessionTitle(target) }
            if (it.isRunning) update(it.copy(title = title), terminal = false)
            else _sessions.value = _sessions.value.map { session -> if (session.target == target) session.copy(title = title) else session }
        }
    }

    internal fun notifyCompletion(observer: ReplyCompletionObserver, input: NativeNotificationInput, deferred: NativeConversationSession?) {
        deliveryOccurredAt = input.occurredAt
        activeAcceptTarget = input.target
        activeAcceptCompletedRound = null
        try {
            observer.accept(input)
            if (deferred != null && activeAcceptCompletedRound == null) {
                publishTerminalSession(deferred)
            }
        } finally {
            activeAcceptTarget = null
            activeAcceptCompletedRound = null
        }
    }

    @Synchronized private fun complete(target: ReplyNotificationTarget, generationId: String) {
        if (activeProfile != target.profileId || activeAccount != target.accountId) return
        if (activeAcceptTarget == target) activeAcceptCompletedRound = generationId
        val recovered = RoundKey(target, generationId) in recoveredRounds
        val previous = _sessions.value.firstOrNull { it.target == target }
        val terminalAt = deliveryOccurredAt.takeIf { it > 0L } ?: now()
        terminalRounds[RoundKey(target, generationId)] = NativeConversationStatus.COMPLETED
        val currentTitle = sanitizedTitleFor(target)
            ?: previous?.title?.takeIf { it.isNotBlank() && it != context.getString(UiR.string.notif_conv_default_title) }
            ?: sessionTitle(target)
        val updatedAt = maxOf(previous?.updatedAt ?: 0L, terminalAt)
        val next = withRemainingRounds((previous ?: NativeConversationSession(target, generationId, currentTitle, NativeConversationStatus.COMPLETED, updatedAt = terminalAt))
            .copy(generationId = generationId, title = currentTitle, status = NativeConversationStatus.COMPLETED,
                latestReply = replies[RoundKey(target, generationId)]?.text.orEmpty(), lastOutcome = NativeConversationStatus.COMPLETED,
                updatedAt = updatedAt), updatedAt)
        update(next, terminal = !recovered, force = true)
    }

    internal fun finish(session: NativeConversationSession, durableKey: String?, alert: Boolean = true) {
        if (!persistTerminal(session, durableKey, alert)) return
        publishTerminalSession(session, alert)
    }

    internal fun persistTerminal(session: NativeConversationSession, durableKey: String?, alert: Boolean): Boolean {
        val preferences = preferencesFor(session.target.profileId, session.target.accountId)
        val key = durableKey ?: session.generationId?.let(::replyDigest)
        val recovered = terminalRounds[RoundKey(session.target, session.generationId)] == NativeConversationStatus.ENDED
        if (key != null && preferences.contains("realtime.terminal.$key") && !recovered) return false
        // 发布前先持久化事件去重记录与修订，防止进程恢复后重放旧帧。
        flushMetadata("${session.target.profileId}\u0000${session.target.accountId}")
        saveTerminalMarkers(preferences, session, key, alert)
        terminalRounds[RoundKey(session.target, session.generationId)] = session.status
        reconciliationPending += session.target
        reconciliationDeadlines[session.target] = now() + FINAL_RECONCILIATION_WINDOW
        reconciliationDueAt[session.target] = now()
        reconciliationAttemptCounts[session.target] = 0
        return true
    }

    private fun saveTerminalMarkers(preferences: SharedPreferences, session: NativeConversationSession, key: String?, alert: Boolean) {
        val aliasKeys = roundAliases.entries
            .filter { it.key.target == session.target && it.value == session.generationId }
            .mapNotNull { it.key.generationId }
        if (key != null || aliasKeys.isNotEmpty()) {
            val editor = preferences.edit()
            if (key != null) {
                editor.putLong("realtime.terminal.$key", session.updatedAt)
                if (alert) editor.putLong("done.$key", session.updatedAt)
            }
            aliasKeys.forEach { alias ->
                terminalRounds[RoundKey(session.target, alias)] = session.status
                durableKeyFor(session.target, alias)?.let { aliasDurable ->
                    editor.putLong("realtime.terminal.$aliasDurable", session.updatedAt)
                }
            }
            editor.commitOrLog("NativeConversationNotifications")
        }
    }

    private fun publishTerminalSession(session: NativeConversationSession, alert: Boolean = false) {
        val finalTitle = sanitizedTitleFor(session.target)
            ?: session.title.takeIf { it.isNotBlank() && it != context.getString(UiR.string.notif_conv_default_title) }
            ?: sessionTitle(session.target)
        update(withRemainingRounds(session.copy(title = finalTitle, lastOutcome = session.status), session.updatedAt),
            terminal = alert && RoundKey(session.target, session.generationId) !in recoveredRounds, force = true)
    }

    internal fun update(session: NativeConversationSession, terminal: Boolean, force: Boolean = false) {
        val ordered = (_sessions.value.filterNot { it.target == session.target } + session).sortedByDescending { it.updatedAt }
        val retainedTerminals = ordered.filterNot { it.isRunning }.take(32).toSet()
        _sessions.value = ordered.filter { it.isRunning || it in retainedTerminals }
        val retainedTargets = _sessions.value.map { it.target }.toSet()
        clearSessionData { it !in retainedTargets }
        val revision = ++revisionSequence
        sessionRevisions[session.target] = revision
        pending.remove(session.target)?.cancel()
        pendingRevisions.remove(session.target)
        val elapsed = (now() - (lastPublished[session.target] ?: 0L)).coerceAtLeast(0L)
        if (terminal || force || elapsed >= throttleMillis) publishNow(session, terminal)
        else {
            pendingRevisions[session.target] = revision
            pending[session.target] = scope.launch {
                delay((throttleMillis - elapsed).coerceAtLeast(1))
                synchronized(this@NativeConversationNotifications) {
                    // 取消可能与已经结束等待的协程并发发生。
                    if (pendingRevisions[session.target] != revision) return@synchronized
                    pending.remove(session.target)
                    pendingRevisions.remove(session.target)
                    if (activeProfile == session.target.profileId && activeAccount == session.target.accountId) {
                        _sessions.value.firstOrNull { it.target == session.target }?.let { publishNow(it, false) }
                    }
                }
            }
        }
    }

    private fun publishNow(session: NativeConversationSession, alert: Boolean) {
        lastPublished[session.target] = now()
        publish(session, alert)
    }

    internal fun flushMetadata(key: String) {
        val batch = metadata[key] ?: return
        batch.flushJob?.cancel()
        batch.flushJob = null
        if (batch.changes.isEmpty()) return
        val edit = batch.preferences.edit()
        batch.changes.forEach { (name, value) -> edit.putLong(name, value) }
        // 流式更新按间隔合并写入，终态回执统一持久化。
        edit.apply()
        batch.changes.clear()
    }

    private fun pruneRealtimeMetadata(preferences: SharedPreferences, key: String) {
        val currentTime = now()
        val previous = lastPrunedAt[key]
        if (previous != null && currentTime - previous < MAINTENANCE_INTERVAL) return
        lastPrunedAt[key] = currentTime
        val expired = preferences.all.filter { (name, value) ->
            (name.startsWith("realtime.event.") || name.startsWith("realtime.terminal.") || name.startsWith("realtime.revisionTime.")) &&
                value is Long && value < currentTime - RETENTION
        }.keys
        if (expired.isEmpty()) return
        val edit = preferences.edit()
        expired.forEach { name ->
            edit.remove(name)
            if (name.startsWith("realtime.revisionTime.")) edit.remove(name.replace("realtime.revisionTime.", "realtime.revision."))
        }
        edit.apply()
    }

    internal fun sessionTitle(target: ReplyNotificationTarget): String = sanitizedTitleFor(target)
        ?: context.getString(UiR.string.notif_conv_default_title)

    companion object {
        private const val ACTIVE_RECONCILIATION_INTERVAL = 15_000L
        private const val RETENTION = 7L * 24 * 60 * 60 * 1000
        private const val MAINTENANCE_INTERVAL = 30L * 60 * 1000

    }
}
