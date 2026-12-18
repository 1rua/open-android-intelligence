package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.schema.JsonValue
import org.junit.Assert.*

abstract class RemoteTimelineFixture {
    internal val native = "session:原始"

    internal val local = RemoteLocalIds.encode(native)

    internal fun acp(kind: String, content: String? = null, extra: List<Pair<String, Any?>> = emptyList()): JsonValue =
        obj("method" to "session/update", "params" to obj("sessionId" to native,
            "update" to obj(*(listOf("sessionUpdate" to kind) + listOfNotNull(content?.let { "content" to if (kind == "user_message_chunk") {
                        obj("type" to "text", "text" to it, "source" to obj("kind" to "user"))
                    } else obj("type" to "text", "text" to it) }) + extra).toTypedArray())))

    internal fun event(seq: Int, kind: String, data: JsonValue): JsonValue = obj("type" to "event", "event" to obj("seq" to seq,
        "type" to kind, "time" to 100, "data" to data))

    internal fun text(projection: RemoteTimelineProjection): String = projection.rows.values.joinToString("\n") {
        it.parts.filterIsInstance<MessagePart.Text>().joinToString("") { part -> part.value }
    }
}
