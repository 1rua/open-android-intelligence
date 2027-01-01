package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** 区分目录尚未返回和确实没有会话，空工作区可走载体提供的无会话入口。 */
internal suspend fun RemoteConversationRepository.recentSession(): RemoteSessionRow? =
    firstSessionPage.filterNotNull().first().items.filterNot { it.archived }.maxByOrNull { it.updatedAt }

/** 新建页保持本地可编辑。首发与目录读取共用独立创建回执，列表或历史失败均不参与。 */
fun RemoteConversationRepository.prepareNewDraft() {
    if (!carrier.requiresSessionForDraftOptions || SessionCapability.CREATE !in carrier.capabilities) return
    val request = PreparedDraft(DraftCreationRequest(this))
    if (metadata.prepare(request)) request.session.start() else request.session.cancel()
}

/** 已取得发送权的请求可能仍在路上。排队期间撤销的请求才可以在新连接上重新发起。 */
internal class DraftCreationRequest(repo: RemoteConversationRepository) {
    @Volatile private var claimed = false
    @Volatile var confirmed: RemoteSessionRow? = null
        private set

    val session = repo.scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
        remoteOperation {
            if (repo.carrier.channel.guardsTransportSend) {
                val guard = RemoteRpcSendGuard(this@DraftCreationRequest, onClaimed = { claimed = true }, isCurrent = repo::isCurrent)
                withContext(guard) { repo.createNativeDraft { confirmed = it } }
            } else {
                // 直接调用的载体没有异步认领回调，交给载体后按已派发处理。
                claimed = true
                repo.createNativeDraft { confirmed = it }
            }
        }
    }

    val cancelledBeforeSend get() = session.isCompleted && session.isCancelled && !claimed
}

/** 连接代次变化只使设置缓存过期，不能把已建会话当作新草稿再次创建。 */
fun RemoteConversationRepository.restoreOpenDraft(previous: WorkspaceMetadata) {
    metadata.restoreDraftFrom(previous)
    val draft = metadata.preparation ?: return
    if (draft.creation.cancelledBeforeSend) return prepareNewDraft()
    val row = draft.creation.confirmed ?: return
    (carrier as? AcpSessionCarrier)?.restoreOpenDraft(row.id)
    val permission = draft.permission ?: return
    if (carrier is AcpSessionCarrier) carrier.restoreDraftPermission(row.id, permission)
}

/** 旧连接取消了创建任务时，在线重试不能假定电脑没收到创建请求。 */
internal suspend fun PreparedDraft.awaitSession(): Result<RemoteSessionRow> =
    try {
        session.await()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        val row = creation.confirmed
        when {
            row != null -> Result.success(row)
            creation.cancelledBeforeSend -> Result.failure(
                RemoteSessionException("CONNECTION_REPLACED", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT).apply { initCause(cancelled) },
            )
            else -> Result.failure(unconfirmedDraftCreation().apply { initCause(cancelled) })
        }
    }

/** 已有专属快照时，保留点击之后另外选入的模型或权限。 */
internal fun DraftSelection.preserves(reserved: DraftSelection) =
    creationId != null && creationId != reserved.creationId && reserved.hasChoice

internal suspend fun DraftSelection.completePreparation(): DraftSelection {
    val source = preparation ?: return this
    if (settings.preparedSession != null) return this
    return copy(settings = settings.withPreparedOutcome(source.awaitSession()))
}

internal fun Throwable.creationRejected(): Boolean = when (this) {
    is RemoteRpcException -> deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT || definitelyRejected(deliveryOutcome, conversationFailure())
    is RemoteSessionException -> deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT || definitelyRejected(deliveryOutcome, failure)
    else -> false
}

// 明确拒绝可以解除临时标记，超时或断线则继续保留原创建号。
internal fun RemoteDraftSettings.Selection.withPreparedOutcome(receipt: Result<RemoteSessionRow>?): RemoteDraftSettings.Selection {
    if (preparedSession != null || receipt == null) return this
    return receipt.fold(
        onSuccess = { copy(preparedSession = it, preparedOutcomeUnknown = false) },
        onFailure = { copy(preparedOutcomeUnknown = !it.creationRejected()) },
    )
}

