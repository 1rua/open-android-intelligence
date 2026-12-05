package com.openandroidintelligence.mobile.settings.logs

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import com.openandroidintelligence.mobile.diagnostics.RuntimeCrashDetails
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogIssue
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogProcess
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogRecord
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun RuntimeLogContent(
    page: SettingsLogPageState,
    state: LazyListState,
    onFilterChanged: (RuntimeLogFilter) -> Unit,
    actions: @Composable () -> Unit,
) {
    val labels = runtimeEventLabels()
    SettingsLogList(state = state) {
        item(contentType = "actions") { actions() }
        if (page.runtimeAvailable) addRuntimeFilters(page.filter, onFilterChanged)
        val payload = page.runtime
        if (payload == null) {
            item { RuntimeLogAvailability(page.runtimeAvailable) }
            return@SettingsLogList
        }
        payload.issue?.let { item { RuntimeLogStorageIssue(it) } }
        if (payload.records.isEmpty() && payload.issue != RuntimeLogIssue.UNREADABLE) {
            item { RuntimeLogEmpty(payload) }
        }
        items(payload.records, contentType = { "runtime_record" }) { record ->
            RuntimeLogRow(record, labels.getValue(record.event))
        }
    }
}

private fun LazyListScope.addRuntimeFilters(filter: RuntimeLogFilter, onChange: (RuntimeLogFilter) -> Unit) {
    item(contentType = "level_filter") {
        RuntimeLevelFilter(filter.minimumLevel) { onChange(filter.copy(minimumLevel = it)) }
    }
    item(contentType = "keyword_filter") {
        OutlinedTextField(
            modifier = Modifier.fillMaxWidth(),
            value = filter.keyword,
            onValueChange = { onChange(filter.copy(keyword = it)) },
            label = { Text(stringResource(UiR.string.settings_log_keyword)) },
            singleLine = true,
        )
    }
}

private val minimumLevels = listOf(null, RuntimeLogLevel.INFO, RuntimeLogLevel.WARN, RuntimeLogLevel.ERROR)

@Composable
private fun RuntimeLevelFilter(minimumLevel: RuntimeLogLevel?, onSelect: (RuntimeLogLevel?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        val label = stringResource(minimumLevelLabel(minimumLevel))
        OutlinedButton(onClick = { expanded = true }) {
            Text(stringResource(UiR.string.settings_log_minimum_level, label))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            minimumLevels.forEach { level ->
                DropdownMenuItem(
                    text = { Text(stringResource(minimumLevelLabel(level))) },
                    onClick = { expanded = false; onSelect(level) },
                )
            }
        }
    }
}

private fun minimumLevelLabel(level: RuntimeLogLevel?): Int = when (level) {
    null, RuntimeLogLevel.DEBUG -> UiR.string.settings_log_level_all
    RuntimeLogLevel.INFO -> UiR.string.settings_log_level_info
    RuntimeLogLevel.WARN -> UiR.string.settings_log_level_warn
    RuntimeLogLevel.ERROR -> UiR.string.settings_log_level_error
}

@Composable
private fun RuntimeLogAvailability(available: Boolean) {
    val message = if (available) UiR.string.settings_log_runtime_loading else UiR.string.settings_log_runtime_unavailable
    LogStatusText(stringResource(message))
}

@Composable
private fun RuntimeLogStorageIssue(issue: RuntimeLogIssue) {
    val message = when (issue) {
        RuntimeLogIssue.UNREADABLE -> UiR.string.settings_log_runtime_unreadable
        RuntimeLogIssue.PARTIAL_RECORD -> UiR.string.settings_log_runtime_partial
        RuntimeLogIssue.WRITE_FAILED -> UiR.string.settings_log_runtime_write_failed
    }
    LogStatusText(stringResource(message), error = true)
}

@Composable
private fun RuntimeLogEmpty(payload: SettingsLogPayload.Runtime) {
    val message = if (payload.minimumLevel != null || payload.keywordApplied) UiR.string.settings_log_no_match
    else UiR.string.settings_log_runtime_empty
    LogStatusText(stringResource(message))
}

@Composable
private fun RuntimeLogRow(record: RuntimeLogRecord, label: String) = SettingsLogCard {
    Text(label, style = MaterialTheme.typography.titleSmall)
    Text(
        stringResource(
            UiR.string.settings_log_runtime_metadata, record.timestamp.toString(), record.level.name,
            stringResource(runtimeProcessLabel(record.process)),
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = if (record.level == RuntimeLogLevel.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(record.event.name, style = MaterialTheme.typography.bodySmall)
    record.code?.let { Text(stringResource(UiR.string.settings_log_code, it.name), style = MaterialTheme.typography.bodySmall) }
    record.crash?.let { RuntimeCrashStack(it) }
}

@Composable
private fun RuntimeCrashStack(crash: RuntimeCrashDetails) {
    Text(stringResource(UiR.string.settings_log_exception, crash.exceptionClass), style = MaterialTheme.typography.bodyMedium)
    if (crash.frames.isEmpty()) return
    Text(stringResource(UiR.string.settings_log_stack), style = MaterialTheme.typography.labelMedium)
    crash.frames.forEach { frame ->
        Text(formatLogFrame(frame), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

private fun runtimeProcessLabel(process: RuntimeLogProcess): Int = when (process) {
    RuntimeLogProcess.MAIN -> UiR.string.settings_log_process_main
    RuntimeLogProcess.ASSISTANT_SESSION -> UiR.string.settings_log_process_assistant
    RuntimeLogProcess.ASSISTANT_KEEPER -> UiR.string.settings_log_process_keeper
}

private val runtimeEventLabelResources = mapOf(
    RuntimeLogEvent.CONNECTION_ATTEMPT to UiR.string.settings_log_event_connection_attempt,
    RuntimeLogEvent.CONNECTION_ESTABLISHED to UiR.string.settings_log_event_connection_established,
    RuntimeLogEvent.CONNECTION_FAILED to UiR.string.settings_log_event_connection_failed,
    RuntimeLogEvent.CONNECTION_REUSED to UiR.string.settings_log_event_connection_reused,
    RuntimeLogEvent.CONNECTION_DISCONNECTED to UiR.string.settings_log_event_connection_disconnected,
    RuntimeLogEvent.SESSION_ACTIVATED to UiR.string.settings_log_event_session_activated,
    RuntimeLogEvent.SESSION_SWITCHED to UiR.string.settings_log_event_session_switched,
    RuntimeLogEvent.CAPABILITY_DISPATCHED to UiR.string.settings_log_event_capability_dispatched,
    RuntimeLogEvent.CAPABILITY_RESULT to UiR.string.settings_log_event_capability_result,
    RuntimeLogEvent.ASSISTANT_HANDOFF_RESULT to UiR.string.settings_log_event_assistant_handoff,
    RuntimeLogEvent.RTC_DIAGNOSTIC to UiR.string.settings_log_event_rtc,
    RuntimeLogEvent.UNCAUGHT_EXCEPTION to UiR.string.settings_log_event_crash,
)

@Composable
internal fun runtimeEventLabels(): Map<RuntimeLogEvent, String> {
    val resources = LocalContext.current.resources
    val configuration = LocalConfiguration.current
    return remember(resources, configuration) {
        RuntimeLogEvent.entries.associateWith { event ->
            resources.getString(runtimeEventLabelResources.getValue(event))
        }
    }
}
