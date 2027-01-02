package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/** 只在同一条认证连接内复用。退役后旧请求仍持有原条目，不能再写入下一代。 */
class WorkspaceMetadataCache {
    private val entries = mutableMapOf<EndpointKey, WorkspaceMetadata>()

    @Synchronized
    internal fun bind(key: EndpointKey, connection: RemoteRpcConnectionScope): WorkspaceMetadata {
        val cached = entries[key]
        if (cached?.connection == connection) return cached
        return WorkspaceMetadata(connection).also { entries[key] = it }
    }

    @Synchronized
    fun existing(key: EndpointKey, connection: RemoteRpcConnectionScope): WorkspaceMetadata? =
        entries[key]?.takeIf { it.connection == connection }

    @Synchronized
    fun clear() = entries.clear()
}

internal data class DraftSelection(
    val settings: RemoteDraftSettings.Selection = RemoteDraftSettings.Selection(null, null),
    val revision: Long = 0,
    val creating: Boolean = false,
    val creationId: String? = null,
    val preparation: PreparedDraft? = null,
) {
    val hasChoice get() = !settings.complete
}

/** 新建页与首发共同持有同一份创建请求，目录只属于本次宿主回执。 */
internal class PreparedDraft(val creation: DraftCreationRequest, private val previousPermission: SessionPermissionState? = null) {
    val session get() = creation.session
    @Volatile var models: RemoteModelCatalog? = null
    @Volatile var reportedPermission: SessionPermissionState? = null
    val permission get() = reportedPermission ?: previousPermission

    @OptIn(ExperimentalCoroutinesApi::class)
    fun wasRejected(): Boolean {
        if (!session.isCompleted || session.isCancelled) return creation.cancelledBeforeSend
        return session.getCompleted().exceptionOrNull()?.creationRejected() == true
    }
}

/** 工作区只共享目录与显式预选，不共享会话的运行状态、任务或团队。 */
class WorkspaceMetadata internal constructor(internal val connection: RemoteRpcConnectionScope) {
    private val commandState = MutableStateFlow<AgentCommandCatalog?>(null)
    internal val commands = commandState.asStateFlow()
    val draftCommands: AgentCommandCatalog? get() = commandState.value
    private val modelState = MutableStateFlow<RemoteModelCatalog?>(null)
    private val draftModelDirectory = MutableStateFlow<RemoteModelCatalog?>(null)
    private val permissionState = MutableStateFlow<SessionPermissionState?>(null)
    private val draft = MutableStateFlow(DraftSelection())

    internal fun rememberCommands(catalog: AgentCommandCatalog) {
        if (catalog.commands.isNotEmpty()) commandState.value = catalog
    }

    internal fun rememberModels(catalog: RemoteModelCatalog) {
        modelState.value = catalog.copy(selected = null, defaultEfforts = emptyMap())
    }

    /** 隔离历史只填补空目录，不能用迟到的旧会话覆盖已刷新的模型。 */
    internal fun fillDraftModels(catalog: RemoteModelCatalog) {
        if (catalog.models.isEmpty()) return
        modelState.update { current ->
            current?.takeIf { it.models.isNotEmpty() } ?: catalog.copy(selected = null, defaultEfforts = emptyMap())
        }
    }

    /** 同页重试命令可能补回之前缺失的模型。换页时由草稿预热任务取消等待。 */
    suspend fun awaitAvailableModels() {
        modelState.first { !it?.models.isNullOrEmpty() }
    }

    /** 独立的新会话目录可保留默认值供显示。预选仍只存于草稿。 */
    internal fun rememberDraftModels(catalog: RemoteModelCatalog) {
        draftModelDirectory.value = catalog
    }

    internal val cachedDraftModels: RemoteModelCatalog?
        get() = draftModelDirectory.value ?: modelState.value
    internal val preparation get() = draft.value.preparation
    val hasDraftModelDirectory: Boolean get() = preparation?.let { it.models != null } ?: (draftModelDirectory.value != null)

    /** 同一身份重新连线时沿用当前草稿的会话回执和手选，按新连接重读目录。 */
    internal fun restoreDraftFrom(previous: WorkspaceMetadata) {
        if (previous === this) return
        val old = previous.draft.value
        if (old.creating) return
        val prepared = old.preparation?.let { PreparedDraft(it.creation, it.permission) }
        draft.update { current ->
            if (current.hasChoice || current.creating || current.preparation != null || current.creationId != null) current
            else old.copy(revision = current.revision + 1, preparation = prepared)
        }
    }

