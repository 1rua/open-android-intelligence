package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.sanitizer.OaiDeviceContext
import com.openandroidintelligence.gateway.remote.protocol.isDeviceFieldExample
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue

/** 无消息编号时，只为核对同一轮相邻的来源片段暂存前缀，普通输入仍各自成行。 */
internal class AcpDeviceFragments(private val canonicalTurn: (String?) -> String?) {
    data class Input(val blocks: List<JsonValue>, val source: RemoteTimelineSource, val turn: String?, val id: String? = null)

    // 回放终态中的快照自成一组，不能打断正在收取的实时来源。
    private data class Stream(val historical: Boolean, val catchUp: Boolean)
    private val RemoteTimelineSource.stream get() = Stream(historical, catchUpReplay)
    private val pending = mutableMapOf<Stream, Input>()
    private val identified = mutableMapOf<String, Input>()
    private val displayed = mutableMapOf<Stream, Displayed>()

    private class Displayed(val turn: String?, val read: Long?) {
        val messages = mutableSetOf<String>()
    }

    // 有编号的分片由现有消息列表聚合。终态到来时仍只有普通标签前缀的，恢复原始内容。
    fun waitForSource(id: String, content: List<JsonValue>, source: RemoteTimelineSource, turn: String?): Boolean {
        identified.remove(id)
        if (!content.hasPartialDeviceContext()) return false
        identified[id] = Input(content, source, turn, id)
        return true
    }

    fun accept(block: JsonValue, source: RemoteTimelineSource, turn: String?): List<Input> {
        val current = Input(listOf(block), source, turn)
        val text = block.text("text")?.takeIf { block.text("type") in TEXT_BLOCK_TYPES }
        if (text == "") return emptyList()
        val previous = pending.remove(source.stream)
        if (text == null) return previous.finish() + current
        if (previous == null) return start(current, text)
        // Host 可能在两个分片之间确认请求对应的原生轮次。
        if (!previous.belongsTo(current)) return previous.finish() + start(current, text)
        val parts = previous.blocks + block
        val joined = parts.joinToString("") { it.text("text").orEmpty() }.trimStart()
        val combined = previous.copy(blocks = parts, turn = turn)
        if (ContextInjectionFilter.hasLeadingOaiDeviceContext(joined)) return complete(combined, joined)
        if (!ContextInjectionFilter.hasIncompleteOaiDeviceContext(joined)) {
            return mismatched(previous, combined, current, text, joined)
        }
        pending[source.stream] = combined
        return emptyList()
    }

    private fun mismatched(previous: Input, combined: Input, current: Input, text: String, joined: String): List<Input> {
        if (!previous.hasDeviceValue() || !isDeviceFieldExample(joined)) return previous.finish() + start(current, text)
        if (OaiDeviceContext.CLOSE !in text) return listOf(combined)
        // 两个无编号输入各自成行。首片已证实属于示例，不能单独当成被截断的来源。
        return listOf(previous.copy(source = previous.source.copy(literalDevicePrefix = true)), current)
    }

    private fun Input.belongsTo(other: Input) = canonicalTurn(turn) == canonicalTurn(other.turn) &&
        source.historyRead == other.source.historyRead

    // 用本轮原始来源和正文的摘要识别重放。已经出现过的整条消息不能认领后来的单独小于号。
    private fun complete(input: Input, text: String): List<Input> {
        val key = Stream(input.source.historical, catchUp = false)
        val seen = displayed[key]?.takeIf {
            canonicalTurn(it.turn) == canonicalTurn(input.turn) && it.read == input.source.historyRead
        }
        val digest = Json.sha256(JsonValue.JString(text))
        if (!input.source.catchUpReplay) {
            val active = seen ?: Displayed(input.turn, input.source.historyRead).also { displayed[key] = it }
            active.messages.add(digest)
        } else {
            if (seen?.messages?.contains(digest) == true) return emptyList()
            val known = pending[key]
            if (known != null && known.belongsTo(input) && text.startsWith(known.text())) pending.remove(key)
        }
        return listOf(input)
    }

    /** 已有助手正文时只补齐已见的用户来源，不把快照中的其他消息再次加入时间线。 */
    fun recoverKnown(block: JsonValue, source: RemoteTimelineSource, turn: String?): List<Input> {
        val key = Stream(source.historical, catchUp = false)
        if (key !in pending) return emptyList()
        val replay = accept(block, source, turn)
        return if (key !in pending) replay.takeLast(1) else emptyList()
    }

    fun finish(source: RemoteTimelineSource, includeUnnumbered: Boolean = true): List<Input> {
        displayed.remove(source.stream)
        val ordinary = pending.remove(source.stream).finish()
        val completed = identified.values.filter { it.source.stream == source.stream }
        completed.forEach { identified.remove(it.id) }
        return (if (includeUnnumbered) ordinary else emptyList()) + completed.flatMap { it.finish() }
    }

    private fun start(input: Input, text: String): List<Input> {
        if (ContextInjectionFilter.hasLeadingOaiDeviceContext(text)) return complete(input, text.trimStart())
        if (!ContextInjectionFilter.hasIncompleteOaiDeviceContext(text)) return listOf(input)
        pending[input.source.stream] = input
        return emptyList()
    }

    private fun Input.text() = blocks.joinToString("") { it.text("text").orEmpty() }.trimStart()

    private fun Input.hasDeviceValue(): Boolean = ContextInjectionFilter.hasTruncatedOaiDeviceContext(text())

    private fun Input?.finish(): List<Input> {
        if (this == null || hasDeviceValue()) return emptyList()
        if (id != null) return listOf(this)
        return blocks.map { copy(blocks = listOf(it)) }
    }
}
