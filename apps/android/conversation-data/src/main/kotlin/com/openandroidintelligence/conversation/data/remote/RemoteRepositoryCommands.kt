package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.AgentCommandResult
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.conversation.ports.CommandTrigger
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.SkillAvailability
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 载体可在多个工作区共用，查询和订阅须在读取其会话缓存前核对当前工作区。 */
internal class RemoteRepositoryCommands(
    private val repository: RemoteConversationRepository,
    private val activeConversationId: () -> String?,
    private val announcements: StateFlow<Map<String, AgentCommandCatalog>>,
    private val contains: (String) -> Boolean,
) : AgentCommandCatalogRepository {
    private val carrier = repository.carrier
    private val metadata = repository.metadata
    private val lastCommands = mutableMapOf<String, AgentCommandCatalog>()
    private class DraftLookup(val thread: String?)
    @Volatile private var codexLookup: DraftLookup? = null
    private val draftHistoryLock = Mutex()
    private var draftHistory: Pair<String, JsonValue>? = null
    private var emptyDraftCommandRow: String? = null
    private var emptyDraftModelRow: String? = null

    override fun handlesCommand(text: String) = carrier is CodexSessionCarrier && isCodexCommand(text)
    override fun commandMatcher(): (String) -> Boolean = if (carrier is CodexSessionCarrier) ::isCodexCommand else { _ -> false }

    override fun commandError(text: String): String? {
        if (carrier !is CodexSessionCarrier || !isCodexCommand(text)) return null
        if (codexCommandName(text) !in carrier.commandNames()) return "COMMAND_UNSUPPORTED"
        return codexArgumentError(text)
    }

    // 工作台和助理共享读取结果，写操作只接受发起界面仍然选中的会话。
    fun forSurface(selected: () -> String?) = object : AgentCommandCatalogRepository by this {
        override suspend fun get(gatewayId: String, languageCode: String) = get(gatewayId, languageCode, selected())
        override suspend fun execute(conversationId: String, text: String) = executeFor(conversationId, text, selected)
    }

    override suspend fun execute(conversationId: String, text: String) = executeFor(conversationId, text, activeConversationId)

    private suspend fun executeFor(conversationId: String, text: String, selected: () -> String?): AgentCommandResult {
        repository.current()
        if (carrier !is CodexSessionCarrier || codexCommandName(text) !in carrier.commandNames()) {
            throw RemoteSessionException("COMMAND_UNSUPPORTED", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
        }
        return try {
            carrier.executeCodexCommand(repository, RemoteLocalIds.decode(conversationId), text) { selected() == conversationId }
        } catch (failure: RemoteSessionException) {
            // 准备阶段的拒绝不能说明命令本身不可用。
            if (failure.deliveryOutcome != RemoteDeliveryOutcome.NOT_SENT) {
                carrier.rememberUnsupported(codexCommandName(text), failure.code)
            }
            throw failure
        }
    }

    override suspend fun get(gatewayId: String, languageCode: String) =
        get(gatewayId, languageCode, activeConversationId())

    override suspend fun get(gatewayId: String, languageCode: String, conversationId: String?): AgentCommandCatalog {
        repository.current()
        if (conversationId == null) return draftCatalog()
        if (carrier is CodexSessionCarrier) {
            if (!contains(conversationId)) return RemoteCommandCatalog.empty
            val thread = RemoteLocalIds.decode(conversationId)
            return codexDirectory(carrier, thread)
        }
        if (carrier is AcpSessionCarrier && !contains(conversationId)) return RemoteCommandCatalog.empty
        val fetched = carrier.commands(RemoteLocalIds.decode(conversationId)) ?: RemoteCommandCatalog.empty
        return merge(conversationId, fetched).also(metadata::rememberCommands)
    }

    override suspend fun forInput(gatewayId: String, languageCode: String, conversationId: String?): AgentCommandCatalog {
        if (conversationId == null) {
            repository.current()
            return draftCatalog(retrySlash = SessionCapability.SLASH_COMMANDS in carrier.capabilities)
        }
        val first = get(gatewayId, languageCode, conversationId)
        // 已有技能不能证明服务端已提供斜杠命令，两种触发词分别匹配。
        if (carrier !is AcpSessionCarrier || first.hasSlash()) return first
        // 只允许加载前台选中的会话。空白草稿、后台预热和列表中的其他行都不能抢占会话所有权。
        fun selected() = repository.isCurrent() && repository.selectedForCommands(conversationId)
        if (!selected()) return first
        val nativeId = RemoteLocalIds.decode(conversationId)
        if (!carrier.prepareCommands(nativeId, ::selected) || !selected()) return first
        return get(gatewayId, languageCode, conversationId)
    }

    private fun AgentCommandCatalog.hasSlash() = commands.any { it.trigger == CommandTrigger.SLASH }

    private suspend fun codexDirectory(codex: CodexSessionCarrier, thread: String?): AgentCommandCatalog {
        val catalog = codex.commands(thread)
        repository.current()
        if (thread != null && codex.belongsToDirectory(thread, repository.workspace.path)) {
            metadata.rememberCommands(catalog)
        }
        return catalog
    }

    private fun codexDraftThread(codex: CodexSessionCarrier, page: RemoteSessionPage? = repository.firstSessionPage.value) =
        page?.items.orEmpty().filter {
            !it.archived && codex.belongsToDirectory(it.id, repository.workspace.path)
        }.maxByOrNull { it.updatedAt }?.id

    private suspend fun codexDraft(codex: CodexSessionCarrier): AgentCommandCatalog {
        val page = repository.firstSessionPage.value
        val lookup = DraftLookup(codexDraftThread(codex, page))
        codexLookup = lookup
        if (page != null || "/skills" !in codex.commandNames()) return codexDirectory(codex, lookup.thread)
        // 工作台首次同步尚无结果时允许独立重试，只读首页，不能替换工作台正在同步的快照。
        val fetched = remoteOperation { codex.sessions(repository.workspace, PageRequest()) }.getOrElse { failure ->
            repository.current()
            val code = failure.conversationFailure()?.code ?: throw failure
            return codex.commands(null).copy(skillAvailability = SkillAvailability.FAILED, skillFailure = code)
        }
        repository.current()
        val thread = codexDraftThread(codex, repository.firstSessionPage.value ?: fetched)
        return codexDirectory(codex, thread)
    }

    private suspend fun draftCatalog(retrySlash: Boolean = false): AgentCommandCatalog {
        if (carrier is CodexSessionCarrier) return codexDraft(carrier)
        val cached = metadata.commands.value
        if (cached != null && (!retrySlash || cached.hasSlash())) return cached
        // 工作台异步读取目录。让出点击调用栈，同时将失败交给发起读取的草稿展示和重试。
        yield()
        val row = repository.recentSession()
        repository.current()
        // 草稿只有技能时允许显式补查。期间收到的工作区新公告始终优先。
        metadata.commands.value?.takeUnless { it === cached }?.let { return it }
        if (row != null && !repository.canPrewarmDraft()) return cached ?: RemoteCommandCatalog.empty
        val fetched = readDraftCommands(row, cached)
        repository.current()
        metadata.commands.value?.takeUnless { it === cached }?.let { return it }
        metadata.rememberCommands(fetched)
        return fetched
    }

    private suspend fun readDraftCommands(row: RemoteSessionRow?, cached: AgentCommandCatalog?): AgentCommandCatalog = when {
        carrier is AcpSessionCarrier -> readAcpDraftCommands(row, cached)
        row != null -> merge(RemoteLocalIds.encode(row.id), carrier.commands(row.id) ?: RemoteCommandCatalog.empty)
        else -> carrier.commands(null) ?: RemoteCommandCatalog.empty
    }

    private suspend fun readAcpDraftCommands(row: RemoteSessionRow?, cached: AgentCommandCatalog?): AgentCommandCatalog =
        withAcpDraftHistory(row, refreshEmptyCommands = true) { history ->
            val catalog = RemoteCommandCatalog.decodeIfPresent(history) ?: RemoteCommandCatalog.empty
            if (emptyDraftCommandRow == row?.id && row != null) refreshMissingModels(history)
            emptyDraftCommandRow = row?.id?.takeUnless { catalog.hasSlash() }
            RemoteCommandCatalog.withPreviousSkills(catalog, cached, history)
        } ?: cached ?: RemoteCommandCatalog.empty

    internal suspend fun readAcpDraftModels(row: RemoteSessionRow?) {
        withAcpDraftHistory(row, refreshEmptyModels = true) { history ->
            fillMissingModels(history)
            emptyDraftModelRow = row?.id?.takeIf { metadata.cachedDraftModels?.models.isNullOrEmpty() }
        }
    }

    private fun fillMissingModels(history: JsonValue) {
        if (!metadata.cachedDraftModels?.models.isNullOrEmpty()) return
        val models = history.at("models") as? JsonValue.JObject ?: return
        val directory = models.fields.filterNot { (name, _) -> name == "current" || name == "default" }
        // ACP 历史中的默认强度可能只是旧会话值，草稿仅借用可选项。
        metadata.fillDraftModels(parseModelCatalog(JsonValue.JObject(directory)).copy(defaultEfforts = emptyMap()))
    }

    private fun refreshMissingModels(history: JsonValue) {
        try {
            fillMissingModels(history)
        } catch (failure: RemoteSessionException) {
            // 附带的模型格式错误不能挡住有效命令，模型面板仍可独立重试。
            GatewayLog.protocolEvidence("draft.models", mapOf("code" to failure.code))
        }
    }

    private fun shouldRefreshHistory(id: String, commands: Boolean, models: Boolean) =
        (commands && emptyDraftCommandRow == id) || (models && emptyDraftModelRow == id)

    /** 同一工作区的三个草稿控件共用隔离历史响应。目录首次为空时，下次读取仍可重试。 */
    internal suspend fun <T> withAcpDraftHistory(
        row: RemoteSessionRow?, refreshEmptyCommands: Boolean = false, refreshEmptyModels: Boolean = false,
        read: suspend (JsonValue) -> T,
    ): T? {
        val acp = carrier as? AcpSessionCarrier ?: return null
        if (row == null) return null
        return draftHistoryLock.withLock {
            repository.current()
            if (!repository.canPrewarmDraft() || !contains(RemoteLocalIds.encode(row.id))) return@withLock null
            val refresh = shouldRefreshHistory(row.id, refreshEmptyCommands, refreshEmptyModels)
            val history = draftHistory?.takeIf { it.first == row.id && !refresh }?.second
                ?: acp.draftHistoryMetadata(repository.workspace, row.id)
            repository.current()
            if (!repository.canPrewarmDraft()) return@withLock null
            draftHistory = null
            read(history).also { draftHistory = row.id to history }
        }
    }

    /** 历史和实时公告可在没有会话观察者时到达。按同一会话合并后再复用。 */
    fun rememberAcpCommands(id: String) {
        if (carrier !is AcpSessionCarrier || !contains(id) || !repository.isCurrent()) return
        val live = announcements.value[id] ?: RemoteCommandCatalog.empty
        val fetched = carrier.cachedCommands(RemoteLocalIds.decode(id)) ?: RemoteCommandCatalog.empty
        metadata.rememberCommands(RemoteCommandCatalog.merge(live, fetched))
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

    // 草稿可能早于会话首页。绑定完成后按目录补读，旧页的结果不投递给新目标。
    private fun observeCodexDraft(codex: CodexSessionCarrier) = flow {
        repository.firstSessionPage.filterNotNull().map { codexDraftThread(codex) }
            .distinctUntilChanged().collect { thread ->
                // 首次查询负责当前页，订阅只补读换页后变化的参考会话。
                val before = codexLookup ?: return@collect
                if (before.thread == thread || !repository.canPrewarmDraft()) return@collect
                val lookup = DraftLookup(thread)
                codexLookup = lookup
                val catalog = codexDirectory(codex, thread)
                if (codexLookup === lookup && repository.canPrewarmDraft() && codexDraftThread(codex) == thread) emit(catalog)
            }
    }

    private fun observeDraft() = when (carrier) {
        is CodexSessionCarrier -> observeCodexDraft(carrier)
        else -> metadata.commands.filterNotNull().filter { repository.isCurrent() }
    }

    override fun observe(gatewayId: String, conversationId: String?): Flow<AgentCommandCatalog> {
        if (!repository.isCurrent()) return emptyFlow()
        if (conversationId == null) return observeDraft()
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
