package com.openandroidintelligence.mobile.settings.capabilities

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.mobile.plugins.AndroidPermissionRequirement
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantKind
import com.openandroidintelligence.mobile.plugins.androidPermissionRequirements
import com.openandroidintelligence.ui.resources.R as UiR

private const val REQUEST_HISTORY = "built_in_capability_permission_requests"
private const val LOG_TAG = "DeviceCapabilitySettings"

// 页面显示由能力声明推导出的权限。短信本机确认的就绪条件由页面单独检查。
internal fun builtInSystemPermissionRequirements(
    group: BuiltInDeviceCapability,
    mode: CapabilityAuthorizationMode,
): List<AndroidPermissionRequirement> {
    val primitives = group.requiredOperations(mode).mapTo(linkedSetOf()) { it.primitive }
    return androidPermissionRequirements(primitives).filterNot { it.grantKind == DeviceCapabilityGrantKind.MEDIA_PROJECTION }
}

/** 系统弹窗返回时通知页面重查。从系统设置返回时由页面的 ON_RESUME 观察者重查。 */
@Composable
internal fun BuiltInCapabilitySystemPermissions(
    group: BuiltInDeviceCapability,
    mode: CapabilityAuthorizationMode,
    ready: Set<String>,
    refresh: () -> Unit,
) {
    val context = LocalContext.current
    val requirements = remember(group, mode) { builtInSystemPermissionRequirements(group, mode) }
    val runtimeActions = if (requirements.any { it.manifestPermission != null }) {
        rememberBuiltInPermissionActions(requirements, ready, refresh)
    } else null
    SettingsSectionCard(
        modifier = Modifier.testTag("capability-system-permissions"),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        requirements.forEachIndexed { index, requirement ->
            key(requirement.key) {
                if (index > 0) HorizontalDivider()
                val permission = requirement.manifestPermission
                val canRequest = permission != null && runtimeActions?.requestable?.contains(permission) == true
                BuiltInSystemPermissionRow(requirement, requirement.key in ready, canRequest) {
                    if (permission != null && runtimeActions != null) runtimeActions.onClick(permission)
                    else openPermissionSettings(context, requirement.grantKind)
                }
            }
        }
    }
}

@Composable
private fun BuiltInSystemPermissionRow(
    requirement: AndroidPermissionRequirement,
    ready: Boolean,
    canRequest: Boolean,
    onClick: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceSmall), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(permissionLabelRes(requirement)), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(if (ready) UiR.string.capability_status_ready else UiR.string.capability_status_disabled),
                modifier = Modifier.testTag("grant-status:${requirement.key}"),
                color = if (ready) LocalAppStateColors.current.success else MaterialTheme.colorScheme.error,
            )
        }
        TextButton(onClick = onClick, modifier = Modifier.testTag("grant-action:${requirement.key}")) {
            val label = if (canRequest) UiR.string.capability_detail_request_permission else UiR.string.capability_action_open_settings
            Text(stringResource(label))
        }
    }
}

private fun permissionLabelRes(requirement: AndroidPermissionRequirement): Int = when (requirement.key) {
    "sms" -> UiR.string.capability_permission_sms_read
    "sms-send" -> UiR.string.capability_permission_sms_send
    "sms-subscription" -> UiR.string.capability_permission_phone_state
    "notifications" -> UiR.string.capability_permission_notification
    "call-log" -> UiR.string.capability_permission_call_log
    "accessibility" -> UiR.string.capability_permission_accessibility
    else -> requirement.labelRes
}

private data class BuiltInPermissionActions(val requestable: Set<String>, val onClick: (String) -> Unit)

