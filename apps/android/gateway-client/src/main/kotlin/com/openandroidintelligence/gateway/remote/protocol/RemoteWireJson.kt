package com.openandroidintelligence.gateway.remote.protocol

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonValue
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** 复用中性 JSON 语法树，并在 Remote 信任边界拒绝重复键、非法数字和过深输入。 */
object RemoteWireJson {
    private val numberPattern = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
    private const val MAX_PARSER_DEPTH = 128

    fun decode(bytes: ByteArray): JsonValue = try {
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        parse(text)
    } catch (failure: java.nio.charset.CharacterCodingException) { invalidJson(failure) }

    fun parse(text: String): JsonValue = try {
        parseChecked(text)
    } catch (failure: IllegalArgumentException) { invalidJson(failure) }

    /** 用户正文中可能包含对象示例。沿用深度、重复键与数字检查，未匹配时不记录协议故障。 */
    internal fun parseObjectCandidate(text: String): JsonValue.JObject? = try {
        parseChecked(text) as? JsonValue.JObject
    } catch (failure: IllegalArgumentException) {
        when {
            failure is JsonError -> null
            failure is RemoteProtocolException && failure.code == "INVALID_WIRE_JSON" -> null
            else -> throw failure
        }
    }

    private fun parseChecked(text: String): JsonValue {
        checkDepth(text)
        return Json.parse(text).also(::validate)
    }

    private fun invalidJson(failure: Exception): Nothing {
        com.openandroidintelligence.gateway.remote.rpc.recordRemoteFailure("INVALID_WIRE_JSON", failure)
        throw RemoteProtocolException("INVALID_WIRE_JSON")
    }

    fun validate(value: JsonValue) {
        val pending = ArrayDeque<JsonValue>()
        pending.add(value)
        while (pending.isNotEmpty()) {
            when (val item = pending.removeLast()) {
                is JsonValue.JObject -> {
                    val seen = mutableSetOf<String>()
                    item.fields.forEach { (key, child) ->
                        if (!seen.add(key)) throw RemoteProtocolException("INVALID_WIRE_JSON")
                        pending.add(child)
                    }
                }
                is JsonValue.JArray -> pending.addAll(item.items)
                is JsonValue.JNumber -> if (!numberPattern.matches(item.raw) || !item.raw.toDouble().isFinite()) {
                    throw RemoteProtocolException("INVALID_WIRE_JSON")
                }
                else -> Unit
            }
        }
    }

    // 仅计算结构预算，不替代语法解析；避免外部输入先耗尽递归解析器栈。
    private fun checkDepth(text: String) {
        var depth = 0
        var inString = false
        var escaped = false
        for (char in text) {
            if (inString) {
                if (escaped) escaped = false
                else if (char == '\\') escaped = true
                else if (char == '"') inString = false
            } else when (char) {
                '"' -> inString = true
                '{', '[' -> {
                    depth += 1
                    if (depth > MAX_PARSER_DEPTH) throw RemoteProtocolException("INVALID_WIRE_JSON")
                }
                '}', ']' -> depth -= 1
            }
        }
    }
}