    internal fun prepare(request: PreparedDraft): Boolean {
        while (true) {
            val selection = draft.value
            if (selection.creating || selection.creationId != null || selection.preparation?.creation?.cancelledBeforeSend == false) return false
            if (draft.compareAndSet(selection, selection.copy(preparation = request))) return true
        }
    }

    fun rememberPermission(permission: SessionPermissionState?) {
        if (permission == null || !permission.optionsReported) return
        if (!permission.supported || permission.options.isEmpty()) {
            permissionState.value = null
            return
        }
        // 仅显示在已有会话上的当前模式没有写入能力，不得进入草稿预选。
        val writable = permission.options.filterNot { it.displayOnly }
        permissionState.value = permission.copy(options = writable, busy = false, error = null)
    }

    // 已有会话的选择只属于原会话。草稿可复用全部目录，但不能把旧权限伪装成新会话的授权。
    val draftModels: RemoteModelCatalog?
        get() = draft.value.let { selection ->
            val prepared = selection.preparation
            val catalog = prepared?.models ?: cachedDraftModels?.let {
                if (prepared == null) it else it.copy(selected = null, defaultEfforts = emptyMap())
            }
            catalog?.copy(selected = selection.settings.model ?: catalog.selected)
        }

    val draftPermission: SessionPermissionState?
        get() = draft.value.let { selection ->
            // 旧宿主预设等待确认，不能把同名原生权限显示为已选中。
            val choice = selection.settings
            val permission = selection.preparation?.let { prepared ->
                prepared.permission ?: if (!prepared.session.isCompleted) permissionState.value else null
            } ?: permissionState.value.takeIf { selection.preparation == null }
            val preset = choice.permission ?: selection.preparation?.permission?.currentPreset
            permission?.copy(currentPreset = preset.takeUnless { choice.legacyAcpPreset }, busy = selection.creating,
                followBackendDefault = selection.preparation == null && choice.permission == null)
        }

    val hasDraftPermissionDirectory: Boolean
        get() = preparation?.let { it.reportedPermission != null } ?: (permissionState.value != null)

    val creatingDraft: Boolean get() = draft.value.creating

    /** 换目录复制文字之前，目标即使没有内容，也可能保留了独立的授权。 */
    val hasReservedDraft: Boolean get() = draft.value.let { it.creating || it.hasChoice || it.creationId != null }

    fun selectDraftModel(selection: RemoteModelSelection) {
        draft.update { if (it.creating) it else it.copy(settings = it.settings.copy(model = selection)) }
    }

    fun selectDraftPermission(preset: String) {
        if (draftPermission?.options?.none { it.value == preset && !it.displayOnly } != false) return
        draft.update {
            if (it.creating) it else it.copy(settings = RemoteDraftSettings.Selection(it.settings.model, preset))
        }
    }

    /** 进入草稿时即分代。切回未发送的草稿保留其选项，已派发的旧草稿不得迟到回填。 */
    fun enterDraft(discardPrevious: Boolean) {
        draft.update {
            if (discardPrevious || it.creating) DraftSelection(revision = it.revision + 1)
            // 工作台此时恢复同一份正文和附件，继续使用原会话。只有明确拒绝后才重新创建。
            else it.copy(revision = it.revision + 1, preparation = it.preparation?.takeUnless(PreparedDraft::wasRejected))
        }
    }

    /** 和预选修改、换页及创建共用同一份原子状态，正在创建的预选只能由原请求释放。 */
    internal fun takeDraft(clientId: String, requireOwner: Boolean): DraftSelection? {
        while (true) {
            val selection = draft.value
            // 已确认创建的会话只接受原页改选，取回旧稿不消费另一页的预选。
            val mustMatch = requireOwner || selection.creationId != null
            if (selection.creating || (mustMatch && selection.creationId != clientId)) return null
            val cleared = DraftSelection(revision = selection.revision + 1)
            if (draft.compareAndSet(selection, cleared)) return selection
        }
    }

    internal fun reserve(): DraftSelection {
        while (true) {
            val selection = draft.value
            check(!selection.creating) { "REMOTE_CREATION_IN_PROGRESS" }
            val reserved = selection.copy(creating = true, revision = selection.revision + 1)
            if (draft.compareAndSet(selection, reserved)) return reserved
        }
    }

    /** 旧创建结束时只释放自己的选择，下一页已经取得独立的代次。 */
    internal fun finish(reserved: DraftSelection, restore: DraftSelection?): Boolean {
        val next = restore?.copy(revision = reserved.revision, creating = false) ?: DraftSelection(revision = reserved.revision)
        return draft.compareAndSet(reserved, next)
    }
}
