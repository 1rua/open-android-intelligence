package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.schema.JsonValue

/** 消息已通过归档身份校验，仅补 Host 生成的普通正文块，保留带扩展字段的块。 */
internal fun JsonValue.JObject.withPlainArchivedBodies(
    source: JsonValue.JObject,
    allowReasoning: Boolean = false,
): JsonValue.JObject {
    val blocks = array("content") ?: return this
    val updated = blocks.map { value ->
        val block = value as? JsonValue.JObject ?: return@map value
        val type = block.text("type")
        val supportedType = type == "text" || (allowReasoning && type == "reasoning")
        if (supportedType && block.fields.size == 2 && block.text("text") != null && !RemoteBodyVisibility.isHidden(block)) {
            block.copy(fields = block.fields + ("source" to source))
        } else block
    }
    return if (updated == blocks) this else replacingArchiveField("content", JsonValue.JArray(updated))
}

internal fun JsonValue.JObject.replacingArchiveField(name: String, value: JsonValue): JsonValue.JObject =
    copy(fields = fields.map { if (it.first == name) name to value else it })
