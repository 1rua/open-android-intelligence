package com.openandroidintelligence.mobile

import android.util.Log
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemotePermissionNotConfirmed
import com.openandroidintelligence.conversation.data.remote.RemoteQuickControlUpdate
import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.conversation.data.remote.WorkspaceMetadata
import com.openandroidintelligence.conversation.data.remote.prewarmDraftPermission
import com.openandroidintelligence.conversation.data.remote.selectPermissionPreset
import com.openandroidintelligence.conversation.remote.AgentTeamSnapshot
import com.openandroidintelligence.conversation.remote.BackgroundJobLogState
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.remote.SessionTaskItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

/** 管理当前会话的快捷控制。上下文回调在锁内同步读取连接归属。 */
internal class RemoteQuickControlRuntime(
    private val scope: CoroutineScope,
    private val isDraft: () -> Boolean,
    private val cachedDraft: () -> WorkspaceMetadata?,
    private val currentThread: () -> String?,
    private val onlineRepository: () -> RemoteConversationRepository?,
    private val ownsConversation: (RemoteConversationRepository, String) -> Boolean,
    private val draftPermissionReadError: () -> String,
    private val errorCodeOf: (Throwable) -> String,
) {
    private val draftPermissionErrorCode = Regex("[A-Z][A-Z0-9_]{2,63}")
    private enum class Field { TASKS, TEAM, PERMISSION }

    private class Binding(
        val repo: RemoteConversationRepository,
        val conversationId: String,
        val nativeSessionId: String,
        val owner: Job,
        val worker: CoroutineScope,
    ) {
        val carrier get() = repo.carrier
        val observedFields = mutableSetOf<Field>()
        val carrierFields = mutableSetOf<Field>()
        var teamRevision = 0L
        // 外层事件区分尚无推送和服务端显式清空，绑定结束时一起丢弃。
        var pendingServerPermission: RemoteQuickControlUpdate.PermissionUpdated? = null

        fun accepts(field: Field, fromCarrier: Boolean): Boolean {
            if (!fromCarrier && field in carrierFields) return false
            if (fromCarrier) carrierFields += field
            observedFields += field
            return true
        }
    }

    private val lock = Any()
    private val mutableState = MutableStateFlow(SessionQuickControlState())
    val quickControlState: StateFlow<SessionQuickControlState> = mutableState.asStateFlow()
    private var binding: Binding? = null
    private var draftWarm: Job? = null
    private var jobLogObserver: Job? = null
    private var previewObserver: Job? = null
    fun refreshQuickControlBinding(threadId: String?) {
        val (previous, observer) = synchronized(lock) {
            // 迟到的控制器通知只能操作自己所属的会话。
            if (currentThread() != threadId) return
            val repo = onlineRepository()
            val existing = binding
            if (existing != null && existing.repo === repo && existing.conversationId == threadId) return
            val previous = resetBindingLocked()
            previous to bindLocked(repo, threadId)
        }
        previous?.cancel()
        observer?.start()
    }
    fun clearQuickControlBinding() {
        val previous = synchronized(lock) {
            resetBindingLocked().also { mutableState.value = SessionQuickControlState() }
        }
        previous?.cancel()
    }
    private fun resetBindingLocked(): Job? {
        val previous = binding?.owner ?: draftWarm
        draftWarm = null
        binding = null
        jobLogObserver = null
        previewObserver = null
        return previous
    }
    private fun bindLocked(repo: RemoteConversationRepository?, threadId: String?): Job? {
        if (threadId == null && isDraft()) return bindDraftLocked(repo)
        val nativeId = if (repo != null && threadId != null) decodeThreadId(threadId) else null
        if (repo == null || threadId == null || nativeId == null) {
            mutableState.value = SessionQuickControlState()
            return null
        }
        val owner = SupervisorJob(scope.coroutineContext[Job])
        val worker = CoroutineScope(scope.coroutineContext + owner)
        val next = Binding(repo, threadId, nativeId, owner, worker)
        binding = next
        mutableState.value = SessionQuickControlState(conversationId = threadId)
        return worker.launch(start = CoroutineStart.LAZY) { observeQuickControl(next) }
    }
    private fun bindDraftLocked(repo: RemoteConversationRepository?): Job? {
        showDraftPermission(repo?.metadata ?: cachedDraft())
        if (repo == null || repo.metadata.hasDraftPermissionDirectory) return null
        return scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { readDraftPermission(repo) }.also { draftWarm = it }
    }
    private fun showDraftPermission(metadata: WorkspaceMetadata?, error: String? = null) {
        val snapshot = SessionQuickControlSnapshot(permission = metadata?.draftPermission?.copy(error = error))
        mutableState.value = SessionQuickControlState(snapshot = snapshot, permissionError = error)
    }
    private suspend fun readDraftPermission(repo: RemoteConversationRepository) {
        val owner = currentCoroutineContext().job
        var error: String? = null
        handleRemoteFailure(onFailure = { failure ->
            // 日志保留脱敏分类，界面统一显示本地化说明。
            val code = errorCodeOf(failure).takeIf(draftPermissionErrorCode::matches) ?: "REMOTE_PERMISSION_READ_FAILED"
            Log.w("RemoteRuntime", "DRAFT_PERMISSION_READ_FAILED: $code")
            error = draftPermissionReadError()
        }) { repo.prewarmDraftPermission() }
        synchronized(lock) {
            if (draftWarm === owner && isDraft() && currentThread() == null && onlineRepository() === repo) {
                showDraftPermission(repo.metadata, error)
            }
        }
    }
    fun confirmDraftPermission(carrier: RemoteSessionCarrier, id: String, permission: SessionPermissionState) {
        synchronized(lock) {
            val active = activeBindingLocked() ?: return
            if (active.carrier !== carrier || active.conversationId != id) return
            val state = mutableState.value
            active.observedFields += Field.PERMISSION
            val updated = permission.withMissingOptions(state.snapshot.permission.reportedOptions)
            mutableState.value = state.copy(snapshot = state.snapshot.copy(permission = updated))
        }
    }
    private fun decodeThreadId(threadId: String): String? = try {
        RemoteLocalIds.decode(threadId)
    } catch (failure: IllegalArgumentException) {
        logFailure("QUICK_CONTROL_INVALID_THREAD_ID", failure)
        null
    }
    private fun ownsBindingLocked(candidate: Binding): Boolean =
        binding === candidate && ownsConversation(candidate.repo, candidate.conversationId)
    private fun activeBindingLocked(): Binding? = binding?.takeIf(::ownsBindingLocked)

    private fun update(candidate: Binding, transform: (SessionQuickControlState) -> SessionQuickControlState) {
        synchronized(lock) {
            if (!ownsBindingLocked(candidate)) return
            val previous = mutableState.value
            val next = transform(previous)
            val permission = next.snapshot.permission
            if (permission != previous.snapshot.permission && permission?.busy != true) {
                candidate.repo.metadata.rememberPermission(permission ?: SessionPermissionState(optionsReported = true))
            }
            mutableState.value = next
        }
    }

    private fun launchBound(action: suspend (Binding) -> Unit): Job {
        val job = synchronized(lock) {
            val active = activeBindingLocked() ?: return CompletableDeferred(Unit)
            active.worker.launch(start = CoroutineStart.LAZY) { action(active) }
        }
        job.start()
        return job
    }

    private suspend fun observeQuickControl(active: Binding): Unit = supervisorScope {
        launch { loadInitialSnapshot(active) }
        launch { observeProjection(active) }
        launch { observeCarrier(active) }
        if (SessionCapability.BACKGROUND_JOBS in active.carrier.capabilities) launch { observeJobs(active) }
    }

    private suspend fun loadInitialSnapshot(active: Binding) {
        var permissionResolved = false
        readQuickControl {
            val initial = active.carrier.readQuickControlSnapshot(active.nativeSessionId)
            // 只有明确不支持或拿到了目录，首次权限读取才算完成。
            permissionResolved = initial.permission?.let { !it.supported || it.optionsReported } == true
            update(active) { state ->
                val seen = active.observedFields
                val current = state.snapshot
                state.copy(snapshot = current.copy(
                    tasks = if (Field.TASKS in seen) current.tasks else initial.tasks,
                    agentTeam = if (Field.TEAM in seen) current.agentTeam else initial.agentTeam,
                    permission = if (Field.PERMISSION !in seen) initial.permission else current.permission
                        .withMissingOptions(initial.permission.reportedOptions).retainHarnessCurrent(active.carrier, initial.permission),
                ))
            }
        }
        if (!permissionResolved) loadLatePermissionOptions(active)
    }

    private suspend fun loadLatePermissionOptions(active: Binding) = readQuickControl {
        if (SessionCapability.PERMISSION_PRESETS !in active.carrier.capabilities) return@readQuickControl
        // 迁移提示或空投影没有声明权限服务，等到会话实际报告当前模式后再查目录。
        quickControlState.first { state ->
            state.conversationId == active.conversationId && state.snapshot.permission?.let {
                it.supported && it.currentPreset != null && !it.optionsReported
            } == true
        }
        if (!synchronized(lock) { ownsBindingLocked(active) }) return@readQuickControl
        val options = active.carrier.readPermissionOptions(active.nativeSessionId).takeIf { it.isNotEmpty() }
        update(active) { state ->
            state.copy(snapshot = state.snapshot.copy(permission = state.snapshot.permission.withMissingOptions(options)))
        }
    }

    // 目录回包只能补齐已确认支持的权限状态，不能覆盖当前模式或恢复已撤销的入口。
    private suspend fun observeProjection(active: Binding) {
        var previous = SessionQuickControlSnapshot()
        active.repo.projectedQuickControl(active.conversationId).collect { projected ->
            if (projected == previous) return@collect
            update(active) { state -> state.copy(snapshot = active.mergeProjection(state.snapshot, previous, projected)) }
            previous = projected
        }
    }

    private suspend fun observeCarrier(active: Binding) = readQuickControl {
        active.carrier.observeQuickControl(active.nativeSessionId).collect { event ->
            update(active) { state -> state.copy(snapshot = active.mergeCarrierUpdate(state.snapshot, event)) }
        }
    }

    private suspend fun observeJobs(active: Binding) = readQuickControl {
        active.carrier.observeBackgroundJobs(active.nativeSessionId).collect { jobs ->
            update(active) { it.withJobRows(jobs) }
        }
    }

    private fun Binding.mergeProjection(
        current: SessionQuickControlSnapshot,
        previous: SessionQuickControlSnapshot,
        projected: SessionQuickControlSnapshot,
    ): SessionQuickControlSnapshot = current.copy(
        tasks = if (projected.tasks == previous.tasks) current.tasks
        else mergeTasks(current.tasks, projected.tasks, fromCarrier = false),
        agentTeam = if (projected.agentTeam == previous.agentTeam) current.agentTeam
        else mergeTeam(current.agentTeam, projected.agentTeam, fromCarrier = false),
        permission = if (projected.permission == previous.permission) current.permission
        else mergePermission(current.permission, projected.permission, fromCarrier = false),
    )

    private fun Binding.mergeCarrierUpdate(
        current: SessionQuickControlSnapshot,
        event: RemoteQuickControlUpdate,
    ): SessionQuickControlSnapshot = when (event) {
        is RemoteQuickControlUpdate.TasksUpdated -> current.copy(tasks = mergeTasks(current.tasks, event.tasks, fromCarrier = true))
        is RemoteQuickControlUpdate.AgentTeamUpdated -> current.copy(agentTeam = mergeTeam(current.agentTeam, event.team, fromCarrier = true))
        is RemoteQuickControlUpdate.PermissionUpdated -> current.copy(permission = mergePermission(current.permission, event.permission, fromCarrier = true))
        is RemoteQuickControlUpdate.SnapshotUpdated -> mergeCarrierSnapshot(current, event.snapshot)
    }

    private fun Binding.mergeCarrierSnapshot(
        current: SessionQuickControlSnapshot,
        incoming: SessionQuickControlSnapshot,
    ): SessionQuickControlSnapshot = current.copy(
        tasks = mergeTasks(current.tasks, incoming.tasks, fromCarrier = true),
        // 流的基线可省略团队或权限，保留主动读取补齐的目录。
        agentTeam = incoming.agentTeam?.let { mergeTeam(current.agentTeam, it, fromCarrier = true) } ?: current.agentTeam,
        permission = incoming.permission?.let { mergePermission(current.permission, it, fromCarrier = true) } ?: current.permission,
    )

    private fun Binding.mergeTasks(
        current: List<SessionTaskItem>, incoming: List<SessionTaskItem>, fromCarrier: Boolean,
    ): List<SessionTaskItem> = if (accepts(Field.TASKS, fromCarrier)) incoming else current

    private fun Binding.mergeTeam(
        current: AgentTeamSnapshot?, incoming: AgentTeamSnapshot?, fromCarrier: Boolean,
    ): AgentTeamSnapshot? {
        if (!accepts(Field.TEAM, fromCarrier)) return current
        teamRevision++
        return incoming
    }

    private fun Binding.mergePermission(
        current: SessionPermissionState?, incoming: SessionPermissionState?, fromCarrier: Boolean,
    ): SessionPermissionState? {
        if (current?.supported == false && !fromCarrier && incoming?.supported == true) return current
        if (!accepts(Field.PERMISSION, fromCarrier)) return current
        if (!fromCarrier) carrier.rememberProjectedOptions(nativeSessionId, incoming)
        val pending = pendingServerPermission
        val previous = if (pending != null) pending.permission else current
        val merged = incoming.withMissingOptions(previous.reportedOptions).retainHarnessCurrent(carrier, previous)
        // 失败回调之后到达的状态只更新服务端事实，错误由下一次主动重试清除。
        if (current?.busy != true) return merged?.copy(error = merged.error ?: current?.error)
        pendingServerPermission = RemoteQuickControlUpdate.PermissionUpdated(merged)
        return current
    }
    fun followBackgroundJob(jobId: String): Job {
        val (previous, job) = synchronized(lock) {
            val active = activeBindingLocked() ?: return CompletableDeferred(Unit)
            val previous = jobLogObserver
            val next = active.worker.launch(start = CoroutineStart.LAZY) { observeJobLog(active, jobId) }
            jobLogObserver = next
            mutableState.value = mutableState.value.copy(activeJobLog = BackgroundJobLogState(jobId, loading = true))
            previous to next
        }
        previous?.cancel()
        job.start()
        return job
    }

    private suspend fun observeJobLog(active: Binding, jobId: String) {
        val observer = currentCoroutineContext().job
        handleRemoteFailure(onFailure = { failure ->
            updateJobLog(active, observer, jobId) { it.copy(loading = false, error = errorCodeOf(failure)) }
        }) {
            active.carrier.followBackgroundJob(active.nativeSessionId, jobId).collect { event ->
                updateJobLog(active, observer, jobId) { it.appendEvent(event) }
            }
            updateJobLog(active, observer, jobId) { it.copy(loading = false) }
        }
    }

    private fun updateJobLog(
        active: Binding, observer: Job, jobId: String, transform: (BackgroundJobLogState) -> BackgroundJobLogState,
    ) = update(active) { state ->
        val log = state.activeJobLog?.takeIf { it.jobId == jobId }
        if (jobLogObserver !== observer || log == null) state else state.copy(activeJobLog = transform(log))
    }

    fun stopFollowingBackgroundJob() {
        val previous = synchronized(lock) {
            val previous = jobLogObserver
            jobLogObserver = null
            mutableState.value = mutableState.value.copy(activeJobLog = null)
            previous
        }
        previous?.cancel()
    }

    fun clearJobError(jobId: String? = null) {
        synchronized(lock) {
            val state = mutableState.value
            val errors = if (jobId == null) emptyMap() else state.jobErrorsById - jobId
            mutableState.value = state.copy(jobError = errors.values.lastOrNull(), jobErrorsById = errors)
        }
    }

    fun killBackgroundJob(jobId: String): Job = launchBound { active ->
        if (!beginJobStop(active, jobId)) return@launchBound
        var error: String? = null
        try {
            handleRemoteFailure(onFailure = { error = errorCodeOf(it) }) {
                active.carrier.killBackgroundJob(active.nativeSessionId, jobId)
            }
        } finally {
            update(active) { it.finishJobStop(jobId, error) }
        }
    }

    private fun beginJobStop(active: Binding, jobId: String): Boolean = synchronized(lock) {
        val state = mutableState.value
        if (!ownsBindingLocked(active) || jobId in state.killingJobIds) return@synchronized false
        mutableState.value = state.copy(
            killingJobIds = state.killingJobIds + jobId, jobErrorsById = state.jobErrorsById - jobId, jobError = null,
        )
        true
    }

    fun setAgentTeamsEnabled(enabled: Boolean): Job = launchBound { active ->
        readQuickControl {
            active.carrier.setAgentTeamsEnabled(active.nativeSessionId, enabled)
            val revision = synchronized(lock) { active.teamRevision }
            val team = active.carrier.readQuickControlSnapshot(active.nativeSessionId).agentTeam
            update(active) { state ->
                if (revision != active.teamRevision) state else {
                    active.observedFields += Field.TEAM
                    state.copy(snapshot = state.snapshot.copy(agentTeam = team))
                }
            }
        }
    }

    fun selectPermissionPreset(preset: String): Job {
        synchronized(lock) {
            if (currentThread() == null && isDraft()) {
                val metadata = onlineRepository()?.metadata ?: cachedDraft() ?: return CompletableDeferred(Unit)
                metadata.selectDraftPermission(preset)
                showDraftPermission(metadata)
                return CompletableDeferred(Unit)
            }
        }
        return selectBoundPermission(preset)
    }

    private fun selectBoundPermission(preset: String): Job = launchBound { active ->
        if (!beginPermissionSelection(active, preset)) return@launchBound
        var readback: SessionPermissionState? = null
        var error: String? = null
        try {
            handleRemoteFailure(onFailure = {
                error = permissionFailureText(it, errorCodeOf(it))
                readback = (it as? RemotePermissionNotConfirmed)?.readback
            }) {
                readback = active.repo.selectPermissionPreset(active.conversationId, preset)
            }
        } finally {
            // 成功采用回执，失败或取消恢复最新推送，并保留切换期间补齐的目录。
            update(active) { state ->
                val pending = active.pendingServerPermission
                active.pendingServerPermission = null
                state.finishPermissionSelection(active.carrier, pending, readback, error)
            }
        }
    }

    private fun beginPermissionSelection(active: Binding, preset: String): Boolean = synchronized(lock) {
        if (!ownsBindingLocked(active)) return@synchronized false
        val state = mutableState.value
        val current = state.snapshot.permission ?: return@synchronized false
        if (current.busy || !current.supported || current.options.none { it.value == preset && !it.displayOnly }) return@synchronized false
        active.observedFields += Field.PERMISSION
        mutableState.value = state.copy(
            snapshot = state.snapshot.copy(permission = current.copy(busy = true, error = null)), permissionError = null,
        )
        true
    }

    fun openSubagentPreview(childSessionId: String): Job {
        val (previous, job) = synchronized(lock) {
            val active = activeBindingLocked() ?: return CompletableDeferred(Unit)
            val state = mutableState.value
            val previous = previewObserver
            val next = active.worker.launch(start = CoroutineStart.LAZY) { observePreview(active, childSessionId) }
            previewObserver = next
            val title = state.snapshot.agentTeam?.subagents?.firstOrNull { it.sessionId == childSessionId }?.title
            mutableState.value = state.copy(
                subagentPreviewId = childSessionId, subagentPreviewTitle = title ?: childSessionId,
                subagentPreviewLines = emptyList(), subagentPreviewLoading = true,
            )
            previous to next
        }
        previous?.cancel()
        job.start()
        return job
    }

    private suspend fun observePreview(active: Binding, childSessionId: String) {
        val observer = currentCoroutineContext().job
        val transcript = RemoteSubagentPreviewTranscript(childSessionId)
        val publish = { publishPreview(active, observer, childSessionId, transcript) }
        try {
            handleRemoteFailure(onFailure = { logFailure("SUBAGENT_PREVIEW_UNAVAILABLE", it) }) {
                val page = active.carrier.subagentHistory(active.nativeSessionId, childSessionId)
                page.records.forEach(transcript::accept)
                publish()
                active.carrier.followSubagent(active.nativeSessionId, childSessionId).collect { record ->
                    if (transcript.accept(record)) publish()
                }
            }
        } finally {
            publish()
        }
    }

    private fun publishPreview(active: Binding, observer: Job, childSessionId: String, transcript: RemoteSubagentPreviewTranscript) =
        update(active) { state ->
            if (previewObserver !== observer || state.subagentPreviewId != childSessionId) state
            else state.copy(subagentPreviewLines = transcript.lines(), subagentPreviewLoading = false)
        }

    fun closeSubagentPreview() {
        val previous = synchronized(lock) {
            val previous = previewObserver
            previewObserver = null
            mutableState.value = mutableState.value.copy(
                subagentPreviewId = null, subagentPreviewTitle = null,
                subagentPreviewLines = emptyList(), subagentPreviewLoading = false,
            )
            previous
        }
        previous?.cancel()
    }

    private suspend fun readQuickControl(action: suspend () -> Unit) =
        handleRemoteFailure(onFailure = { logFailure("QUICK_CONTROL_REQUEST_FAILED", it) }, action = action)

    private fun logFailure(operation: String, failure: Throwable) {
        Log.w("RemoteRuntime", "$operation: ${errorCodeOf(failure)}")
    }
}