@Composable
private fun rememberBuiltInPermissionActions(
    requirements: List<AndroidPermissionRequirement>,
    ready: Set<String>,
    refresh: () -> Unit,
): BuiltInPermissionActions {
    val context = LocalContext.current
    val history = remember(context) { context.getSharedPreferences(REQUEST_HISTORY, Context.MODE_PRIVATE) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    val launcher = rememberLauncherForActivityResult(CapabilityPermissionContract) { granted ->
        val permission = pending
        pending = null
        if (permission != null && granted != null) {
            val editor = history.edit()
            if (granted) editor.remove(permission) else editor.putBoolean(permission, true)
            editor.apply()
        }
        revision++
        refresh()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { revision++ }
    // 从系统设置授权后清除拒绝记录，后续撤销权限时可以重新申请。
    LaunchedEffect(requirements, ready, history) {
        requirements.filter { it.key in ready }.mapNotNull { it.manifestPermission }.forEach { permission ->
            if (history.contains(permission)) history.edit().remove(permission).apply()
        }
    }
    val requestable = remember(requirements, ready, history, revision) {
        requirements.asSequence().filterNot { it.key in ready }.mapNotNull { it.manifestPermission }
            .filter { canRequestPermission(context, it, history.getBoolean(it, false)) }.toSet()
    }
    return BuiltInPermissionActions(requestable) action@{ permission ->
        if (pending != null) return@action
        if (canRequestPermission(context, permission, history.getBoolean(permission, false))) {
            pending = permission
            if (launchRuntimePermission { launcher.launch(permission) }) return@action
            pending = null
        }
        openPermissionSettings(context, DeviceCapabilityGrantKind.RUNTIME_PERMISSION)
    }
}

private fun canRequestPermission(context: Context, permission: String, previouslyDenied: Boolean): Boolean {
    val activity = context.permissionActivity() ?: return false
    if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) return false
    if (context.packageManager.isPermissionRevokedByPolicy(permission, context.packageName)) return false
    // 系统在首次申请前和不再弹窗时都可能返回 false，需结合该项权限的实际拒绝记录。
    return !previouslyDenied || ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
}

// 沿用 RequestPermission 的系统申请，只额外区分拒绝与空结果（系统交互取消）。
private object CapabilityPermissionContract : ActivityResultContract<String, Boolean?>() {
    private val request = ActivityResultContracts.RequestPermission()

    override fun createIntent(context: Context, input: String): Intent = request.createIntent(context, input)

    override fun getSynchronousResult(context: Context, input: String): SynchronousResult<Boolean?>? =
        request.getSynchronousResult(context, input)?.let { SynchronousResult(it.value) }

    override fun parseResult(resultCode: Int, intent: Intent?): Boolean? {
        val decisions = intent?.getIntArrayExtra(ActivityResultContracts.RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS)
        if (resultCode != Activity.RESULT_OK || decisions?.isNotEmpty() != true) return null
        return request.parseResult(resultCode, intent)
    }
}

private fun launchRuntimePermission(launch: () -> Unit): Boolean = try {
    launch()
    true
} catch (failure: ActivityNotFoundException) {
    Log.w(LOG_TAG, "系统权限弹窗不可用", failure)
    false
} catch (failure: SecurityException) {
    Log.w(LOG_TAG, "系统禁止申请权限", failure)
    false
}

private fun openPermissionSettings(context: Context, kind: DeviceCapabilityGrantKind) {
    val intent = when (kind) {
        DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        DeviceCapabilityGrantKind.NOTIFICATION_ACCESS -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        DeviceCapabilityGrantKind.RUNTIME_PERMISSION -> Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
        DeviceCapabilityGrantKind.MEDIA_PROJECTION -> return
    }
    val activity = context.permissionActivity()
    if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        (activity ?: context).startActivity(intent)
    } catch (failure: ActivityNotFoundException) {
        Log.w(LOG_TAG, "系统权限设置入口不可用", failure)
    } catch (failure: SecurityException) {
        Log.w(LOG_TAG, "系统禁止打开权限设置", failure)
    }
}

private tailrec fun Context.permissionActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.permissionActivity()
    else -> null
}
