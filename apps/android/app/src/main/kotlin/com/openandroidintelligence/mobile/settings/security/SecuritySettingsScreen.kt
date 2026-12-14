package com.openandroidintelligence.mobile.settings.security

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.openandroidintelligence.conversation.components.SettingsListItem
import com.openandroidintelligence.conversation.components.SettingsNavigationItem
import com.openandroidintelligence.conversation.components.SettingsSegmentedList
import com.openandroidintelligence.conversation.components.SettingsSwitchItem
import com.openandroidintelligence.conversation.components.SettingsTone
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.AuditSummarySnapshot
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
    onToggleTrustMode: (Boolean) -> Unit,
    onOpenAudit: () -> Unit,
    onRequestEmergencyStop: () -> Unit,
) {
    SettingsPageScaffold(stringResource(UiR.string.settings_title_security), presentation, onBack) { padding ->
        SettingsPageColumn(padding) {
            SectionLabel(stringResource(UiR.string.settings_section_plugin_security))
            SettingsSegmentedList(
                {
                    SettingsSwitchItem(
                        stringResource(UiR.string.settings_dev_trust_mode),
                        checked = uiState.isTrustModeEnabled,
                        enabled = uiState.allowDeveloperTrustMode && !uiState.isEmergencyStopped,
                        supporting = when {
                            !uiState.allowDeveloperTrustMode -> "当前版本不支持"
                            uiState.isEmergencyStopped -> "已紧急停止，重启恢复"
                            uiState.isTrustModeEnabled -> "原生插件可使用应用的权限和数据"
                            else -> "原生插件未开启；其他插件正常受控运行"
                        },
                        onCheckedChange = onToggleTrustMode,
                    )
                },
                { SettingsListItem("插件运行环境", supporting = if (uiState.pluginRuntimesWired) "插件服务正常" else "未启用插件服务") },
            )
            Text(
                "安全规则与系统权限独立检查。关闭信任模式不影响已允许功能。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(Dimensions.SpaceSmall),
            )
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
                    "紧急停止所有插件",
                    supporting = if (uiState.isEmergencyStopped) "已停止 ${uiState.emergencyStoppedCount} 个插件，重启恢复" else "立即停用所有插件并撤销临时授权，重启恢复",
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
