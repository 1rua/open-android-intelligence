package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository.CodexModelRequests
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository.CodexCatalogSnapshot

internal suspend fun RemoteConversationRepository.modelCatalogInternal(sessionId: String): RemoteModelCatalog {
    current()
    val nativeId = RemoteLocalIds.decode(sessionId)
    if (carrier.backend != "codex") return carrier.models(nativeId).also { current() }
    val requests = codexModelRequests.computeIfAbsent(sessionId) { CodexModelRequests() }
    val request = synchronized(requests) { (++requests.sequence).also { requests.latestCatalogRequest = it } }
    val catalog = carrier.models(nativeId)
    return synchronized(requests) {
        current()
        rememberCatalog(requests, request, catalog)
        val selected = models[sessionId] ?: return@synchronized catalog
        // 最新刷新可调整比它更早发起的点选，回执顺序不能改变该优先级。
        val canUpdateSelection = request == requests.latestCatalogRequest && requests.appliedSelection < request
        val available = catalog.availableCodexSelection(selected)
        if (canUpdateSelection) {
            if (available == null) models.remove(sessionId) else models[sessionId] = available
        }
        if (available == null) catalog else catalog.copy(selected = if (canUpdateSelection) available else selected)
    }
}

private fun RemoteConversationRepository.rememberCatalog(requests: CodexModelRequests, request: Long, catalog: RemoteModelCatalog) {
    if (request > (requests.latestCompletedCatalog?.request ?: 0L)) {
        requests.latestCompletedCatalog = CodexCatalogSnapshot(request, catalog)
    }
}

internal suspend fun RemoteConversationRepository.selectModelInternal(sessionId: String, selection: RemoteModelSelection): RemoteModelSelection {
    current()
    val nativeId = RemoteLocalIds.decode(sessionId)
    if (carrier.backend != "codex") {
        val confirmed = carrier.selectModel(nativeId, selection)
        current()
        // 原生 DSH 由 Host 保存会话模型，其他后端继续使用各自的发送参数。
        if (carrier.backend != "harness") models[sessionId] = confirmed
        return confirmed
    }
    val requests = codexModelRequests.computeIfAbsent(sessionId) { CodexModelRequests() }
    val request = synchronized(requests) { ++requests.sequence }
    val validated = carrier.selectModel(nativeId, selection)
    return synchronized(requests) {
        current()
        if (request > requests.appliedSelection) {
            // 点选的线程校验可能比更新的目录回执更晚返回。
            val completed = requests.latestCompletedCatalog
            val available = if (completed != null && completed.request > request) {
                completed.catalog.availableCodexSelection(validated) ?: throw RemoteSessionException("REMOTE_MODEL_UNAVAILABLE")
            } else validated
            models[sessionId] = available
            requests.appliedSelection = request
        }
        models[sessionId] ?: validated
    }
}

internal fun parseSelection(value: JsonValue): RemoteModelSelection = RemoteModelSelection(
    ModelKey(value.requiredText("model"), value.text("provider")), value.text("reasoningEffort"))

internal fun JsonValue?.harnessSelectionOrNull(): RemoteModelSelection? {
    val provider = this?.text("provider")?.takeIf { it.isNotBlank() } ?: return null
    val model = text("model")?.takeIf { it.isNotBlank() } ?: return null
    return RemoteModelSelection(ModelKey(model, provider), text("reasoningEffort"))
}

internal fun parseModelCatalog(value: JsonValue): RemoteModelCatalog {
    val efforts = linkedMapOf<ModelKey, List<ReasoningEffortOption>>()
    val defaultEfforts = linkedMapOf<ModelKey, String>()
    val models = value.requiredArray("groups").flatMap { group ->
        group.requiredArray("models").map { model ->
            val key = ModelKey(model.requiredText("id"), group.requiredText("id"))
            val reasoning = model.at("reasoning")
            val options = reasoning?.array("efforts")?.map { effort ->
                ReasoningEffortOption(effort.requiredText("id"), effort.text("name") ?: effort.requiredText("id"))
            }.orEmpty()
            efforts[key] = options
            reasoning?.nonBlankText("defaultEffort")?.takeIf { id -> options.any { it.id == id } }
                ?.let { defaultEfforts[key] = it }
            SessionModelOption(key, model.text("name") ?: key.modelId, group.nonBlankText("name"))
        }
    }
    // 宿主可将未选模型明确置空，空值不应遮挡默认模型或使整个目录失效。
    val selected = listOfNotNull(value.at("current"), value.at("default")).firstOrNull { it != JsonValue.JNull }
    return RemoteModelCatalog(models, efforts, selected?.let(::parseSelection), defaultEfforts)
}
