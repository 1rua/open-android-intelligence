package com.openandroidintelligence.mobile.updates

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.openandroidintelligence.conversation.components.SettingsCardHeader
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.settings.SettingsAdaptiveSingleChoiceSelector
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import com.openandroidintelligence.ui.resources.R as UiR

internal const val APP_RELEASES_URL = "https://github.com/1rua/open-android-intelligence/releases"

@Composable
fun AppUpdateRoute(onBack: () -> Unit, presentation: SettingsPresentation = SettingsPresentation.SCREEN) {
    val context = LocalContext.current
    val factory = remember(context.applicationContext) {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val installed = installedAppBuild(context.applicationContext)
                return AppUpdateViewModel(
                    installed = installed,
                    preferences = AppUpdatePreferences(context, defaultAppUpdateChannel(installed)),
                ) as T
            }
        }
    }
    val model: AppUpdateViewModel = viewModel(factory = factory)
    val state by model.uiState.collectAsStateWithLifecycle()
    var openFailed by remember { mutableStateOf(false) }
    LaunchedEffect(model) { model.checkIfNeeded() }
    AppUpdateScreen(
        installed = model.installed,
        state = state,
        onBack = onBack,
        presentation = presentation,
        onSelectChannel = model::selectChannel,
        onCheck = model::check,
        onOpenRelease = { url ->
            openFailed = try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                false
            } catch (failure: ActivityNotFoundException) {
                android.util.Log.w("AppUpdate", "RELEASE_BROWSER_FAILED:" + failure.javaClass.simpleName)
                true
            }
        },
        openFailed = openFailed,
        onOpenFailedShown = { openFailed = false },
    )
}

