package com.openandroidintelligence.mobile.phone

import com.openandroidintelligence.control.ScreenAction
import com.openandroidintelligence.control.ScreenReadQuery
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.screen.ScreenCommand
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

internal fun invalid(): Nothing = throw PhoneFailure("SCHEMA_INVALID")

internal class PhoneArguments(private val args: JsonValue.JObject) {
    fun only(vararg keys: String) {
        if (args.fields.any { it.first !in keys } || args.fields.distinctBy { it.first }.size != args.fields.size) invalid()
    }

    fun string(key: String, max: Int = 256, allowEmpty: Boolean = false): String? {
        if (JsonFields.field(args, key) == null) return null
        val value = JsonFields.string(args, key) ?: invalid()
        if (value.length > max || !allowEmpty && value.isBlank()) invalid()
        return value
    }

    fun int(key: String, range: IntRange = 0..Int.MAX_VALUE): Int? {
        if (JsonFields.field(args, key) == null) return null
        return JsonFields.int(args, key)?.takeIf { it in range } ?: invalid()
    }

    private fun strings(key: String, max: Int): Set<String> {
        val field = JsonFields.field(args, key) ?: return emptySet()
        val items = JsonFields.array(field)?.items ?: invalid()
        val values = JsonFields.strings(args, key).toSet()
        if (items.size > max || items.size != values.size || values.any { it.isBlank() }) invalid()
        return values
    }

    fun filter(key: String): RecordFilter {
        only("query", "limit", "receivedAfter", key)
        val limit = int("limit", 1..100) ?: 50
        val query = string("query", 2048, allowEmpty = true).orEmpty()
        val after = try {
            string("receivedAfter")?.let { OffsetDateTime.parse(it).toInstant().toEpochMilli() }
        } catch (failure: DateTimeParseException) {
            throw PhoneFailure("SCHEMA_INVALID").initCause(failure)
        } catch (failure: ArithmeticException) {
            throw PhoneFailure("SCHEMA_INVALID").initCause(failure)
        }
        val values = strings(key, if (key == "directions") 3 else 100)
        if (key == "directions" && !setOf("incoming", "outgoing", "missed").containsAll(values)) invalid()
        return RecordFilter(limit, query, after, values)
    }

    fun screenCommand(operation: String): ScreenCommand = when (operation) {
        "ui.dump_tree" -> treeQuery()
        "ui.capture_som" -> {
            only("annotate")
            val annotate = if (JsonFields.field(args, "annotate") == null) true else JsonFields.bool(args, "annotate") ?: invalid()
            ScreenCommand.CaptureSom(annotate)
        }
        else -> ScreenCommand.Screen(string("snapshotId") ?: invalid(), action(operation))
    }

    private fun treeQuery(): ScreenCommand {
        only("operation", "maxNodes", "maxDepth", "maxBytes", "text", "resourceId", "description", "previousHash")
        val mode = string("operation") ?: "snapshot"
        if (mode !in setOf("snapshot", "search", "state")) invalid()
        return ScreenCommand.DumpTree(ScreenReadQuery(
            operation = mode, maxNodes = int("maxNodes", 1..512) ?: 128, maxDepth = int("maxDepth", 0..32) ?: 24,
            maxBytes = int("maxBytes", 4096..48000) ?: 48000, text = string("text"), resourceId = string("resourceId"),
            description = string("description"), previousHash = string("previousHash"),
        ))
    }

    private fun action(operation: String): ScreenAction = when (operation) {
        "ui.tap", "ui.long_press" -> tap(operation == "ui.long_press")
        "ui.swipe", "ui.drag" -> swipe(operation == "ui.drag")
        "ui.input_text" -> {
            only("snapshotId", "nodeId", "text")
            ScreenAction.SetText(string("nodeId") ?: invalid(), string("text", 4096, true) ?: invalid())
        }
        else -> navigation(operation)
    }

    private fun navigation(operation: String): ScreenAction = when (operation) {
        "ui.scroll" -> {
            only("snapshotId", "nodeId", "direction")
            val direction = string("direction") ?: invalid()
            if (direction !in setOf("forward", "backward", "up", "down", "left", "right")) invalid()
            ScreenAction.Scroll(string("nodeId") ?: invalid(), direction)
        }
        "ui.global_action" -> {
            only("snapshotId", "globalAction")
            val action = string("globalAction") ?: invalid()
            if (action !in setOf("back", "home", "recents", "notifications", "quickSettings")) invalid()
            ScreenAction.Global(action)
        }
        "ui.launch_app" -> launch()
        else -> throw PhoneFailure("CONTROL_OPERATION_UNSUPPORTED")
    }

    private fun launch(): ScreenAction {
        only("snapshotId", "packageName")
        val name = string("packageName") ?: invalid()
        if (!name.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+"))) invalid()
        return ScreenAction.LaunchApp(name)
    }

    private fun tap(longPress: Boolean): ScreenAction {
        val node = string("nodeId")
        // 节点长按由 Android 执行系统动作，只有坐标手势能指定时长。
        if (longPress && node == null) only("snapshotId", "x", "y", "durationMs")
        else only("snapshotId", "nodeId", "x", "y")
        val x = int("x")
        val y = int("y")
        if ((x == null) != (y == null) || (node == null) == (x == null)) throw PhoneFailure("CONTROL_TARGET_CONFLICT")
        return if (longPress) ScreenAction.LongPress(node, x, y, int("durationMs", 500..3000)?.toLong() ?: 600L)
        else ScreenAction.Click(node, x, y)
    }

    private fun swipe(drag: Boolean): ScreenAction {
        only("snapshotId", "x", "y", "endX", "endY", "durationMs")
        val x = int("x") ?: invalid()
        val y = int("y") ?: invalid()
        val endX = int("endX") ?: invalid()
        val endY = int("endY") ?: invalid()
        val duration = int("durationMs", 50..3000)?.toLong()
        return if (drag) ScreenAction.Drag(x, y, endX, endY, duration ?: 800L)
        else ScreenAction.Swipe(x, y, endX, endY, duration ?: 400L)
    }
}

internal class RecordFilter(val limit: Int, val text: String, val after: Long?, val values: Set<String>) {
    fun matches(value: String?, timestamp: Long, vararg body: String?): Boolean =
        (after == null || timestamp >= after) && (values.isEmpty() || value in values) &&
            (text.isEmpty() || body.any { it?.contains(text, ignoreCase = true) == true })
}
