package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.AgentTeamMember
import com.openandroidintelligence.conversation.remote.AgentTeamMemberPhase
import com.openandroidintelligence.conversation.remote.AgentTeamSnapshot
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.remote.SessionTaskItem
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 每个会话独立合并已确认的快捷状态，历史回放不会覆盖实时字段。 */
internal class RemoteQuickControlProjection(private val nativeSessionId: String) {
    private val mutableSnapshot = MutableStateFlow(SessionQuickControlSnapshot())
    val snapshot: StateFlow<SessionQuickControlSnapshot> = mutableSnapshot.asStateFlow()
    private var hasHarnessTaskProjection = false
    private var hasLiveTasks = false
    private var hasLivePermission = false
    private var hasLiveHarnessTeam = false
    private val liveCodexMembers = mutableSetOf<String>()

    fun harnessSnapshot(values: JsonValue, historical: Boolean) {
        val parsed = parseHarnessQuickControl(values)
        val previous = mutableSnapshot.value
        val tasks = if (canApplyHarnessField(values.at("todos"), historical, hasLiveTasks)) {
            hasHarnessTaskProjection = true
            if (!historical) hasLiveTasks = true
            parsed.tasks
        } else previous.tasks
        val team = if (canApplyHarnessField(values.at("agentTeam"), historical, hasLiveHarnessTeam)) {
            if (!historical) hasLiveHarnessTeam = true
            parsed.agentTeam
        } else previous.agentTeam
        val permission = if (canApplyHarnessField(values.at("permissions"), historical, hasLivePermission)) {
            if (!historical) hasLivePermission = true
            parsed.permission?.withPreviousHarnessFields(previous.permission)
        } else previous.permission
        mutableSnapshot.value = previous.copy(tasks = tasks, agentTeam = team, permission = permission)
    }

    fun harnessReadback(permission: SessionPermissionState) {
        if (!permission.optionsReported && !permission.currentReported) return
        hasLivePermission = true
        val previous = mutableSnapshot.value
        mutableSnapshot.value = previous.copy(permission = permission.withPreviousHarnessFields(previous.permission))
    }

    fun harnessToolTodos(args: JsonValue, historical: Boolean) {
        if (!hasHarnessTaskProjection) args.array("todos")?.let { rows ->
            setTasks(parseHarnessTaskItems(JsonValue.JArray(rows)), historical)
        }
    }

    fun codexTasks(rows: List<JsonValue>, historical: Boolean) = setTasks(taskItems(rows, "step"), historical)

    fun acpTasks(params: JsonValue, historical: Boolean) {
        if (RemoteBodyVisibility.isHidden(params)) return
        val rows = params.array("entries") ?: params.array("todos") ?: params.array("items") ?: return
        setTasks(taskItems(rows, "content", "title", "label"), historical)
    }

    fun codexPermission(preset: String, historical: Boolean) {
        if (historical && hasLivePermission) return
        if (!historical) hasLivePermission = true
        mutableSnapshot.value = mutableSnapshot.value.copy(permission = codexPermissionState(preset))
    }

    fun codexTeam(item: JsonValue, historical: Boolean) {
        if (item.nonBlankText("senderThreadId")?.let { it != nativeSessionId } == true) return
        val snapshot = mutableSnapshot.value
        val members = mergeCodexTeamMembers(item, snapshot.agentTeam?.members.orEmpty(), historical)
        if (members.isNotEmpty()) {
            mutableSnapshot.value = snapshot.copy(agentTeam = AgentTeamSnapshot(members = members, readOnlyOnly = true))
        }
    }

    private fun mergeCodexTeamMembers(
        item: JsonValue,
        previous: List<AgentTeamMember>,
        historical: Boolean,
    ): List<AgentTeamMember> {
        val byId = previous.associateByTo(linkedMapOf(), AgentTeamMember::id)
        val states = (item.at("agentsStates") as? JsonValue.JObject)?.fields.orEmpty().toMap()
        val activityId = item.nonBlankText("agentThreadId")
        val receiverIds = item.array("receiverThreadIds").orEmpty().mapNotNull {
            it.stringValue()?.trim()?.takeIf(String::isNotEmpty)
        }
        val ids = (receiverIds + states.keys + listOfNotNull(activityId)).distinct()
        for (id in ids) {
            if (id.isBlank() || id == nativeSessionId || historical && id in liveCodexMembers) continue
            val activity = item.takeIf { id == activityId }
            byId[id] = mergeCodexMember(id, states[id], activity, byId[id])
            if (!historical) liveCodexMembers += id
        }
        return byId.values.toList()
    }

