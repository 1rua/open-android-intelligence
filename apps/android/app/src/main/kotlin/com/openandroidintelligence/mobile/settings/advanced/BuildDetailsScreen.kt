package com.openandroidintelligence.mobile.settings.advanced

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.openandroidintelligence.conversation.components.SettingsListItem
import com.openandroidintelligence.conversation.components.SettingsSegmentedList
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.settings.SectionLabel
import com.openandroidintelligence.mobile.settings.SettingsPageColumn
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import com.openandroidintelligence.mobile.updates.InstalledAppBuild
import com.openandroidintelligence.mobile.updates.installedAppBuild

@Composable
internal fun BuildDetailsScreen(presentation: SettingsPresentation, onBack: () -> Unit) {
    val context = LocalContext.current
    val installed = remember(context) { installedAppBuild(context.applicationContext) }
    BuildDetailsContent(installed = installed, presentation = presentation, onBack = onBack)
}

@Composable
internal fun BuildDetailsContent(installed: InstalledAppBuild, presentation: SettingsPresentation, onBack: () -> Unit) {
    SettingsPageScaffold(title = "构建详情", presentation = presentation, onBack = onBack) { padding ->
        SettingsPageColumn(contentPadding = padding) {
            SectionLabel("当前安装")
            val fields = listOf(
                "版本" to installed.versionName,
                "版本代码" to installed.versionCode.toString(),
                "构建渠道" to settingsBuildChannelLabel(installed),
                "Git Commit" to installed.commit,
                "应用 ID" to installed.applicationId,
                "分发版本" to installed.distribution,
                "签名证书 SHA-256" to installed.signingCertificateSha256.orEmpty(),
            )
            SettingsSegmentedList(fields.size) { index ->
                val (label, value) = fields[index]
                SettingsListItem(headline = label, supporting = value.ifBlank { "未知" })
            }
            Text(
                "以上信息来自当前安装包及其构建信息。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
