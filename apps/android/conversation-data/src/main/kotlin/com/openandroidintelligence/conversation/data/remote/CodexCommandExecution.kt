package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailureException
import com.openandroidintelligence.conversation.ports.AgentCommandResult
import com.openandroidintelligence.conversation.ports.AgentCommandResultKind
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import kotlinx.coroutines.withContext

/** 命令只走当前会话的原生入口，不发起文字轮次。 */
internal suspend fun CodexSessionCarrier.executeCodexCommand(
    repo: RemoteConversationRepository, sessionId: String, text: String, selected: () -> Boolean,
): AgentCommandResult {
    val id = RemoteLocalIds.encode(sessionId)
    val name = codexCommandName(text)
    val argument = text.trimStart().drop(name.length).trim()
    codexArgumentError(text)?.let { throw RemoteSessionException(it, deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT) }
    val startsTurn = name == "/review" || name == "/compact"
    fun current() = repo.isCurrent() && selected()
    requireCommandTarget(::current)
    return withContext(RemoteRpcSendGuard(repo.projection(id), isCurrent = ::current)) {
        if (startsTurn) {
            remoteOperation { prepareCommandTurn(repo, id, sessionId, ::current) }.getOrElse { throw it.preparationFailure() }
            requireCommandTarget(::current)
        }
        val writes = commandWrites(name, argument)
        val result = remoteOperation { runCommand(sessionId, name, argument) }.getOrElse { throw it.commandFailure(writes) }
        if (!current()) {
            // 操作已交给原连接。不得将迟到的写回执当作新连接的结果或允许自动重试。
            if (writes) throw RemoteSessionException("COMMAND_OUTCOME_UNKNOWN", deliveryOutcome = RemoteDeliveryOutcome.UNKNOWN)
            throw RemoteSessionException("STALE_GENERATION")
        }
        result
    }
}

private fun commandWrites(name: String, argument: String) = when (name) {
    "/permission" -> argument.isNotEmpty()
    "/goal" -> argument.isNotEmpty() && argument != "get"
    "/fork", "/review", "/compact" -> true
    else -> false
}

