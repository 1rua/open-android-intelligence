package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.JsonValue

/** 无消息编号时，只为核对同一轮相邻的来源片段暂存前缀，普通输入仍各自成行。 */
internal class AcpDeviceFragments(private val canonicalTurn: (String?) -> String?) {
    data class Input(val blocks: List<JsonValue>, val source: RemoteTimelineSource, val turn: String?, val id: String? = null)

    private val pending = mutableMapOf<Boolean, Input>()
    private val identified = mutableMapOf<String, Input>()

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
        val previous = pending.remove(source.historical)
        if (text == null) return previous.separate() + current
        if (previous == null) return start(current, text)
        // Host 可能在两个分片之间确认请求对应的原生轮次。
        if (canonicalTurn(previous.turn) != canonicalTurn(turn) || previous.source.historyRead != source.historyRead ||
            previous.source.catchUpReplay != source.catchUpReplay) return previous.separate() + start(current, text)
        val parts = previous.blocks + block
        val joined = parts.joinToString("") { it.text("text").orEmpty() }.trimStart()
        val combined = previous.copy(blocks = parts, turn = turn)
        if (ContextInjectionFilter.hasLeadingOaiDeviceContext(joined)) return listOf(combined)
        if (!ContextInjectionFilter.hasIncompleteOaiDeviceContext(joined)) return previous.separate() + start(current, text)
        pending[source.historical] = combined
        return emptyList()
    }

    fun finish(source: RemoteTimelineSource): List<Input> {
        val ordinary = pending.remove(source.historical).separate()
        val completed = identified.values.filter { it.source.historical == source.historical }
        completed.forEach { identified.remove(it.id) }
        return ordinary + completed.flatMap { it.separate() }
    }

    private fun start(input: Input, text: String): List<Input> {
        if (!ContextInjectionFilter.hasIncompleteOaiDeviceContext(text)) return listOf(input)
        pending[input.source.historical] = input
        return emptyList()
    }

    private fun Input?.separate(): List<Input> {
        if (this == null) return emptyList()
        val text = blocks.joinToString("") { it.text("text").orEmpty() }.trimStart()
        if (text.startsWith("<device_context>") && '{' in text) return emptyList()
        if (id != null) return listOf(this)
        return blocks.map { copy(blocks = listOf(it)) }
    }
}
