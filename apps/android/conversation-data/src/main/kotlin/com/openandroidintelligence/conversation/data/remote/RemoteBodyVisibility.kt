package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.JsonValue

/** 读取原生帧中的可见性字段，必须先于分片拼接、媒体登记和正文投影。 */
internal object RemoteBodyVisibility {
    fun sourceKind(value: JsonValue): String? =
        value.at("source")?.text("kind")

    private fun metadata(value: JsonValue): List<JsonValue> = listOfNotNull(value, value.at("metadata"), value.at("_meta"))

    private fun declaredSources(value: JsonValue): List<String> = listOfNotNull(
        sourceKind(value), value.at("source")?.text("type"), value.text("origin"),
        value.text("sourceKind"), value.text("source_kind"),
    )

    private fun declaredRoles(value: JsonValue): List<String> = listOfNotNull(
        value.text("role"), value.text("sender"), value.at("author")?.text("role"),
    )

    fun isHidden(value: JsonValue, toolResult: Boolean = false): Boolean {
        return metadata(value).any { node ->
            hiddenFlags.any { node.flag(it) == true } ||
                declaredRoles(node).any { hiddenRole(it, toolResult) } ||
                ContextInjectionFilter.isHiddenVisibility(node.text("visibility")) ||
                ContextInjectionFilter.isHiddenVisibility(node.text("displayVisibility")) ||
                ContextInjectionFilter.isHiddenContentBlockType(node.text("type")) ||
                hiddenKind(node, toolResult) || hiddenSource(node, toolResult)
        }
    }

    private fun hiddenRole(role: String, toolResult: Boolean) = !(toolResult && role in toolResultKinds) &&
        ContextInjectionFilter.classifySender(role) !in setOf(ContextInjectionFilter.SenderRole.USER, ContextInjectionFilter.SenderRole.ASSISTANT)

    private fun hiddenKind(node: JsonValue, toolResult: Boolean): Boolean {
        val kind = node.text("messageType") ?: node.text("message_type") ?: node.text("kind") ?: return false
        return !(toolResult && kind in toolResultKinds) && ContextInjectionFilter.isInternalMessageType(kind)
    }

    private fun hiddenSource(node: JsonValue, toolResult: Boolean) = declaredSources(node).any {
        !(toolResult && it in toolResultKinds) && ContextInjectionFilter.isInjectedSourceKind(it)
    }

    fun allowsUserBlock(block: JsonValue, inheritsHumanSource: Boolean): Boolean {
        if (isHidden(block)) return false
        return (inheritsHumanSource || sourceKind(block) == "user") &&
            metadata(block).all { node ->
                declaredSources(node).all { it == "user" } && declaredRoles(node).all {
                    ContextInjectionFilter.classifySender(it) == ContextInjectionFilter.SenderRole.USER
                }
            }
    }

    fun allowsAssistantBody(value: JsonValue): Boolean = !isHidden(value) && metadata(value).all { node ->
        declaredSources(node).all { it in assistantSources } && declaredRoles(node).all {
            ContextInjectionFilter.classifySender(it) == ContextInjectionFilter.SenderRole.ASSISTANT
        }
    }

    fun declaresBodySource(value: JsonValue): Boolean = metadata(value).any { node ->
        declaredSources(node).isNotEmpty() || declaredRoles(node).isNotEmpty()
    }

    fun hasAssistantBlockSource(value: JsonValue): Boolean = sourceKind(value) in assistantSources && allowsAssistantBody(value)

    private val hiddenFlags = setOf(
        "isMeta", "is_meta", "hidden", "isHidden", "is_hidden", "internal", "isInternal", "is_internal",
        "ephemeral", "isEphemeral", "is_ephemeral", "synthetic", "isSynthetic", "is_synthetic",
        "injected", "isInjected", "is_injected", "systemOnly", "system_only", "contextOnly", "context_only",
    )
    private val toolResultKinds = setOf("tool", "tool_result", "tool-result", "toolresult", "function_result", "function_response")
    private val assistantSources = setOf("assistant", "agent", "model")
}
