package com.openandroidintelligence.mobile

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.openandroidintelligence.mobile.diagnostics.AndroidAuditStore
import com.openandroidintelligence.mobile.diagnostics.ObservableAuditSink
import com.openandroidintelligence.mobile.phone.PhoneSettings

/** 设置页直接使用进程内的本机权限和审计记录。 */
data class PlatformSettingsEnvironment(
    val audit: AndroidAuditStore,
    val auditSink: ObservableAuditSink,
    val phoneSettings: PhoneSettings,
    val appearance: AppearancePreferences,
)

@Composable
fun PlatformSettingsScreen(
    environment: PlatformSettingsEnvironment,
    onBack: () -> Unit,
    runtime: LocalSettingsRuntime? = null,
    modifier: Modifier = Modifier,
) {
    SettingsScreen(
        environment = environment,
        onBack = onBack,
        runtime = runtime,
        modifier = modifier,
    )
}
