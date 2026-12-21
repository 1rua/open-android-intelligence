package com.openandroidintelligence.mobile.settings.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySnapshot
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import com.openandroidintelligence.ui.resources.R as UiR

internal enum class SettingsLogTab { RUNTIME, AUDIT }

internal data class SettingsLogPageState(
    val tab: SettingsLogTab,
    val runtimeAvailable: Boolean,
    val runtime: SettingsLogPayload.Runtime?,
    val audit: AuditSummarySnapshot?,
    val filter: RuntimeLogFilter,
    val operations: SettingsLogOperations = SettingsLogOperations(),
) {
    val exportPayload: SettingsLogPayload? get() = when (tab) {
        SettingsLogTab.RUNTIME -> runtime
        SettingsLogTab.AUDIT -> audit?.let { SettingsLogPayload.Audit(it) }
    }
}

@Composable
internal fun SettingsLogScreen(
    page: SettingsLogPageState,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    onTabSelected: (SettingsLogTab) -> Unit,
    onFilterChanged: (RuntimeLogFilter) -> Unit,
    onClear: () -> Unit,
    onExport: (SettingsLogPayload) -> Unit,
) {
    val runtimeScroll = rememberLazyListState()
    val auditScroll = rememberLazyListState()
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val export = page.exportPayload
    val showClear = page.tab == SettingsLogTab.RUNTIME && page.runtimeAvailable
    val actions: @Composable () -> Unit = {
        SettingsLogActions(page.operations, canExport = export != null, showClear = showClear,
            onExport = { export?.let(onExport) }, onClear = { confirmClear = true })
    }
    SettingsPageScaffold(stringResource(UiR.string.settings_log_title), presentation, onBack) { padding ->
        Column(Modifier.settingsLogPageInsets(padding), horizontalAlignment = Alignment.CenterHorizontally) {
            SettingsLogTabs(page.tab, onTabSelected)
            when (page.tab) {
                SettingsLogTab.RUNTIME -> RuntimeLogContent(page, runtimeScroll, onFilterChanged, actions)
                SettingsLogTab.AUDIT -> AuditLogContent(page.audit, state = auditScroll, actions = actions)
            }
        }
    }
    if (confirmClear) ConfirmRuntimeClear(onDismiss = { confirmClear = false }, onConfirm = {
        confirmClear = false
        onClear()
    })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsLogTabs(selected: SettingsLogTab, onSelect: (SettingsLogTab) -> Unit) {
    PrimaryTabRow(selectedTabIndex = selected.ordinal, modifier = Modifier.widthIn(max = Dimensions.ReadingWidth)) {
        LogTab(SettingsLogTab.RUNTIME, selected, UiR.string.settings_log_runtime_tab, onSelect)
        LogTab(SettingsLogTab.AUDIT, selected, UiR.string.settings_log_audit_tab, onSelect)
    }
}

@Composable
private fun LogTab(tab: SettingsLogTab, selected: SettingsLogTab, label: Int, onSelect: (SettingsLogTab) -> Unit) {
    Tab(
        selected = tab == selected,
        onClick = { onSelect(tab) },
        modifier = Modifier.heightIn(min = Dimensions.MinimumTouchTarget),
    ) {
        Text(stringResource(label), Modifier.padding(Dimensions.SpaceSmall), textAlign = TextAlign.Center)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsLogActions(
    operations: SettingsLogOperations,
    canExport: Boolean,
    showClear: Boolean,
    onExport: () -> Unit,
    onClear: () -> Unit,
) {
    val enabled = !operations.exporting && !operations.clearing
    Column(Modifier.fillMaxWidth()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Button(onClick = onExport, enabled = enabled && canExport) {
                Text(stringResource(UiR.string.settings_log_export), textAlign = TextAlign.Center)
            }
            if (showClear) OutlinedButton(onClick = onClear, enabled = enabled) {
                Text(stringResource(UiR.string.settings_log_clear), textAlign = TextAlign.Center)
            }
        }
        operations.notice?.let { notice ->
            val error = notice == SettingsLogNotice.CLEAR_FAILED || notice == SettingsLogNotice.EXPORT_FAILED
            LogStatusText(stringResource(noticeLabel(notice)), error)
        }
    }
}

@Composable
private fun ConfirmRuntimeClear(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(UiR.string.settings_log_clear_title)) },
        text = { Text(stringResource(UiR.string.settings_log_clear_desc)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(UiR.string.settings_log_clear)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.settings_log_cancel)) } },
    )
}

private fun noticeLabel(notice: SettingsLogNotice): Int = when (notice) {
    SettingsLogNotice.CLEARED -> UiR.string.settings_log_cleared
    SettingsLogNotice.CLEAR_FAILED -> UiR.string.settings_log_clear_failed
    SettingsLogNotice.EXPORTED -> UiR.string.settings_log_exported
    SettingsLogNotice.EXPORT_FAILED -> UiR.string.settings_log_export_failed
}
