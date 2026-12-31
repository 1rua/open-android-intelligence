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
import java.time.format.DateTimeParseException
import java.util.logging.Level
import java.util.logging.Logger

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
    // 整项清空也撤回目录。省略字段才表示这份快照不提供权限信息。
    permission = when (val value = values?.at("permissions")) {
        JsonValue.JNull -> SessionPermissionState(supported = true, optionsReported = true, currentReported = true)
        else -> parseHarnessPermission(value)
    },
)

internal fun parseHarnessPermission(value: JsonValue?): SessionPermissionState? {
    val row = value as? JsonValue.JObject ?: return null
    return SessionPermissionState(
        currentPreset = row.nonBlankText("currentValue"),
        options = parseHarnessPermissionOptions(row),
        supported = true,
        optionsReported = row.array("options") != null,
        currentReported = row.at("currentValue") != null,
    )
}

/** 连续快照可能合并发布，发布前就要分别保留最近的目录和当前值。 */
internal fun SessionPermissionState.withPreviousHarnessFields(previous: SessionPermissionState?): SessionPermissionState {
    if (previous == null) return this
    return copy(
        currentPreset = if (currentReported) currentPreset else previous.currentPreset,
        currentReported = currentReported || previous.currentReported,
        options = if (optionsReported) options else previous.options,
        optionsReported = optionsReported || previous.optionsReported,
    )
}

internal fun parseHarnessPermissionOptions(value: JsonValue): List<PermissionPresetOption> =
    value.array("options").orEmpty().mapNotNull { row ->
        val id = row.nonBlankText("value") ?: return@mapNotNull null
        PermissionPresetOption(id, row.nonBlankText("name") ?: id, row.text("description"))
    }

internal fun parseHarnessAgentTeam(value: JsonValue?): AgentTeamSnapshot? {
    val row = value as? JsonValue.JObject ?: return null
    return AgentTeamSnapshot(
        teamId = row.nonBlankText("id"),
        enabled = row.flag("enabled"),
        canToggle = true,
        failure = row.text("failure"),
        members = row.array("members").orEmpty().mapNotNull(::parseHarnessTeamMember),
        tasks = row.array("tasks").orEmpty().mapNotNull(::parseHarnessTeamTask),
        readOnlyOnly = false,
    )
}

private fun parseHarnessTeamMember(member: JsonValue): AgentTeamMember? {
    val id = member.nonBlankText("id") ?: return null
    return AgentTeamMember(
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
}

private fun parseHarnessTeamTask(task: JsonValue): AgentTeamTask? {
    val id = task.nonBlankText("id") ?: return null
    val subject = task.text("subject") ?: return null
    val status = harnessTaskStatus(task.text("status")) ?: return null
    return AgentTeamTask(
        id = id,
        subject = subject,
        description = task.text("description"),
        status = status,
        ownerId = task.text("ownerId"),
        blockedBy = task.array("blockedBy").orEmpty().mapNotNull(JsonValue::stringValue),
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
    val status = harnessJobStatus(row.text("status")) ?: return null
    val rawProgress = row.at("progress")
    val progressText = rawProgress?.stringValue()
    val progress = harnessJobProgress(rawProgress)
    return BackgroundJobItem(
        id = id,
        label = label,
        kind = row.text("kind"),
        ownerSessionId = owner?.stringValue(),
        status = status,
        startedAtMillis = row.harnessTimestamp("startedAt"),
        finishedAtMillis = row.harnessTimestamp("finishedAt"),
        progress = progress,
        // 无法解析为进度的文本仍可作为详情展示。
        detail = row.text("detail") ?: progressText?.takeIf { progress == null },
        outputMeta = row.harnessJobOutputMeta(),
    )
}

private fun harnessJobStatus(status: String?): BackgroundJobStatus? = when (status) {
    "running" -> BackgroundJobStatus.RUNNING
    "stopping" -> BackgroundJobStatus.STOPPING
    "completed" -> BackgroundJobStatus.COMPLETED
    "killed" -> BackgroundJobStatus.KILLED
    "failed" -> BackgroundJobStatus.FAILED
    else -> null
}

private fun harnessJobProgress(value: JsonValue?): Float? = when (value) {
    is JsonValue.JNumber -> value.raw.toFloatOrNull()
    is JsonValue.JString -> value.value.toFloatOrNull()
        ?: harnessJobPercentage.find(value.value)?.groupValues?.get(1)?.toFloatOrNull()?.div(100f)
    else -> null
}?.takeIf(Float::isFinite)

private fun JsonValue.harnessJobOutputMeta(): BackgroundJobOutputMeta? {
    val output = at("output") as? JsonValue.JObject ?: return null
    return BackgroundJobOutputMeta(output.harnessOffset("total"), output.harnessOffset("earliest"))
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
    ?: text(key)?.let(::parseHarnessTimestampText)

private fun parseHarnessTimestampText(value: String): Long? = try {
    Instant.parse(value).toEpochMilli()
} catch (failure: DateTimeParseException) {
    // 异常消息包含宿主原始文本，日志只记录解析失败的位置。
    harnessQuickControlLogger.log(Level.FINE, "HARNESS_TIMESTAMP_INVALID_AT: {0}", failure.errorIndex)
    null
} catch (failure: ArithmeticException) {
    harnessQuickControlLogger.log(Level.FINE, "HARNESS_TIMESTAMP_OVERFLOW", failure)
    null
}

private fun JsonValue.harnessOffset(key: String): Long? = harnessInteger(key)?.takeIf { it >= 0 }

private fun JsonValue.harnessInteger(key: String): Long? = try {
    number(key)
} catch (failure: ArithmeticException) {
    harnessQuickControlLogger.log(Level.FINE, "HARNESS_INTEGER_INVALID", failure)
    null
}

private val harnessJobPercentage = Regex("""^\s*(\d+(?:\.\d+)?)\s*%""")
private val harnessQuickControlLogger = Logger.getLogger("HarnessQuickControlParser")
