package com.openandroidintelligence.mobile.settings.security

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.openandroidintelligence.conversation.components.SettingsListItem
import com.openandroidintelligence.conversation.components.SettingsNavigationItem
import com.openandroidintelligence.conversation.components.SettingsSegmentedList
import com.openandroidintelligence.conversation.components.SettingsTone
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySnapshot
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.SettingsUiState
import com.openandroidintelligence.mobile.settings.SectionLabel
import com.openandroidintelligence.mobile.settings.SettingsPageColumn
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.mobile.settings.logs.AuditLogContent
import com.openandroidintelligence.mobile.settings.logs.settingsLogPageInsets
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun SecuritySettingsScreen(
    uiState: SettingsUiState,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    onOpenAudit: () -> Unit,
    onRequestEmergencyStop: () -> Unit,
) {
    SettingsPageScaffold(stringResource(UiR.string.settings_title_security), presentation, onBack) { padding ->
        SettingsPageColumn(padding) {
            SectionLabel("使用记录")
            SettingsSegmentedList(1) {
                SettingsNavigationItem(
                    stringResource(UiR.string.settings_audit_title),
                    supporting = stringResource(UiR.string.settings_audit_entry_desc),
                    onClick = onOpenAudit,
                )
            }
            SectionLabel("紧急停止")
            SettingsSegmentedList(1) {
                SettingsListItem(
                    stringResource(UiR.string.phone_stop),
                    supporting = stringResource(if (uiState.isEmergencyStopped) UiR.string.phone_stopped else UiR.string.phone_stop_summary),
                    enabled = !uiState.isEmergencyStopped,
                    tone = SettingsTone.DANGER,
                    onClick = onRequestEmergencyStop,
                )
            }
        }
    }
}

@Composable
internal fun AuditSettingsScreen(
    audit: AuditSummarySnapshot?,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
) {
    SettingsPageScaffold(stringResource(UiR.string.settings_audit_title), presentation, onBack) { padding ->
        AuditLogContent(audit, modifier = Modifier.settingsLogPageInsets(padding))
    }
}