internal fun unconfirmedDraftCreation() =
    RemoteSessionException("OUTCOME_UNKNOWN", deliveryOutcome = RemoteDeliveryOutcome.UNKNOWN)

/** 新建失败与目录缺失分开呈现。旧页晚到的失败不能覆盖新草稿。 */
suspend fun RemoteConversationRepository.draftCreationFailure(): Throwable? {
    val request = metadata.preparation ?: return null
    val failure = request.awaitSession().exceptionOrNull()
    return failure.takeIf { metadata.preparation === request && isCurrent() }
}

/** 优先读取独立的新会话默认。现有会话只提供草稿可复用的目录。 */
suspend fun RemoteConversationRepository.prewarmDraftModels() {
    val prepared = metadata.preparation
    if (prepared != null) return prewarmPreparedModels(prepared)
    if (metadata.hasDraftModelDirectory) return
    if (carrier is AcpSessionCarrier) return prewarmAcpDraftModels()
    val catalog = when (carrier) {
        is CodexSessionCarrier -> carrier.modelDirectory()
        is HarnessSessionCarrier -> carrier.modelDirectory()
        // 其余后端只提供会话目录。可复用选项，丢弃已有会话的当前模型。
        else -> metadata.cachedDraftModels ?: recentSession()?.let {
            modelCatalogInternal(RemoteLocalIds.encode(it.id))
        }?.copy(selected = null) ?: return
    }
    current()
    metadata.rememberDraftModels(catalog)
}

private suspend fun RemoteConversationRepository.prewarmPreparedModels(prepared: PreparedDraft) {
    val row = prepared.awaitSession().getOrNull() ?: return
    current()
    if (prepared.models != null) return
    val catalog = carrier.models(row.id)
    current()
    // 部分 ACP 适配器用 host-settings 表示未提供模型；没有匹配的真实选项时保持未选。
    val reported = listOfNotNull(catalog.selected, row.model).firstOrNull { selected -> catalog.models.any { it.key == selected.key } }
    val current = reported?.let { selected ->
        val effort = selected.effortId ?: row.model?.takeIf { it.key == selected.key }?.effortId
        selected.copy(effortId = effort)
    }
    prepared.models = catalog.copy(selected = current)
}

private suspend fun RemoteConversationRepository.prewarmAcpDraftModels() {
    if (!metadata.cachedDraftModels?.models.isNullOrEmpty()) return
    commands.readAcpDraftModels(recentSession())
}

suspend fun RemoteConversationRepository.prewarmDraftPermission() {
    val prepared = metadata.preparation
    if (prepared != null) return prewarmPreparedPermission(prepared)
    if (metadata.draftPermission != null) return
    val row = recentSession()
    current()
    if (metadata.draftPermission != null) return
    val permission = when {
        carrier is AcpSessionCarrier -> commands.withAcpDraftHistory(row) { carrier.draftHistoryPermission(it) }
        row != null -> carrier.readQuickControlSnapshot(row.id).permission
        else -> null
    }
    current()
    if (metadata.draftPermission != null) return
    if (permission == null && carrier is HarnessSessionCarrier) fillHarnessPermissionDirectory(carrier)
    else metadata.rememberPermission(permission)
}

/** 旧会话缺少权限投影时补读公开目录，显式空目录仍然生效。 */
private suspend fun RemoteConversationRepository.fillHarnessPermissionDirectory(source: HarnessSessionCarrier) {
    val options = source.fetchPermissionOptions()
    current()
    if (metadata.draftPermission == null) metadata.rememberPermission(SessionPermissionState(options = options, supported = true))
}

private suspend fun RemoteConversationRepository.prewarmPreparedPermission(prepared: PreparedDraft) {
    val row = prepared.awaitSession().getOrNull() ?: return
    current()
    if (prepared.reportedPermission != null) return
    val permission = carrier.readQuickControlSnapshot(row.id).permission
    current()
    prepared.reportedPermission = permission?.copy(options = permission.options.filterNot { it.displayOnly })
}
