package com.openandroidintelligence.mobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.openandroidintelligence.mobile.settings.SettingsNavHost

/** Stable route strings retained for existing entry points and saved navigation state. */
object SettingsRoutes {
    const val OVERVIEW = "settings/overview"
    const val APPEARANCE = "settings/appearance"
    const val GATEWAY = "settings/gateway"
    const val PAIRING = "settings/pairing"
    const val SECURITY = "settings/security"
    const val AUDIT_LOG = "settings/audit"
    const val PLUGINS = "settings/plugins"
    const val NOTIFICATIONS = "settings/notifications"
    const val APP_UPDATES = "settings/app-updates"
    const val SCREEN_CAPABILITY = "settings/screen-capability"
    const val REMINDERS = "settings/reminders"
    const val ADVANCED = "settings/advanced"
    const val CONNECTION_DETAILS = "settings/connection-details"
    const val BUILD_DETAILS = "settings/build-details"
    const val LICENSES = "settings/licenses"
    const val BACKUP = "settings/backup"
    const val LOGS = "settings/logs"
    internal const val CAPABILITY = "settings/capability/{pluginId}/{capability}"
}

/** SIDEBAR system insets belong to its existing host, not to each settings page. */
enum class SettingsPresentation { SCREEN, SIDEBAR }

@Composable
fun SettingsScreen(
    environment: PlatformSettingsEnvironment,
    onBack: () -> Unit,
    runtime: LocalSettingsRuntime? = null,
    modifier: Modifier = Modifier,
    presentation: SettingsPresentation = SettingsPresentation.SCREEN,
    onRequestScreenCaptureAuthorization: () -> Unit = {},
    remoteRuntime: RemoteRuntime? = null,
    hostOpen: Boolean = true,
) {
    val factory = remember(environment, runtime, remoteRuntime) {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = SettingsViewModel(environment, runtime ?: remoteRuntime?.localSettings) as T
        }
    }
    val model: SettingsViewModel = viewModel(key = "platform-settings", factory = factory)
    SettingsNavHost(model, environment, onBack, modifier, presentation, onRequestScreenCaptureAuthorization, remoteRuntime, hostOpen)
}

/** Kept for callers and tests that inject the existing authoritative state owner. */
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    presentation: SettingsPresentation = SettingsPresentation.SCREEN,
    onRequestScreenCaptureAuthorization: () -> Unit = {},
    hostOpen: Boolean = true,
) = SettingsNavHost(viewModel, viewModel.settingsEnvironment, onBack, modifier, presentation, onRequestScreenCaptureAuthorization, hostOpen = hostOpen)