@Composable
internal fun AppUpdateScreen(
    installed: InstalledAppBuild,
    state: AppUpdateUiState,
    onBack: () -> Unit,
    onSelectChannel: (AppUpdateChannel) -> Unit,
    onCheck: () -> Unit,
    onOpenRelease: (String) -> Unit,
    presentation: SettingsPresentation = SettingsPresentation.SCREEN,
    openFailed: Boolean = false,
    onOpenFailedShown: () -> Unit = {},
) {
    // 「打不开浏览器」属于与按钮就近的操作结果：走 Scaffold 的 Snackbar，
    // 不再挂在页面最底部、离触发的按钮隔着一整屏。
    val snackbarHostState = remember { SnackbarHostState() }
    val browserFailure = stringResource(UiR.string.settings_update_browser_missing)
    LaunchedEffect(openFailed) {
        if (openFailed) {
            snackbarHostState.showSnackbar(
                message = browserFailure,
                withDismissAction = true,
            )
            // 消费即复位：否则第二次、第三次失败时布尔值一直是 true，
            // LaunchedEffect 不会重启，用户再也看不到提示。
            onOpenFailedShown()
        }
    }
    SettingsPageScaffold(title = stringResource(UiR.string.settings_update_app), presentation = presentation, onBack = onBack) { padding ->
        Box(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = Dimensions.ReadingWidth)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Dimensions.ScreenHorizontal, vertical = Dimensions.SpaceSmall),
                verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceMedium),
            ) {
                CurrentVersionCard(installed)
                UpdateChannelCard(state, onSelectChannel, onCheck)
                UpdateResults(state, onOpenRelease)
            }
            SnackbarHost(hostState = snackbarHostState, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun CurrentVersionCard(installed: InstalledAppBuild) {
    SettingsSectionCard {
        SettingsCardHeader(stringResource(UiR.string.settings_update_current_version))
        Text(installed.versionName, style = MaterialTheme.typography.titleLarge)
        Text(appBuildChannelLabel(installed.channel, installed.versionName), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun UpdateChannelCard(
    state: AppUpdateUiState,
    onSelectChannel: (AppUpdateChannel) -> Unit,
    onCheck: () -> Unit,
) {
    SettingsSectionCard {
        SettingsCardHeader(stringResource(UiR.string.settings_update_channel))
        SettingsAdaptiveSingleChoiceSelector(
            options = AppUpdateChannel.entries,
            selected = state.channel,
            labelOf = { stringResource(if (it == AppUpdateChannel.STABLE) UiR.string.settings_update_stable else UiR.string.settings_update_preview) },
            onSelect = onSelectChannel,
        )
        Text(
            text = if (state.channel == AppUpdateChannel.STABLE) {
                stringResource(UiR.string.settings_update_stable_info)
            } else {
                stringResource(UiR.string.settings_update_preview_info)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onCheck, enabled = !state.isChecking, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (state.isChecking) UiR.string.settings_update_checking else UiR.string.settings_update_check))
        }
        // 进度条放在按钮区：检查期间只表达「正在进行」，
        // 上一次的结果卡片保持常驻，不再被进度条顶掉（避免读起来像结果被清空）。
        if (state.isChecking) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                text = stringResource(UiR.string.settings_update_checking_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (state.preferenceSaveFailed) {
            Text(
                stringResource(UiR.string.settings_update_channel_save_failed),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun UpdateResults(state: AppUpdateUiState, onOpenRelease: (String) -> Unit) {
    Column(
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        state.result?.let { result ->
            AppUpdateResultCard(result, state.channel, onOpenRelease)
        }
    }
    OutlinedButton(onClick = { onOpenRelease(APP_RELEASES_URL) }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(UiR.string.settings_update_all_releases))
    }
    Text(
        stringResource(UiR.string.settings_update_source),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun AppUpdateResultCard(
    result: AppUpdateResult,
    channel: AppUpdateChannel,
    onOpenRelease: (String) -> Unit,
) {
    SettingsSectionCard {
        when (result) {
            is AppUpdateResult.Available -> AvailableUpdate(result.release, onOpenRelease)
            is AppUpdateResult.UpToDate -> {
                SettingsCardHeader(stringResource(UiR.string.settings_update_up_to_date))
                Text(stringResource(UiR.string.settings_update_latest_version, result.latestVersionName))
            }
            AppUpdateResult.NotPublished -> {
                val title = if (channel == AppUpdateChannel.STABLE) UiR.string.settings_update_no_stable else UiR.string.settings_update_no_preview
                SettingsCardHeader(stringResource(title))
                Text(stringResource(UiR.string.settings_update_unpublished))
            }
            is AppUpdateResult.Unsupported -> {
                SettingsCardHeader(stringResource(UiR.string.settings_update_unsupported))
                Text(unsupportedUpdateMessage(result.reason))
            }
            is AppUpdateResult.Unavailable -> {
                SettingsCardHeader(stringResource(UiR.string.settings_update_failed))
                Text(
                    text = updateFailureMessage(result.reason),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun AvailableUpdate(release: AppUpdateRelease, onOpenRelease: (String) -> Unit) {
    SettingsCardHeader(stringResource(UiR.string.settings_update_available))
    Text(release.versionName, style = MaterialTheme.typography.titleLarge)
    Text(stringResource(UiR.string.settings_update_release_label,
        appBuildChannelLabel(release.channel, release.versionName), release.releaseName))
    if (release.summary.isNotBlank()) {
        Text(
            release.summary,
            maxLines = 6,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (!release.signingMatches) {
        Text(
            stringResource(UiR.string.settings_update_signing_unverified),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    Button(onClick = { onOpenRelease(release.releaseUrl) }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(UiR.string.settings_update_open_release))
    }
}

@Composable
private fun updateFailureMessage(reason: AppUpdateFailure) = when (reason) {
    AppUpdateFailure.NETWORK -> stringResource(UiR.string.settings_update_network_failure)
    AppUpdateFailure.RATE_LIMITED -> stringResource(UiR.string.settings_update_rate_limited)
    AppUpdateFailure.SERVICE -> stringResource(UiR.string.settings_update_service_unavailable)
    AppUpdateFailure.INVALID_RESPONSE -> stringResource(UiR.string.settings_update_invalid_response)
    AppUpdateFailure.INCOMPLETE_RELEASE_LIST -> stringResource(UiR.string.settings_update_incomplete_list)
}

@Composable
private fun unsupportedUpdateMessage(reason: AppUpdateUnsupportedReason): String = when (reason) {
    AppUpdateUnsupportedReason.DISTRIBUTION -> stringResource(UiR.string.settings_update_unsupported_channel)
    AppUpdateUnsupportedReason.METADATA_MISSING -> stringResource(UiR.string.settings_update_missing_metadata)
    AppUpdateUnsupportedReason.DEVICE_ABI -> stringResource(UiR.string.settings_update_unsupported_abi)
}
