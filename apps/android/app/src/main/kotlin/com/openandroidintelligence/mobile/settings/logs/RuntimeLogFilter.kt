package com.openandroidintelligence.mobile.settings.logs

import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogRecord
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogSnapshot
import com.openandroidintelligence.mobile.diagnostics.RuntimeStackFrame

internal data class RuntimeLogFilter(val minimumLevel: RuntimeLogLevel? = null, val keyword: String = "") {
    fun project(
        snapshot: RuntimeLogSnapshot,
        eventLabels: Map<RuntimeLogEvent, String>,
    ): SettingsLogPayload.Runtime {
        val query = keyword.trim()
        val source = snapshot.records
        val matching = if (minimumLevel == null && query.isEmpty()) source else source.filter { record ->
            (minimumLevel == null || record.level >= minimumLevel) && record.matches(query, eventLabels[record.event])
        }
        return SettingsLogPayload.Runtime(matching, minimumLevel, query.isNotEmpty(), snapshot.issue)
    }
}

private fun RuntimeLogRecord.matches(query: String, eventLabel: String?): Boolean {
    if (query.isEmpty() || event.name.contains(query, ignoreCase = true)) return true
    if (eventLabel?.contains(query, ignoreCase = true) == true) return true
    if (code?.name?.contains(query, ignoreCase = true) == true) return true
    val details = crash ?: return false
    return details.exceptionClass.contains(query, ignoreCase = true) ||
        details.frames.any { formatLogFrame(it).contains(query, ignoreCase = true) }
}

internal fun formatLogFrame(frame: RuntimeStackFrame): String = buildString {
    append(frame.className).append('.').append(frame.methodName)
    frame.lineNumber?.let { append(':').append(it) }
}
