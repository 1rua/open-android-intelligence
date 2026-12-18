package com.openandroidintelligence.device.primitives

import com.openandroidintelligence.control.*
import com.openandroidintelligence.gateway.schema.*

/** 屏幕命令参数解析。空文本表示清空输入框，其他必填字符串均须非空。 */
internal class ScreenArguments(val args: JsonValue.JObject) {
    val digest = Json.sha256(args)

    fun read(): ScreenReadQuery {
        val query = JsonFields.obj(JsonFields.field(args, "query"))
        return ScreenReadQuery(
            operation = JsonFields.string(args, "operation") ?: "snapshot",
            maxNodes = JsonFields.int(args, "maxNodes") ?: 128,
            maxDepth = JsonFields.int(args, "maxDepth") ?: 24,
            maxBytes = JsonFields.int(args, "maxBytes") ?: 48_000,
            text = JsonFields.string(query, "text"), resourceId = JsonFields.string(query, "resourceId"),
            description = JsonFields.string(query, "description"), previousHash = JsonFields.string(args, "previousHash"),
        )
    }

    fun required(key: String) = JsonFields.string(args, key)
        ?.takeIf { it.isNotBlank() } ?: throw ScreenOperationException("SCHEMA_INVALID")

    private fun number(key: String) = JsonFields.int(args, key) ?: throw ScreenOperationException("SCHEMA_INVALID")
    private fun duration(default: Long) = JsonFields.long(args, "durationMs") ?: default
    private fun text() = JsonFields.string(args, "text") ?: throw ScreenOperationException("SCHEMA_INVALID")

    fun action(): ScreenAction = when (required("action")) {
        "click" -> ScreenAction.Click(JsonFields.string(args, "nodeId"), JsonFields.int(args, "x"), JsonFields.int(args, "y"))
        "longPress" -> ScreenAction.LongPress(JsonFields.string(args, "nodeId"), JsonFields.int(args, "x"),
            JsonFields.int(args, "y"), duration(600))
        "setText" -> ScreenAction.SetText(required("nodeId"), text())
        "scroll" -> ScreenAction.Scroll(required("nodeId"), required("direction"))
        "swipe" -> ScreenAction.Swipe(number("x"), number("y"), number("endX"), number("endY"), duration(400))
        "drag" -> ScreenAction.Drag(number("x"), number("y"), number("endX"), number("endY"), duration(800))
        "global" -> ScreenAction.Global(required("globalAction"))
        "launchApp" -> ScreenAction.LaunchApp(required("packageName"))
        else -> throw ScreenOperationException("SCHEMA_INVALID")
    }
}
