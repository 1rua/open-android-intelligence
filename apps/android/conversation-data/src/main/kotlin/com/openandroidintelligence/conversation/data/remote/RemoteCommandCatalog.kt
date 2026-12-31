package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.ports.AgentCommand
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.CommandTrigger
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue

/** 触发符属于命令身份。同名的斜杠命令与技能互不覆盖。 */
internal object RemoteCommandCatalog {
    private val unversioned = CatalogVersion("unversioned")
    val empty = AgentCommandCatalog(unversioned, emptyList())
    private val entryFields = listOf("items", "commands", "availableCommands", "skills")
    val fields = entryFields + listOf("catalogVersion", "version")
    private val missingMethods = setOf("METHOD_NOT_FOUND", "method-not-found", "-32601",
        "gateway/invocation-unavailable", "gateway/method-unavailable", "gateway/definition-unavailable")

    fun decode(value: JsonValue): AgentCommandCatalog =
        decodeIfPresent(value) ?: throw RemoteSessionException("REMOTE_INVALID_COMMAND_CATALOG")

    /** 历史可省略目录。并列的命令与技能分别校验后按完整触发词合并。 */
    fun decodeIfPresent(value: JsonValue): AgentCommandCatalog? {
        validateEntries(value)
        val entries = (value as? JsonValue.JArray)?.items
            ?: value.array("items") ?: value.array("commands") ?: value.array("availableCommands")
        val commands = entries?.let { catalog(value, it, CommandTrigger.SLASH) }
        val skills = value.array("skills")?.let { catalog(value, it, CommandTrigger.SKILL) }
        return when {
            commands == null -> skills
            skills == null -> commands
            else -> merge(commands, skills)
        }
    }

    // 缺失和显式空值允许略过。既有命令或技能字段格式错误时，不能当成没有目录。
    private fun validateEntries(value: JsonValue) {
        for (field in entryFields) {
            val raw = value.at(field) ?: continue
            if (raw != JsonValue.JNull && raw !is JsonValue.JArray) throw RemoteSessionException("REMOTE_INVALID_COMMAND_CATALOG")
        }
    }

    fun decodeSkills(value: JsonValue): AgentCommandCatalog {
        val entries = (value as? JsonValue.JArray)?.items ?: value.array("skills")
            ?: value.array("data")?.flatMap {
                it.array("skills") ?: throw RemoteSessionException("REMOTE_INVALID_COMMAND_CATALOG")
            }
            ?: throw RemoteSessionException("REMOTE_INVALID_COMMAND_CATALOG")
        return catalog(value, entries, CommandTrigger.SKILL)
    }

    /** 仅补回斜杠命令时保留之前的技能。显式的技能目录或新技能按本次结果展示。 */
    fun withPreviousSkills(current: AgentCommandCatalog, previous: AgentCommandCatalog?, reply: JsonValue): AgentCommandCatalog {
        if (previous == null || reply.at("skills") != null || current.commands.any { it.trigger == CommandTrigger.SKILL }) return current
        return merge(current, previous.copy(commands = previous.commands.filter { it.trigger == CommandTrigger.SKILL }))
    }

    fun merge(vararg catalogs: AgentCommandCatalog): AgentCommandCatalog {
        val available = catalogs.filter { it.commands.isNotEmpty() }
        if (available.isEmpty()) return catalogs.firstOrNull() ?: empty
        val version = available.firstOrNull { it.version != unversioned }?.version ?: unversioned
        val commands = available.flatMap { it.commands }.distinctBy { it.command.lowercase() }
        return AgentCommandCatalog(version, commands)
    }

    /** 原生方法还可能直接返回业务拒绝，须先检查再解码，避免把错误当成空目录。 */
    fun checkedReply(value: JsonValue): JsonValue {
        val body = value.unwrapResult()
        if (body.at("error")?.let { it != JsonValue.JNull } == true) {
            val failure = remoteConversationFailure(body, "REMOTE_REQUEST_REJECTED")
            throw RemoteSessionException(failure.code ?: "REMOTE_REQUEST_REJECTED", failure)
        }
        return body
    }

    /** 旧宿主可单独缺少命令或技能扩展。已声明的接口由载体直接调用并报告拒绝。 */
    private fun unavailable(method: String, code: String?) = code in missingMethods ||
        code == "METHOD_NOT_ALLOWED" && method in setOf("skills/list", "commands/list", ACP_SESSION_COMMANDS)

    /** 草稿仅缺失扩展方法时降级，鉴权、传输和目录格式错误继续交给调用方。 */
    suspend fun optional(method: String, read: suspend () -> AgentCommandCatalog): AgentCommandCatalog = try {
        read()
    } catch (failure: RemoteRpcException) {
        if (!unavailable(method, failure.code) && !unavailable(method, failure.diagnostic?.wireCode)) throw failure
        empty
    } catch (failure: RemoteSessionException) {
        if (!unavailable(method, failure.code) && !unavailable(method, failure.failure?.code)) throw failure
        empty
    }

    private fun catalog(value: JsonValue, entries: List<JsonValue>, default: CommandTrigger): AgentCommandCatalog {
        val available = entries.filterNot { it.text("availability") == "unavailable" }
        val commands = available.mapNotNull { command(it, default) }.distinctBy { it.command.lowercase() }
        if (available.isNotEmpty() && commands.isEmpty()) throw RemoteSessionException("REMOTE_INVALID_COMMAND_CATALOG")
        val rawVersion = value.text("catalogVersion") ?: value.text("version")
        val version = rawVersion?.let { runCatching { CatalogVersion(it) }.getOrNull() } ?: unversioned
        return AgentCommandCatalog(version, commands)
    }

    private fun JsonValue.invocation(default: CommandTrigger) =
        if (default == CommandTrigger.SKILL) text("name") else text("invocation") ?: text("command") ?: text("name")

    private fun command(value: JsonValue, default: CommandTrigger): AgentCommand? {
        val invocation = value.invocation(default)?.trim() ?: return null
        val trigger = if (invocation.startsWith('$')) CommandTrigger.SKILL else default
        val name = invocation.trimStart('/', '$')
        if (name.isEmpty() || name.any { it.isWhitespace() || it.isISOControl() || it == '/' }) return null
        val hint = value.text("argumentHint") ?: value.at("input")?.text("hint")
        return AgentCommand(trigger.prefix + name, value.text("description").orEmpty(), hint?.takeIf { it.isNotBlank() }, trigger)
    }
}
