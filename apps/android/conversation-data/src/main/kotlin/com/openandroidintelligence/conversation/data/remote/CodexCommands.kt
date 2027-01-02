package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.JsonValue

// Remote 只返回当前线程目录内已启用的名称，不接收客户端传入的路径。
private val skillName = Regex("""[\p{L}\p{N}_.:-]{1,128}""")

internal fun decodeCodexSkills(reply: JsonValue): AgentCommandCatalog {
    fun invalid(): Nothing = throw RemoteSessionException("REMOTE_INVALID_COMMAND_CATALOG")
    val names = reply.array("names") ?: invalid()
    val truncated = reply.flag("truncated") ?: invalid()
    if (names.size > 200) invalid()
    val skills = names.map { item ->
        val name = item.stringValue()?.takeIf(skillName::matches) ?: invalid()
        AgentCommand("\$$name", "", trigger = CommandTrigger.SKILL)
    }.distinctBy { it.command.lowercase() }
    return RemoteCommandCatalog.empty.copy(
        commands = skills, skillsTruncated = truncated,
        skillAvailability = SkillAvailability.EMPTY.takeIf { skills.isEmpty() },
    )
}

// 与 Remote 的 Codex 虚拟客户端一致。菜单和派发共用同一份命令身份。
private val baseCommands = listOf("/permission", "/status", "/fork", "/goal")
private val extendedCommands = listOf("/compact", "/review", "/skills")
private val knownCommands = baseCommands + "/diff" + extendedCommands

internal fun codexCommandName(text: String) = text.trimStart().takeWhile { !it.isWhitespace() }

internal fun isCodexCommand(text: String) = codexCommandName(text) in knownCommands

internal fun CodexSessionCarrier.commandNames(): List<String> = buildList {
    if ("codex.appserver.v1" !in channel.capabilities) return@buildList
    addAll(baseCommands)
    if ("workspace.git.read.v1" in channel.capabilities) add("/diff")
    if ("codex.commands.v1" in channel.capabilities) addAll(extendedCommands)
    removeAll(rejectedCommands)
}

// 仅明确的方法缺失影响本次连接，鉴权或超时不能更改能力。
internal fun CodexSessionCarrier.rememberUnsupported(name: String, code: String): Boolean {
    if (code !in setOf("METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND", "method-not-found", "-32601")) return false
    rejectedCommands.add(name)
    return true
}

internal suspend fun CodexSessionCarrier.codexCatalog(thread: String?): AgentCommandCatalog {
    val names = commandNames()
    val skills = when {
        "/skills" !in names -> RemoteCommandCatalog.empty.copy(skillAvailability = SkillAvailability.UNSUPPORTED)
        thread == null -> RemoteCommandCatalog.empty.copy(skillAvailability = SkillAvailability.NEEDS_SESSION)
        else -> remoteOperation { readSkills(thread) }.getOrElse { failure ->
            val code = failure.conversationFailure()?.code ?: throw failure
            if (rememberUnsupported("/skills", code)) {
                RemoteCommandCatalog.empty.copy(skillAvailability = SkillAvailability.UNSUPPORTED)
            } else RemoteCommandCatalog.empty.copy(skillAvailability = SkillAvailability.FAILED, skillFailure = code)
        }
    }
    return skills.copy(commands = commandNames().map { AgentCommand(it, "", remoteAction = true) } + skills.commands)
}
