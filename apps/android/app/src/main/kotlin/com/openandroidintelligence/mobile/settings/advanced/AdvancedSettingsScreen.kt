package com.openandroidintelligence.mobile.settings.advanced

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.components.SettingsListItem
import com.openandroidintelligence.conversation.components.SettingsNavigationItem
import com.openandroidintelligence.conversation.components.SettingsSegmentedList
import com.openandroidintelligence.mobile.LocalSettingsRuntime
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.settings.SectionLabel
import com.openandroidintelligence.mobile.settings.SettingsPageColumn
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.ui.resources.R as UiR
import com.openandroidintelligence.mobile.updates.InstalledAppBuild
import com.openandroidintelligence.mobile.updates.installedAppBuild

private const val PROJECT_URL = "https://github.com/1rua/open-android-intelligence"
private const val DOCUMENTATION_URL = "$PROJECT_URL/tree/dev/docs"
private const val ISSUES_URL = "$PROJECT_URL/issues"

@Composable
internal fun AdvancedSettingsScreen(
    runtime: LocalSettingsRuntime?,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    onOpenUpdates: () -> Unit,
    onOpenBuildDetails: () -> Unit,
    onOpenLicenses: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenLogs: () -> Unit,
    onReplayOnboarding: () -> Unit,
    remoteRuntime: com.openandroidintelligence.mobile.RemoteRuntime? = null,
) {
    val context = LocalContext.current
    val installed = remember(context) { installedAppBuild(context.applicationContext) }
    var failedUrls by remember { mutableStateOf(emptySet<String>()) }
    fun openUrl(url: String) {
        failedUrls = runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            failedUrls - url
        }.getOrElse { failure ->
            when (failure) {
                is ActivityNotFoundException, is SecurityException -> failedUrls + url
                else -> throw failure
            }
        }
    }

    SettingsPageScaffold(title = stringResource(UiR.string.settings_title_advanced), presentation = presentation, onBack = onBack) { padding ->
        SettingsPageColumn(contentPadding = padding) {
            SectionLabel(stringResource(UiR.string.settings_section_message_processing))
            MessageProcessingSettings(runtime = runtime, remoteRuntime = remoteRuntime)

            AppMaintenanceSettings(onOpenUpdates, onOpenBackup, onOpenLogs)

            SectionLabel(stringResource(UiR.string.settings_help_feedback))
            SettingsSegmentedList(
                {
                    SettingsNavigationItem(
                        headline = stringResource(UiR.string.settings_tutorial),
                        supporting = stringResource(UiR.string.settings_tutorial_desc),
                        onClick = onReplayOnboarding,
                    )
                },
                { SettingsNavigationItem(stringResource(UiR.string.settings_docs), onClick = { openUrl(DOCUMENTATION_URL) }) },
                { SettingsNavigationItem(stringResource(UiR.string.settings_issues), onClick = { openUrl(ISSUES_URL) }) },
            )
            if (DOCUMENTATION_URL in failedUrls || ISSUES_URL in failedUrls) ExternalLinkFailure()
            AboutSettings(installed, onOpenBuildDetails, onOpenLicenses) { openUrl(PROJECT_URL) }
            if (PROJECT_URL in failedUrls) ExternalLinkFailure()
        }
    }
}

@Composable
private fun AboutSettings(
    installed: InstalledAppBuild,
    onBuildDetails: () -> Unit,
    onLicenses: () -> Unit,
    onProject: () -> Unit,
) {
    val unknown = stringResource(UiR.string.settings_unknown)
    SectionLabel(stringResource(UiR.string.settings_about_oai))
    SettingsSegmentedList(
        { SettingsListItem(stringResource(UiR.string.settings_version), supporting = installed.versionName.ifBlank { unknown }) },
        { SettingsListItem(stringResource(UiR.string.settings_build_channel), supporting = settingsBuildChannelLabel(installed)) },
        { SettingsListItem(stringResource(UiR.string.settings_commit), supporting = installed.commit.ifBlank { unknown }) },
        { SettingsNavigationItem(stringResource(UiR.string.settings_build_details), onClick = onBuildDetails) },
        { SettingsNavigationItem(stringResource(UiR.string.settings_licenses), onClick = onLicenses) },
        { SettingsNavigationItem(stringResource(UiR.string.settings_project_url), supporting = PROJECT_URL, onClick = onProject) },
    )
}

@Composable
private fun AppMaintenanceSettings(onOpenUpdates: () -> Unit, onOpenBackup: () -> Unit, onOpenLogs: () -> Unit) {
    SectionLabel(stringResource(UiR.string.settings_section_app_maintenance))
    SettingsSegmentedList(
        {
            SettingsNavigationItem(
                headline = stringResource(UiR.string.settings_update_app),
                supporting = stringResource(UiR.string.settings_update_app_desc),
                onClick = onOpenUpdates,
            )
        },
        {
            SettingsNavigationItem(
                headline = stringResource(UiR.string.settings_backup_restore),
                supporting = stringResource(UiR.string.settings_backup_restore_desc),
                onClick = onOpenBackup,
            )
        },
        {
            SettingsNavigationItem(
                headline = stringResource(UiR.string.settings_log_title),
                supporting = stringResource(UiR.string.settings_log_entry_desc),
                onClick = onOpenLogs,
            )
        },
    )
}

@Composable
private fun ExternalLinkFailure() {
    Text(
        stringResource(UiR.string.settings_err_open_link),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
