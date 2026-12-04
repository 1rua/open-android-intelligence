package com.openandroidintelligence.mobile.diagnostics

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import java.time.Instant
import java.time.format.DateTimeParseException
import kotlin.enums.enumEntries

internal object RuntimeLogCodec {
    private const val VERSION = 1
    private const val MAX_LINE_BYTES = 8 * 1024

    fun encode(record: RuntimeLogRecord): String = Json.canonical(Json.of(mapOf(
        "v" to VERSION,
        "timestamp" to record.timestamp.toString(),
        "level" to record.level.name,
        "event" to record.event.name,
        "process" to record.process.name,
        "code" to record.code?.name,
        "crash" to record.crash?.let(::encodeCrash),
    ))) + '\n'

    // 损坏行只向界面报告不完整记录，原解析异常可能含存储内容。
    fun decode(bytes: ByteArray, start: Int, end: Int): RuntimeLogRecord? {
        if (end - start !in 1..MAX_LINE_BYTES) return null
        val line = bytes.decodeToString(start, end)
        // 合法记录中的容器数有固定上限，先拒绝过度嵌套或非结构化内容。
        if (line.count { it == '{' || it == '[' } > RuntimeLogCrashSanitizer.MAX_FRAMES + 3) return null
        return runCatching { JsonFields.obj(Json.parse(line))?.let(::decodeRecord) }.getOrElse { failure ->
            when (failure) {
                is JsonError, is DateTimeParseException -> null
                else -> throw failure
            }
        }
    }

    private fun encodeCrash(crash: RuntimeCrashDetails): Map<String, Any> = mapOf(
        "exceptionClass" to crash.exceptionClass,
        "frames" to crash.frames.map { frame ->
            mapOf("className" to frame.className, "methodName" to frame.methodName, "lineNumber" to frame.lineNumber)
        },
    )

    private fun decodeRecord(value: JsonValue.JObject): RuntimeLogRecord? {
        if (JsonFields.int(value, "v") != VERSION) return null
        val timestamp = JsonFields.string(value, "timestamp")?.let(Instant::parse) ?: return null
        val level = JsonFields.string(value, "level").toEnum<RuntimeLogLevel>() ?: return null
        val event = JsonFields.string(value, "event").toEnum<RuntimeLogEvent>() ?: return null
        val process = JsonFields.string(value, "process").toEnum<RuntimeLogProcess>() ?: return null
        val code = JsonFields.string(value, "code").toEnum<RuntimeLogCode>()
        val crash = if (event == RuntimeLogEvent.UNCAUGHT_EXCEPTION) decodeCrash(value) else null
        return RuntimeLogRecord(timestamp, level, event, process, code, crash)
    }

    private fun decodeCrash(value: JsonValue.JObject): RuntimeCrashDetails? {
        val crash = JsonFields.obj(JsonFields.field(value, "crash")) ?: return null
        val name = JsonFields.string(crash, "exceptionClass") ?: return null
        val frames = JsonFields.objects(crash, "frames").take(RuntimeLogCrashSanitizer.MAX_FRAMES).map { frame ->
            RuntimeLogCrashSanitizer.frame(
                className = JsonFields.string(frame, "className").orEmpty(),
                methodName = JsonFields.string(frame, "methodName").orEmpty(),
                lineNumber = JsonFields.int(frame, "lineNumber"),
            )
        }
        return RuntimeCrashDetails(RuntimeLogCrashSanitizer.exceptionClass(name), frames)
    }

    private inline fun <reified T : Enum<T>> String?.toEnum(): T? = enumEntries<T>().firstOrNull { it.name == this }
}
