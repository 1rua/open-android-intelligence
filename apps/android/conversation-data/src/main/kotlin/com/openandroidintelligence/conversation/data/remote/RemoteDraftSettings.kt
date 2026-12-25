package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationCreationDispatch
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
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

    internal suspend fun <T> change(id: String, update: (Selection, T) -> Selection, operation: suspend () -> T): T {
        val entry = lookup(id) ?: return operation()
        return entry.lock.withLock {
            val result = operation()
            // 创建后立即手动改选时，以最新的确认结果为准。
            commit(id, entry, update(entry.selection, result))
            result
        }
    }

    internal suspend fun applyBeforePrompt(repo: RemoteConversationRepository, id: String) {
        remoteOperation {
            try {
                val entry = lookup(id) ?: return
                entry.lock.withLock { applySelection(repo, id, entry) }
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

    private suspend fun applySelection(repo: RemoteConversationRepository, id: String, entry: Pending) {
        entry.selection.model?.let { requested ->
            val confirmed = repo.selectModelInternal(id, requested)
            if (confirmed.key != requested.key || requested.effortId != null && confirmed.effortId != requested.effortId) {
                throw RemoteSessionException("REMOTE_MODEL_NOT_CONFIRMED")
            }
            // Codex 仅校验模型，直至首个 turn/start 得到受理回执才算写入。
            if (repo.carrier !is CodexSessionCarrier) commit(id, entry, entry.selection.copy(model = null))
            repo.metadata.rememberModel(confirmed)
            repo.onDraftApplied(id, confirmed, null)
        }
        entry.selection.permission?.let { requested ->
            val confirmed = repo.confirmPermission(id, requested)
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

/** 首发开始时即认领选择。即便磁盘或上一份草稿仍在等待，后一次编辑也不会改写本次请求。 */
fun RemoteConversationRepository.reserveDraftCreation(stillOwnsDraft: () -> Boolean = { true }): ConversationCreationDispatch {
    val selection = metadata.reserve()
    return object : ConversationCreationDispatch {
        override suspend fun createConversation(
            scope: ConversationScope, clientConversationId: String, beforeDispatch: suspend () -> Unit,
        ): Conversation {
            var dispatched = false
            var created = false
            return runCatching {
                current()
                beforeDispatch()
                dispatched = true
                createNativeConversation(selection) { created = true }
            }.onFailure { failure ->
                // 已拿到会话或派发结果未知时，后续取消和落盘失败均不得回填预选。
                if (!created && (!dispatched || failure.creationRejected()) && stillOwnsDraft()) metadata.restore(selection)
            }.getOrThrow()
        }
    }
}

private fun Throwable.creationRejected(): Boolean = when (this) {
    is RemoteRpcException -> deliveryOutcome != RemoteDeliveryOutcome.UNKNOWN
    is RemoteSessionException -> deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT || deliveryOutcome == RemoteDeliveryOutcome.REJECTED
    else -> false
}
