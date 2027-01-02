package com.openandroidintelligence.conversation.remote

/** 会话任务当前所处的执行状态。 */
enum class SessionTaskStatus {
    PENDING,
    IN_PROGRESS,
    COMPLETED,
}

/** 会话中的一条任务项。 */
data class SessionTaskItem(
    val id: String,
    val content: String,
    val status: SessionTaskStatus,
    val priority: String? = null,
)

/** 后台任务的当前生命周期状态。 */
enum class BackgroundJobStatus {
    RUNNING,
    STOPPING,
    COMPLETED,
    KILLED,
    FAILED,
}

/** 后台任务日志的字节范围元数据。 */
data class BackgroundJobOutputMeta(
    val totalBytes: Long? = null,
    val earliestOffset: Long? = null,
)

/** 一个后台任务及宿主已确认的展示信息。 */
data class BackgroundJobItem(
    val id: String,
    val label: String,
    val kind: String? = null,
    val ownerSessionId: String? = null,
    val status: BackgroundJobStatus,
    val startedAtMillis: Long? = null,
    val finishedAtMillis: Long? = null,
    val progress: Float? = null,
    val detail: String? = null,
    val outputMeta: BackgroundJobOutputMeta? = null,
)

/** 后台任务日志的增量读取状态。 */
data class BackgroundJobLogState(
    val jobId: String,
    val content: String = "",
    val truncatedBefore: Boolean = false,
    val lossy: Boolean = false,
    val loading: Boolean = false,
    val nextOffset: Long = 0L,
    val error: String? = null,
)

/** Agent 团队成员当前所处的生命周期阶段。 */
enum class AgentTeamMemberPhase {
    PROVISIONING,
    ACTIVE,
    FAILED,
    UNKNOWN,
}

/** Agent 团队中的一个成员。 */
data class AgentTeamMember(
    val id: String,
    val name: String,
    val description: String? = null,
    val provider: String? = null,
    val phase: AgentTeamMemberPhase = AgentTeamMemberPhase.UNKNOWN,
    val running: Boolean = false,
    val error: String? = null,
)

/** Agent 团队中的一条任务。 */
data class AgentTeamTask(
    val id: String,
    val subject: String,
    val description: String? = null,
    val status: SessionTaskStatus,
    val ownerId: String? = null,
    val blockedBy: List<String> = emptyList(),
)

/** 当前会话可跳转的子 Agent 摘要。 */
data class SubagentSummary(
    val sessionId: String,
    val parentSessionId: String? = null,
    val title: String,
    val role: String? = null,
    val running: Boolean = false,
    val updatedAtMillis: Long? = null,
    val canFollow: Boolean = false,
)

/** 宿主已确认的 Agent 团队快照。 */
data class AgentTeamSnapshot(
    val teamId: String? = null,
    val enabled: Boolean? = null,
    val canToggle: Boolean = false,
    val failure: String? = null,
    val members: List<AgentTeamMember> = emptyList(),
    val tasks: List<AgentTeamTask> = emptyList(),
    val subagents: List<SubagentSummary> = emptyList(),
    val readOnlyOnly: Boolean = false,
)

/** 宿主提供的权限预设选项。 */
data class PermissionPresetOption(
    val value: String,
    val name: String,
    val description: String? = null,
    /** 非空时仅允许走原生模式通路，权限预设走各载体的预设通路。 */
    val nativeModeId: String? = null,
    /** 宿主只报告当前值、尚未提供可选目录时，仅供原会话显示。 */
    val displayOnly: Boolean = false,
)

/** 会话权限控制的当前状态。 */
data class SessionPermissionState(
    val currentPreset: String? = null,
    val options: List<PermissionPresetOption> = emptyList(),
    val busy: Boolean = false,
    val supported: Boolean = false,
    val error: String? = null,
    /** 区分宿主明确清空目录和只更新当前模式的增量。 */
    val optionsReported: Boolean = options.isNotEmpty(),
    /** 草稿未指定权限时由后端决定，显示值和可选目录分别取自宿主。 */
    val followBackendDefault: Boolean = false,
    /** 区分服务端尚未报告当前值和明确清空当前值。 */
    val currentReported: Boolean = currentPreset != null,
)

/** 会话快捷控制所需任务、后台任务、Agent 团队与权限状态的聚合快照。 */
data class SessionQuickControlSnapshot(
    val tasks: List<SessionTaskItem> = emptyList(),
    val jobs: List<BackgroundJobItem> = emptyList(),
    val agentTeam: AgentTeamSnapshot? = null,
    val permission: SessionPermissionState? = null,
)
