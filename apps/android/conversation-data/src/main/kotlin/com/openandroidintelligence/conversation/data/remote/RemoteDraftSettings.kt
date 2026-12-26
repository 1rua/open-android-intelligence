package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationCreationDispatch
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 草稿的选择只随本次创建的真实会话移动。失败后重试复用该会话和未确认项。 */
class RemoteDraftSettings(private val storage: Storage? = null) {
    data class Selection(val model: RemoteModelSelection?, val permission: String?) {
        val complete get() = model == null && permission == null
    }

    interface Storage {
        suspend fun load(): Map<String, Selection>
        suspend fun save(records: Map<String, Selection>)
    }

    private class Pending(var selection: Selection) {
        val lock = Mutex()
    }

    private val journal = Mutex()
    private val pending = mutableMapOf<String, Pending>()
    // 点击回调只移交内存快照。实际创建前在原有写入锁下落盘，避免主线程访问加密存储。
    private val captured = mutableMapOf<String, DraftSelection>()
    private var loaded = storage == null

    /** 首次提交或改选时才读取加密记录。创建草稿页和切换工作区不做同步读写。 */
    private suspend fun lookup(id: String): Pending? = journal.withLock {
        if (!loaded) {
            storage?.let { records ->
                accessStorage { records.load() }.forEach { (key, choice) -> pending[key] = Pending(choice) }
            }
            loaded = true
        }
        pending[id]
    }

    private suspend fun commit(id: String, entry: Pending, next: Selection) = journal.withLock {
        // 只在提交本地快照时互斥，等待一个会话的远端确认不阻塞其他会话。
        if (storage != null) {
            val snapshot = pending.mapValues { it.value.selection }.toMutableMap()
            if (next.complete) snapshot.remove(id) else snapshot[id] = next
            accessStorage { storage.save(snapshot) }
        }
        entry.selection = next
        if (next.complete) pending.remove(id) else pending[id] = entry
    }

    // 手动改选和自动首发共用同一种可展示的本地错误，不能因记录不可读而继续按默认权限发送。
    private suspend fun <T> accessStorage(action: suspend () -> T): T =
        remoteOperation { action() }.getOrElse { cause ->
            throw RemoteSessionException("LOCAL_SAVE_FAILED").apply { initCause(cause) }
        }

    internal suspend fun bind(id: String, choice: DraftSelection?) {
        if (choice == null || choice.model == null && choice.permission == null) return
        val next = Selection(choice.model, choice.permission)
        val entry = lookup(id) ?: Pending(next)
        entry.lock.withLock { commit(id, entry, next) }
    }

    internal fun capture(metadata: WorkspaceMetadata, clientId: String) = synchronized(captured) {
        val key = "creation:$clientId"
        if (key !in captured) metadata.takeDraft(clientId)?.let { captured[key] = it.copy(creationId = clientId) }
    }

    internal fun snapshot(key: String) = synchronized(captured) { captured[key] }

    /** 失败路径仅补写缺失的专属记录，不能用当前页的预选覆盖已有快照。 */
    internal suspend fun retain(key: String, choice: DraftSelection) {
        if (lookup(key) != null) return
        val original = synchronized(captured) { captured.getOrPut(key) { choice.copy(creationId = key.removePrefix("creation:")) } }
        bind(key, original)
    }

    /** 创建号独占点击时的预选，迟到附件、离页重试和重连均不得混入当前页面的选择。 */
    internal suspend fun forCreation(key: String, reserved: DraftSelection?): DraftSelection {
        val prior = lookup(key)?.selection
        val id = key.removePrefix("creation:")
        if (prior != null) return DraftSelection(prior.model, prior.permission, creationId = id)
        snapshot(key)?.let {
            bind(key, it)
            return it
        }
        return reserved?.takeIf { it.creationId == null || it.creationId == id } ?: DraftSelection()
    }

    internal suspend fun completeCreation(id: String) {
        lookup(id)?.let { commit(id, it, Selection(null, null)) }
        synchronized(captured) { captured.remove(id) }
    }

    internal suspend fun <T> change(id: String, update: (Selection, T) -> Selection, operation: suspend () -> T): T {
        val entry = lookup(id) ?: return operation()
        return entry.lock.withLock {
            val result = operation()
            // 创建后立即手动改选时，以最新的确认结果为准。
            commit(id, entry, update(entry.selection, result))
            result
        }
    }

