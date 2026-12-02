package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.AgentTeamMember
import com.openandroidintelligence.conversation.remote.AgentTeamMemberPhase
import com.openandroidintelligence.conversation.remote.AgentTeamSnapshot
import com.openandroidintelligence.conversation.remote.AgentTeamTask
import com.openandroidintelligence.conversation.remote.BackgroundJobItem
import com.openandroidintelligence.conversation.remote.BackgroundJobOutputMeta
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.remote.SessionTaskItem
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.gateway.schema.JsonValue
import java.time.Instant

/** 解析宿主投影和工具入参共用的待办数组。 */
internal fun parseHarnessTaskItems(value: JsonValue?): List<SessionTaskItem> =
    (value as? JsonValue.JArray)?.items.orEmpty().mapIndexedNotNull { index, row ->
        val content = row.text("content") ?: return@mapIndexedNotNull null
        val status = harnessTaskStatus(row.text("status")) ?: return@mapIndexedNotNull null
        SessionTaskItem(row.nonBlankText("id") ?: "$index:$content", content, status, row.text("priority"))
    }

/** 解析 Session V3 的投影值对象，供控制流和会话时间线使用。 */
internal fun parseHarnessQuickControl(values: JsonValue?): SessionQuickControlSnapshot = SessionQuickControlSnapshot(
    tasks = parseHarnessTaskItems(values?.at("todos")),
    agentTeam = parseHarnessAgentTeam(values?.at("agentTeam")),
    permission = parseHarnessPermission(values?.at("permissions")),
)

internal fun parseHarnessPermission(value: JsonValue?): SessionPermissionState? {
    val row = value as? JsonValue.JObject ?: return null
    return SessionPermissionState(row.nonBlankText("currentValue"), parseHarnessPermissionOptions(row), supported = true)
}

internal fun parseHarnessPermissionOptions(value: JsonValue): List<PermissionPresetOption> =
    value.array("options").orEmpty().mapNotNull { row ->
        val id = row.nonBlankText("value")?.takeUnless { it == "custom" } ?: return@mapNotNull null
        PermissionPresetOption(id, row.nonBlankText("name") ?: id, row.text("description"))
    }

internal fun parseHarnessAgentTeam(value: JsonValue?): AgentTeamSnapshot? {
    val row = value as? JsonValue.JObject ?: return null
    return AgentTeamSnapshot(
        teamId = row.nonBlankText("id"),
        enabled = row.flag("enabled"),
        canToggle = true,
        failure = row.text("failure"),
        members = row.array("members").orEmpty().mapNotNull { member ->
            val id = member.nonBlankText("id") ?: return@mapNotNull null
            AgentTeamMember(
                id = id,
                name = member.nonBlankText("name") ?: id,
                description = member.text("description"),
                provider = member.text("provider"),
                phase = when (member.text("phase")) {
                    "provisioning" -> AgentTeamMemberPhase.PROVISIONING
                    "active" -> AgentTeamMemberPhase.ACTIVE
                    "failed" -> AgentTeamMemberPhase.FAILED
                    else -> AgentTeamMemberPhase.UNKNOWN
                },
                error = member.text("error"),
            )
        },
        tasks = row.array("tasks").orEmpty().mapNotNull { task ->
            val id = task.nonBlankText("id") ?: return@mapNotNull null
            val subject = task.text("subject") ?: return@mapNotNull null
            val status = harnessTaskStatus(task.text("status")) ?: return@mapNotNull null
            AgentTeamTask(id, subject, task.text("description"), status, task.text("ownerId"),
                task.array("blockedBy").orEmpty().mapNotNull { it.stringValue() })
        },
        readOnlyOnly = false,
    )
}

private fun harnessTaskStatus(status: String?): SessionTaskStatus? = when (status) {
    "pending" -> SessionTaskStatus.PENDING
    "in_progress" -> SessionTaskStatus.IN_PROGRESS
    "completed" -> SessionTaskStatus.COMPLETED
    else -> null
}

internal fun parseHarnessBackgroundJob(row: JsonValue, sessionId: String): BackgroundJobItem? {
    val owner = row.at("owner")
    if (owner != null && owner != JsonValue.JNull && owner.stringValue() != sessionId) return null
    val id = row.nonBlankText("id") ?: return null
    val label = row.text("label") ?: return null
    val status = when (row.text("status")) {
        "running" -> BackgroundJobStatus.RUNNING
        "stopping" -> BackgroundJobStatus.STOPPING
        "completed" -> BackgroundJobStatus.COMPLETED
        "killed" -> BackgroundJobStatus.KILLED
        "failed" -> BackgroundJobStatus.FAILED
        else -> return null
    }
    val rawProgress = row.at("progress")
    val progressText = rawProgress?.stringValue()
    // 上游进度也可能是带百分比的展示文案，纯文本保留在可用的详情字段中。
    val progress = when (rawProgress) {
        is JsonValue.JNumber -> rawProgress.raw.toFloatOrNull()
        is JsonValue.JString -> rawProgress.value.toFloatOrNull()
            ?: harnessJobPercentage.find(rawProgress.value)?.groupValues?.get(1)?.toFloatOrNull()?.div(100f)
        else -> null
    }?.takeIf(Float::isFinite)
    return BackgroundJobItem(
        id = id,
        label = label,
        kind = row.text("kind"),
        ownerSessionId = owner?.stringValue(),
        status = status,
        startedAtMillis = row.harnessTimestamp("startedAt"),
        finishedAtMillis = row.harnessTimestamp("finishedAt"),
        progress = progress,
        detail = row.text("detail") ?: progressText?.takeIf { progress == null },
        outputMeta = (row.at("output") as? JsonValue.JObject)?.let {
            BackgroundJobOutputMeta(it.harnessOffset("total"), it.harnessOffset("earliest"))
        },
    )
}

internal fun parseHarnessJobLog(frame: JsonValue): RemoteBackgroundJobLogEvent? = when (frame.text("type")) {
    "opened" -> frame.harnessOffset("from")?.let { from ->
        RemoteBackgroundJobLogEvent(openedFromOffset = from, truncatedBefore = from > 0)
    }
    "output" -> frame.array("chunks")?.let { chunks ->
        RemoteBackgroundJobLogEvent(
            contentDelta = chunks.joinToString("") { it.text("text").orEmpty() },
            truncatedBefore = chunks.any { it.flag("gapBefore") == true },
            lossy = frame.flag("lossy") == true,
            nextOffset = frame.harnessOffset("next"),
        )
    }
    else -> null
}

internal fun JsonValue.harnessTimestamp(key: String): Long? = harnessInteger(key)
    ?: text(key)?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

private fun JsonValue.harnessOffset(key: String): Long? = harnessInteger(key)?.takeIf { it >= 0 }

private fun JsonValue.harnessInteger(key: String): Long? = try {
    number(key)
} catch (_: ArithmeticException) {
    null
}

private val harnessJobPercentage = Regex("""^\s*(\d+(?:\.\d+)?)\s*%""")
