package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/** 区分目录尚未返回和确实没有会话，空工作区可走载体提供的无会话入口。 */
internal suspend fun RemoteConversationRepository.recentSession(): RemoteSessionRow? =
    firstSessionPage.filterNotNull().first().items.filterNot { it.archived }.maxByOrNull { it.updatedAt }

/** 新建页保持本地可编辑。首发与目录读取共用独立创建回执，列表或历史失败均不参与。 */
fun RemoteConversationRepository.prepareNewDraft() {
    if (SessionCapability.CREATE !in carrier.capabilities) return
    val request = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
        remoteOperation { createNativeDraft() }
    }
    if (metadata.prepare(PreparedDraft(request))) request.start() else request.cancel()
}

/** 连接代次变化只使设置缓存过期，不能把已建会话当作新草稿再次创建。 */
fun RemoteConversationRepository.restoreOpenDraft(previous: WorkspaceMetadata) {
    metadata.restoreDraftFrom(previous)
}

/** 旧连接取消了创建任务时，在线重试不能假定电脑没收到创建请求。 */
internal suspend fun PreparedDraft.awaitSession(): Result<RemoteSessionRow> =
    try {
        session.await()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        Result.failure(unconfirmedDraftCreation().apply { initCause(cancelled) })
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
    val catalog = when (val source = carrier) {
        is CodexSessionCarrier -> source.modelsForDraft(row)
        else -> source.models(row.id)
    }
    current()
    // 部分 ACP 适配器用 host-settings 表示未提供模型；没有匹配的真实选项时保持未选。
    val reported = catalog.selected?.takeIf { selected -> catalog.models.any { it.key == selected.key } }
    val current = reported?.let { selected ->
        val effort = selected.effortId ?: row.model?.takeIf { it.key == selected.key }?.effortId
        selected.copy(effortId = effort)
    } ?: row.model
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
    if (prepared.permission != null) return
    val permission = when (val source = carrier) {
        is HarnessSessionCarrier -> readPreparedHarnessPermission(source, row.id)
        else -> source.readQuickControlSnapshot(row.id).permission
    }
    current()
    prepared.permission = permission?.copy(options = permission.options.filterNot { it.displayOnly })
}

/** 预览目录不放入权限写入缓存。首发应用预选时仍由后端确认当时可用的权限。 */
private suspend fun readPreparedHarnessPermission(source: HarnessSessionCarrier, id: String): SessionPermissionState? {
    val reported = source.readSessionPermission(id)
    if (reported != null && (reported.optionsReported || !reported.supported)) return reported
    val options = source.fetchPermissionOptions()
    if (options.isEmpty()) return reported
    return (reported ?: SessionPermissionState(supported = true)).copy(options = options, optionsReported = true)
}