    internal suspend fun applyBeforePrompt(repo: RemoteConversationRepository, id: String, turn: PendingTurn) {
        remoteOperation {
            try {
                val entry = lookup(id) ?: return
                entry.lock.withLock { applySelection(repo, id, entry, turn) }
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                throw RemoteSessionException("RPC_TIMEOUT").apply { initCause(timeout) }
            }
        }.getOrElse { cause ->
            // 预选写入失败时正文一定尚未发出，保留原始错误供界面展示。
            val detail = cause.conversationFailure() ?: RemoteSessionException("LOCAL_SAVE_FAILED").conversationFailure()
            throw RemoteSessionException("REMOTE_SUBMISSION_NOT_SENT", detail, RemoteDeliveryOutcome.NOT_SENT)
                .apply { initCause(cause) }
        }
    }

    private suspend fun applySelection(repo: RemoteConversationRepository, id: String, entry: Pending, turn: PendingTurn) {
        entry.selection.model?.let { requested ->
            val confirmed = repo.writeDraftSetting(id, turn) { repo.selectModelInternal(id, requested) }
            if (confirmed.key != requested.key || requested.effortId != null && confirmed.effortId != requested.effortId) {
                throw RemoteSessionException("REMOTE_MODEL_NOT_CONFIRMED")
            }
            // Codex 仅校验模型，直至首个 turn/start 得到受理回执才算写入。
            if (repo.carrier !is CodexSessionCarrier) commit(id, entry, entry.selection.copy(model = null))
            repo.metadata.rememberModel(confirmed)
            repo.onDraftApplied(id, confirmed, null)
        }
        entry.selection.permission?.let { requested ->
            val confirmed = repo.writeDraftSetting(id, turn) { repo.confirmPermission(id, requested) }
            commit(id, entry, entry.selection.copy(permission = null))
            repo.onDraftApplied(id, null, confirmed)
        }
    }

    internal suspend fun confirmCodexTurn(id: String, sentModel: RemoteModelSelection?) {
        val entry = lookup(id) ?: return
        entry.lock.withLock {
            // 旧轮次受理前又改选时，旧回执不能消费下一次选择。
            if (sentModel == null || entry.selection.model != sentModel) return@withLock
            // 已有宿主受理凭据后，本地清理错误不能改判为发送失败。
            remoteOperation { commit(id, entry, entry.selection.copy(model = null)) }.onFailure {
                GatewayLog.w("RemoteDraftSettings", "stage=confirm kind=" + it.javaClass.simpleName)
            }
        }
    }
}

/** 准备会挂起等加载或前一个模型回执，传输认领时仍需复核同一提交和轮次。 */
private suspend fun <T> RemoteConversationRepository.writeDraftSetting(id: String, turn: PendingTurn, write: suspend () -> T): T {
    val target = projection(id)
    val turns = pending[id] ?: throw unsentPromptError(QUEUE_DISPATCH_DEFERRED)
    fun valid() = isCurrent() && !turn.cancelledBeforeDispatch &&
        synchronized(turns) { turns[turn.submission.key] === turn } && turn.ownsQueuedDispatch(target)
    currentCoroutineContext().ensureActive()
    if (!synchronized(target) { valid() }) throw unsentPromptError(QUEUE_DISPATCH_DEFERRED)
    return withContext(RemoteRpcSendGuard(target) { valid() }) { write() }
}

private suspend fun RemoteConversationRepository.confirmPermission(id: String, preset: String): SessionPermissionState {
    current()
    val confirmed = carrier.selectPermissionPreset(RemoteLocalIds.decode(id), preset)
    current()
    if (!confirmed.supported || confirmed.currentPreset != preset || confirmed.error != null) {
        throw RemoteSessionException("REMOTE_PERMISSION_NOT_CONFIRMED")
    }
    metadata.rememberPermission(confirmed)
    return confirmed
}

suspend fun RemoteConversationRepository.selectPermissionPreset(id: String, preset: String): SessionPermissionState =
    draftSettings.change(id, { choice, _ -> choice.copy(permission = null) }) { confirmPermission(id, preset) }

/** 区分目录尚未返回和确实没有会话，空工作区可走载体提供的无会话入口。 */
internal suspend fun RemoteConversationRepository.recentSession(): RemoteSessionRow? =
    firstSessionPage.filterNotNull().first().items.filterNot { it.archived }.maxByOrNull { it.updatedAt }

