package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    val model: RemoteModelSelection? = null,
    val permission: String? = null,
    val revision: Long = 0,
)

/** 工作区只共享目录与显式预选，不共享会话的运行状态、任务或团队。 */
class WorkspaceMetadata internal constructor(internal val connection: RemoteRpcConnectionScope) {
    private val commandState = MutableStateFlow<AgentCommandCatalog?>(null)
    internal val commands = commandState.asStateFlow()
    val draftCommands: AgentCommandCatalog? get() = commandState.value
    private val modelState = MutableStateFlow<RemoteModelCatalog?>(null)
    private val permissionState = MutableStateFlow<SessionPermissionState?>(null)
    private val draft = MutableStateFlow(DraftSelection())

    internal fun rememberCommands(catalog: AgentCommandCatalog) {
        if (catalog.commands.isNotEmpty()) commandState.value = catalog
    }

    internal fun rememberModels(catalog: RemoteModelCatalog) {
        if (catalog.models.isNotEmpty()) modelState.value = catalog
    }

    internal fun rememberModel(selection: RemoteModelSelection) {
        modelState.update { it?.copy(selected = selection) }
    }

    fun rememberPermission(permission: SessionPermissionState?) {
        if (permission == null || !permission.supported) return
        if (permission.options.isEmpty() && permission.currentPreset.isNullOrBlank()) return
        permissionState.value = permission.copy(busy = false, error = null)
    }

    // 已有会话的选择只属于原会话。草稿可复用全部目录，但不能把旧权限伪装成新会话的授权。
    val draftModels: RemoteModelCatalog?
        get() = modelState.value?.copy(selected = draft.value.model)

    val draftPermission: SessionPermissionState?
        get() = permissionState.value?.copy(currentPreset = draft.value.permission)

    fun selectDraftModel(selection: RemoteModelSelection) {
        draft.update { it.copy(model = selection) }
    }

    fun selectDraftPermission(preset: String) {
        if (draftPermission?.options?.none { it.value == preset } != false) return
        draft.update { it.copy(permission = preset) }
    }

    /** 进入草稿时即分代。切回未发送的草稿保留其选项，已派发的旧草稿不得迟到回填。 */
    fun enterDraft(discardPrevious: Boolean) {
        draft.update {
            if (discardPrevious) DraftSelection(revision = it.revision + 1)
            else it.copy(revision = it.revision + 1)
        }
    }

    internal fun reserve(): DraftSelection {
        while (true) {
            val selection = draft.value
            if (draft.compareAndSet(selection, DraftSelection(revision = selection.revision + 1))) return selection
        }
    }

    internal fun restore(selection: DraftSelection) {
        // 旧创建失败只能恢复自己的空槽，不覆盖下一份草稿。
        val next = selection.revision + 1
        draft.compareAndSet(DraftSelection(revision = next), selection.copy(revision = next))
    }
}