    private fun setTasks(tasks: List<SessionTaskItem>, historical: Boolean) {
        if (historical && hasLiveTasks) return
        if (!historical) hasLiveTasks = true
        mutableSnapshot.value = mutableSnapshot.value.copy(tasks = tasks)
    }
}

// 显式 null 可清空投影，字段缺失时沿用原值。
private fun canApplyHarnessField(value: JsonValue?, historical: Boolean, hasLiveValue: Boolean): Boolean =
    value != null && (!historical || !hasLiveValue)

private fun mergeCodexMember(
    id: String,
    state: JsonValue?,
    activity: JsonValue?,
    known: AgentTeamMember?,
): AgentTeamMember {
    val lifecycle = codexMemberLifecycle(codexMemberStatus(state, activity))
    return AgentTeamMember(
        id = id,
        name = activity?.nonBlankText("agentPath") ?: state?.nonBlankText("name") ?: known?.name ?: id,
        description = state?.nonBlankText("description") ?: known?.description,
        provider = state?.nonBlankText("provider") ?: known?.provider,
        phase = lifecycle?.first ?: known?.phase ?: AgentTeamMemberPhase.UNKNOWN,
        running = lifecycle?.second ?: known?.running ?: false,
        error = codexMemberError(lifecycle?.first, state, activity, known?.error),
    )
}

// 协作工具的完成状态描述的是调用本身，只有成员状态和该成员的活动可作为依据。
private fun codexMemberStatus(state: JsonValue?, activity: JsonValue?): String? =
    state?.nonBlankText("status") ?: activity?.nonBlankText("status")
        ?: activity?.at("kind")?.nonBlankText("type") ?: activity?.nonBlankText("kind")

private fun codexMemberError(
    phase: AgentTeamMemberPhase?,
    state: JsonValue?,
    activity: JsonValue?,
    previous: String?,
): String? = when (phase) {
    AgentTeamMemberPhase.FAILED -> state?.nonBlankText("message") ?: activity?.nonBlankText("error") ?: previous
    null -> previous
    else -> null
}

private fun taskItems(rows: List<JsonValue>, vararg contentKeys: String): List<SessionTaskItem> = rows.mapIndexedNotNull { index, row ->
    val content = contentKeys.firstNotNullOfOrNull(row::nonBlankText) ?: return@mapIndexedNotNull null
    val status = when (row.text("status")) {
        "inProgress", "in_progress", "running" -> SessionTaskStatus.IN_PROGRESS
        "completed", "done" -> SessionTaskStatus.COMPLETED
        else -> SessionTaskStatus.PENDING
    }
    SessionTaskItem(row.nonBlankText("id") ?: "$index:$content", content, status, row.nonBlankText("priority"))
}

private fun codexMemberLifecycle(status: String?): Pair<AgentTeamMemberPhase, Boolean>? = when (status) {
    "pendingInit", "provisioning", "spawned" -> AgentTeamMemberPhase.PROVISIONING to false
    "running", "inProgress", "in_progress", "active", "started" -> AgentTeamMemberPhase.ACTIVE to true
    "completed", "interrupted", "shutdown", "closed", "ended" -> AgentTeamMemberPhase.ACTIVE to false
    "errored", "error", "failed", "notFound" -> AgentTeamMemberPhase.FAILED to false
    else -> null
}

/** ACP 的计划与 Cursor 待办都是会话状态，允许在预加载阶段接收。 */
internal fun JsonValue.isAcpTaskUpdate(): Boolean = when (text("method")) {
    "cursor/update_todos" -> true
    "session/update" -> (at("params")?.let { it.at("update") ?: it })?.let { update ->
        (update.text("sessionUpdate") ?: update.text("type")) in setOf("plan", "cursor/update_todos")
    } == true
    else -> false
}