/** 只借用当前工作区列表确认过的会话，不打开时间线，也不借用其任务状态。 */
suspend fun RemoteConversationRepository.prewarmDraftModels() {
    if (metadata.draftModels != null) return
    val row = recentSession()
    current()
    if (metadata.draftModels != null) return
    val catalog = when {
        row != null -> modelCatalogInternal(RemoteLocalIds.encode(row.id))
        carrier is CodexSessionCarrier -> carrier.modelDirectory()
        carrier is HarnessSessionCarrier -> carrier.modelDirectory()
        else -> return
    }
    current()
    if (metadata.draftModels == null) metadata.rememberModels(catalog)
}

suspend fun RemoteConversationRepository.prewarmDraftPermission() {
    if (metadata.draftPermission != null) return
    val row = recentSession()
    current()
    if (metadata.draftPermission != null) return
    val permission = when {
        row != null -> carrier.readQuickControlSnapshot(row.id).permission
        carrier is CodexSessionCarrier -> codexPermissionState(null)
        carrier is HarnessSessionCarrier -> SessionPermissionState(options = carrier.fetchPermissionOptions(), supported = true)
        carrier is AcpSessionCarrier -> carrier.defaultPermissionOptions()
        else -> null
    }
    current()
    if (metadata.draftPermission == null) metadata.rememberPermission(permission)
}

/** 离页重试只读取原创建号。成功绑定到真实会话后才消费，超时或取消仍可按原号恢复。 */
internal suspend fun RemoteConversationRepository.createFromSavedSelection(clientConversationId: String): Conversation {
    current()
    val key = "creation:$clientConversationId"
    val choice = draftSettings.forCreation(key, null)
    val conversation = createNativeConversation(choice)
    draftSettings.completeCreation(key)
    return conversation
}

/** 首发一开始就冻结本页预选。工作台换页后由新代次独立接收编辑。 */
fun RemoteConversationRepository.reserveDraftCreation(
    onSelectionChanged: () -> Unit = {}, stillOwnsDraft: (() -> Boolean)? = null,
): ConversationCreationDispatch {
    val reserved = metadata.reserve()
    onSelectionChanged()
    return object : ConversationCreationDispatch {
        override suspend fun createConversation(
            scope: ConversationScope, clientConversationId: String, beforeDispatch: suspend () -> Unit,
        ): Conversation {
            val key = "creation:$clientConversationId"
            var dispatched = false
            var created = false
            // 读盘或保存可能先于 forCreation 返回而失败，清理时也要认准原稿。
            var choice = draftSettings.snapshot(key) ?: reserved
            return runCatching {
                current()
                choice = draftSettings.forCreation(key, reserved)
                beforeDispatch()
                dispatched = true
                val conversation = createNativeConversation(choice) { created = true }
                draftSettings.completeCreation(key)
                conversation
            }.onFailure { failure ->
                val unknown = dispatched && !created && !failure.creationRejected()
                val owned = stillOwnsDraft?.invoke() ?: !unknown
                val independent = choice.preserves(reserved)
                val id = if (unknown && !independent) clientConversationId else reserved.creationId
                val released = metadata.finish(reserved, independent || !created && owned, id)
                if (released && owned) onSelectionChanged()
                // 即使宿主明确拒绝，离页原稿也只能从创建号找回限制，不能按默认权限重试。
                if (!created && (unknown || !owned || !released)) draftSettings.retainCreation(key, choice, failure)
            }.onSuccess {
                metadata.finish(reserved, choice.preserves(reserved), reserved.creationId)
            }.getOrThrow()
        }
    }
}

/** 已有专属快照时，保留点击之后另外选入的模型或权限。 */
private fun DraftSelection.preserves(reserved: DraftSelection) =
    creationId != null && creationId != reserved.creationId && (reserved.model != null || reserved.permission != null)

/** 请求已派发后即使离页取消也要保存原限制，写入故障不能覆盖取消信号。 */
private suspend fun RemoteDraftSettings.retainCreation(key: String, choice: DraftSelection, failure: Throwable) {
    try {
        withContext(NonCancellable) { retain(key, choice) }
    } catch (saveFailure: RemoteSessionException) {
        if (failure !is CancellationException) throw saveFailure
        failure.addSuppressed(saveFailure)
    }
}

private fun Throwable.creationRejected(): Boolean = when (this) {
    is RemoteRpcException -> deliveryOutcome != RemoteDeliveryOutcome.UNKNOWN
    is RemoteSessionException -> deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT || deliveryOutcome == RemoteDeliveryOutcome.REJECTED
    else -> false
}