private suspend fun CodexSessionCarrier.runCommand(
    sessionId: String, name: String, argument: String,
): AgentCommandResult = when (name) {
    "/goal" -> commandGoal(sessionId, argument)
    "/permission" -> commandPermission(sessionId, argument)
    "/diff" -> commandDiff(sessionId)
    "/review", "/compact" -> startCommandTurn(sessionId, name)
    "/fork" -> commandFork(sessionId)
    "/status" -> commandStatus(sessionId)
    "/skills" -> {
        val skills = readSkills(sessionId)
        AgentCommandResult(AgentCommandResultKind.SKILLS, skills.commands.joinToString("\n") { it.command }, skills.skillsTruncated)
    }
    else -> throw RemoteSessionException("COMMAND_UNSUPPORTED", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
}

private suspend fun CodexSessionCarrier.commandFork(sessionId: String): AgentCommandResult {
    val reply = RemoteCommandCatalog.checkedReply(call("thread/fork", obj("threadId" to sessionId)))
    val fork = reply.at("thread")?.nonBlankText("id")?.takeUnless { it == sessionId }
        ?: throw RemoteSessionException("REMOTE_INVALID_SESSION")
    return AgentCommandResult(AgentCommandResultKind.FORK, fork)
}

private suspend fun CodexSessionCarrier.commandStatus(sessionId: String): AgentCommandResult {
    val reply = call("thread/read", obj("threadId" to sessionId, "includeTurns" to false))
    val thread = RemoteCommandCatalog.checkedReply(reply).at("thread")?.takeIf { it.text("id") == sessionId }
        ?: throw RemoteSessionException("REMOTE_INVALID_SESSION")
    val status = thread.at("status")?.text("type").orEmpty()
    val model = listOfNotNull(thread.text("model"), thread.text("reasoningEffort")).joinToString(" ")
    val permission = permissionPresets[sessionId].orEmpty()
    return AgentCommandResult(AgentCommandResultKind.STATUS, status = status, model = model, permission = permission)
}

private suspend fun CodexSessionCarrier.commandDiff(sessionId: String): AgentCommandResult {
    val reply = RemoteCommandCatalog.checkedReply(channel.invoke("workspace.git.diff", obj("sessionId" to "codex:$sessionId")))
    val truncated = reply.flag("truncated") ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
    val diff = reply.text("diff") ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
    val repo = reply.flag("isGitRepo") ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
    val binary = reply.flag("isBinary") ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
    val kind = when {
        !repo -> AgentCommandResultKind.NOT_GIT
        diff.isNotEmpty() -> AgentCommandResultKind.DIFF
        binary -> AgentCommandResultKind.BINARY_DIFF
        else -> AgentCommandResultKind.NO_DIFF
    }
    return AgentCommandResult(kind, diff, truncated)
}

private suspend fun CodexSessionCarrier.commandGoal(sessionId: String, argument: String): AgentCommandResult {
    val id = "threadId" to sessionId
    val origin = "origin" to "user"
    val reading = argument.isEmpty() || argument == "get"
    val response = when {
        reading -> call("thread/goal/get", obj(id))
        argument == "clear" -> call("thread/goal/clear", obj(id, origin))
        else -> {
            val update = when (argument) {
                "pause" -> "status" to "paused"
                "resume" -> "status" to "active"
                else -> "objective" to argument
            }
            call("thread/goal/set", obj(id, update, origin))
        }
    }
    return goalResult(RemoteCommandCatalog.checkedReply(response), sessionId, reading, argument == "clear")
}

private fun goalResult(result: JsonValue, sessionId: String, reading: Boolean, clear: Boolean): AgentCommandResult {
    if (clear) {
        val cleared = result.flag("cleared") ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        return AgentCommandResult(if (cleared) AgentCommandResultKind.GOAL_CLEARED else AgentCommandResultKind.NO_GOAL)
    }
    val goal = result.at("goal")
    if (goal == JsonValue.JNull && reading) return AgentCommandResult(AgentCommandResultKind.NO_GOAL)
    if (goal == null || goal.text("threadId") != sessionId) throw RemoteSessionException("REMOTE_INVALID_SESSION")
    return AgentCommandResult(AgentCommandResultKind.GOAL, goal.requiredText("objective"), status = goal.requiredText("status"))
}

/** Host 也可能把上游超时包装成明确拒绝。若写入无法查证，不能作为可安全重试的拒绝。 */
private fun Throwable.commandOutcome() = when (this) {
    is RemoteRpcException -> deliveryOutcome
    is RemoteSessionException -> deliveryOutcome ?: RemoteDeliveryOutcome.REJECTED.takeIf { failure != null }
    is IOException -> RemoteDeliveryOutcome.UNKNOWN
    else -> throw this
}

// 跟随或恢复失败时审查和压缩尚未派发，保留电脑给出的具体原因。
private fun Throwable.preparationFailure(): RemoteSessionException {
    val detail = if (this is ConversationFailureException) failure else conversationFailure()
    if (detail == null && this !is IOException) throw this
    return RemoteSessionException(detail?.code ?: "REMOTE_STREAM_CLOSED", detail, RemoteDeliveryOutcome.NOT_SENT)
        .apply { initCause(this@preparationFailure) }
}

private fun Throwable.commandFailure(writes: Boolean): RemoteSessionException {
    val outcome = commandOutcome()
    val failure = conversationFailure()
    val rejected = this is Exception && definitelyRejected(outcome, failure) && failure?.code != "CODEX_INVALID_RESPONSE"
    val unknown = writes && outcome != RemoteDeliveryOutcome.NOT_SENT && !rejected
    val code = if (unknown) "COMMAND_OUTCOME_UNKNOWN" else failure?.code ?: "REMOTE_INVALID_RESPONSE"
    return RemoteSessionException(code, failure, if (unknown) RemoteDeliveryOutcome.UNKNOWN else outcome).apply { initCause(this@commandFailure) }
}

private suspend fun CodexSessionCarrier.readCommandPermission(sessionId: String): AgentCommandResult {
    val order = permissionPresets.beginRead()
    val args = obj("threadId" to sessionId, "maxMessages" to 1)
    val result = try {
        call("dsh/sessionHistory", args)
    } catch (failure: RemoteRpcException) {
        if (failure.code != "RESPONSE_TOO_LARGE") throw failure
        call("dsh/sessionHistory", args, transfer = true)
    }.checkedPermissionReply(sessionId)
    val preset = codexPermissionPreset(result)
    permissionPresets.recordRead(sessionId, preset, order)
    return AgentCommandResult(AgentCommandResultKind.PERMISSION, preset.orEmpty())
}

private suspend fun CodexSessionCarrier.commandPermission(sessionId: String, argument: String): AgentCommandResult {
    if (argument.isEmpty()) return readCommandPermission(sessionId)
    val requested = requireNotNull(commandPreset(argument))
    val order = permissionPresets.beginRead()
    val result = call("thread/resume", obj("threadId" to sessionId, "permissionPreset" to requested))
        .checkedPermissionReply(sessionId)
    if (result.at("thread")?.text("id") != sessionId) throw RemoteSessionException("REMOTE_INVALID_SESSION")
    val preset = codexPermissionPreset(result) ?: throw RemoteSessionException("REMOTE_PERMISSION_NOT_CONFIRMED")
    permissionPresets.recordRead(sessionId, preset, order)
    if (preset != requested) {
        throw RemoteSessionException("REMOTE_PERMISSION_NOT_CONFIRMED", deliveryOutcome = RemoteDeliveryOutcome.REJECTED)
    }
    return AgentCommandResult(AgentCommandResultKind.PERMISSION, preset)
}

private suspend fun CodexSessionCarrier.prepareCommandTurn(
    repo: RemoteConversationRepository, id: String, thread: String, current: () -> Boolean,
) {
    val fresh = id in repo.freshlyCreatedSessions
    repo.ensureFollow(id)
    requireCommandTarget(current)
    // 只在首次操作前跳过恢复。审查、压缩的后续结果交给既有跟随流。
    if (fresh) {
        repo.freshlyCreatedSessions.remove(id)
        return
    }
    val order = permissionPresets.beginRead()
    val result = call("thread/resume", obj("threadId" to thread)).checkedPermissionReply(thread)
    if (result.at("thread")?.text("id") != thread) throw RemoteSessionException("REMOTE_INVALID_SESSION")
    permissionPresets.recordRead(thread, codexPermissionPreset(result), order)
}

private suspend fun CodexSessionCarrier.startCommandTurn(sessionId: String, name: String): AgentCommandResult {
    val review = name == "/review"
    val method = if (review) "review/start" else "thread/compact/start"
    val result = RemoteCommandCatalog.checkedReply(call(method, obj("threadId" to sessionId)))
    if (result.flag("started") != true) throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
    return AgentCommandResult(if (review) AgentCommandResultKind.REVIEW_STARTED else AgentCommandResultKind.COMPACT_STARTED)
}

private fun requireCommandTarget(current: () -> Boolean) {
    if (!current()) {
        throw RemoteSessionException("STALE_GENERATION", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
    }
}

private fun commandPreset(argument: String): String? = when (argument) {
    // 只解析官方支持的预设标识和中文别名，不改动其他权限入口。
    "工作区内修改", "workspace-write" -> "workspace-write" // i18n-ignore
    "完全权限", "danger-full-access" -> "danger-full-access" // i18n-ignore
    else -> null
}

internal fun codexArgumentError(text: String): String? {
    val name = codexCommandName(text)
    val argument = text.trimStart().drop(name.length).trim()
    if (argument.isEmpty()) return null
    val valid = when (name) {
        "/permission" -> commandPreset(argument) != null
        "/goal" -> argument.length <= 64 * 1024
        else -> false
    }
    return "COMMAND_INVALID_ARGUMENT".takeUnless { valid }
}
