package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map

/** 载体可在多个工作区共用，查询和订阅须在读取其会话缓存前核对当前工作区。 */
internal class RemoteRepositoryCommands(
    private val repository: RemoteConversationRepository,
    private val activeConversationId: () -> String?,
    private val announcements: StateFlow<Map<String, AgentCommandCatalog>>,
    private val contains: (String) -> Boolean,
) : AgentCommandCatalogRepository {
    private val carrier = repository.carrier
    private val lastCommands = mutableMapOf<String, AgentCommandCatalog>()

    override suspend fun get(gatewayId: String, languageCode: String) =
        get(gatewayId, languageCode, activeConversationId())

    override suspend fun get(gatewayId: String, languageCode: String, conversationId: String?): AgentCommandCatalog {
        repository.current()
        if (conversationId == null) return (carrier.commands(null) ?: RemoteCommandCatalog.empty).also { repository.current() }
        if (carrier is AcpSessionCarrier && !contains(conversationId)) return RemoteCommandCatalog.empty
        val fetched = carrier.commands(RemoteLocalIds.decode(conversationId)) ?: RemoteCommandCatalog.empty
        return merge(conversationId, fetched)
    }

    private fun merge(id: String, fetched: AgentCommandCatalog) = synchronized(lastCommands) {
        repository.current()
        val live = announcements.value[id] ?: RemoteCommandCatalog.empty
        if (carrier is AcpSessionCarrier) {
            // ACP 已按查询与历史分别保留最近非空快照，公告中的同名项优先。
            if (!contains(id)) return@synchronized RemoteCommandCatalog.empty
            return@synchronized RemoteCommandCatalog.merge(live, fetched)
        }
        // 旧宿主暂时没有目录时保留这个会话上一次可用的结果。
        if (fetched.commands.isNotEmpty()) lastCommands[id] = fetched
        RemoteCommandCatalog.merge(live, lastCommands[id] ?: fetched)
    }

    override fun observe(gatewayId: String, conversationId: String?): Flow<AgentCommandCatalog> {
        if (conversationId == null || !repository.isCurrent()) return emptyFlow()
        val live = announcements.map { it[conversationId] }.distinctUntilChanged()
        if (carrier !is AcpSessionCarrier) return live.filterNotNull()
        if (!contains(conversationId)) return emptyFlow()
        val nativeId = try {
            RemoteLocalIds.decode(conversationId)
        } catch (failure: IllegalArgumentException) {
            GatewayLog.protocolEvidence("command.catalog", mapOf("code" to "INVALID_SESSION", "exception" to failure.javaClass.simpleName))
            return emptyFlow()
        }
        // 主动查询、历史和公告均可能最后到达，订阅者须看到与直接读取一致的合并结果。
        return live.combine(carrier.observeCommands(nativeId)) { announcement, fetched ->
            RemoteCommandCatalog.merge(announcement ?: RemoteCommandCatalog.empty, fetched)
        }.filter { it.commands.isNotEmpty() && repository.isCurrent() && contains(conversationId) }.distinctUntilChanged()
    }

    fun clear() = synchronized(lastCommands) { lastCommands.clear() }
}
