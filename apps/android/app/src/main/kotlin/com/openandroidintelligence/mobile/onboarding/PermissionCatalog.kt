package com.openandroidintelligence.mobile.onboarding

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.phone.DeviceCapabilityPermissionRequests
import com.openandroidintelligence.mobile.phone.androidPermissionRequirements
import com.openandroidintelligence.mobile.phone.standby.phoneBackgroundAllowed
import com.openandroidintelligence.mobile.screen.accessibilityServiceEnabledInSettings
import com.openandroidintelligence.ui.resources.R as UiR

/** 权限的分组。 */
enum class PermissionGroup(@param:StringRes val titleRes: Int) {
    REQUIRED(UiR.string.perm_group_required),
    OPTIONAL(UiR.string.perm_group_optional),
    DEVICE_CAPABILITY(UiR.string.perm_group_device_capability),
}

enum class PermissionAvailability {
    AVAILABLE,

    NOT_INSTALLED,
}

/**
 * 一张权限卡片的静态描述（与设备状态无关的部分）。
 *
 * @param id 稳定标识，用于状态映射与申请归属。
 * @param displayNameRes 权限名称资源 ID。
 * @param purposeRes 用途说明资源 ID。
 * @param group 分组，决定卡片上的徽标与排序。
 * @param isSpecialSystemAccess 是否只能通过系统设置页开启（不是运行时弹窗）。
 * @param availability 是否应该展示（不满足条件的权限直接不渲染，不做灰色禁用态）。
 * @param manifestPermissions 该权限对应的 Android manifest 权限名；
 *   用于运行时申请逐项归属结果，以及查询当前授权状态。
 * @param systemRole 若该项由**系统角色**（`RoleManager`）决定而非运行时权限，
 *   在此声明是哪一个角色；状态查询与按钮行为都走 [AssistantRole]。
 *   `null` 表示这是普通的权限项。
 * @param requiredForLogin **恒为 false**。任何系统权限都不阻断登录——
 *   这是需求「拒绝权限不应阻断无关功能」的硬约束。
 */
data class PermissionEntry(
    val id: String,
    @param:StringRes val displayNameRes: Int,
    @param:StringRes val purposeRes: Int,
    val group: PermissionGroup,
    val isSpecialSystemAccess: Boolean,
    val availability: PermissionAvailability,
    val manifestPermissions: List<String> = emptyList(),
    val systemRole: SystemRole? = null,
    val requiredForLogin: Boolean = false,
)

internal const val BACKGROUND_ACCESS = "background_run"

internal val backgroundAccessEntry = PermissionEntry(
    BACKGROUND_ACCESS, UiR.string.phone_background_title, UiR.string.phone_background_purpose,
    PermissionGroup.OPTIONAL, true, PermissionAvailability.AVAILABLE,
)

fun buildVisiblePermissions(
    androidSdk: Int,
    devicePermissions: Set<String>,
): List<PermissionEntry> = buildList {
    val notifications = if (androidSdk >= Build.VERSION_CODES.TIRAMISU) {
        listOf(Manifest.permission.POST_NOTIFICATIONS)
    } else {
        emptyList()
    }
    add(PermissionEntry(
        "notifications", UiR.string.perm_catalog_notifications_title, UiR.string.perm_catalog_notifications_desc,
        PermissionGroup.REQUIRED, false, PermissionAvailability.AVAILABLE, notifications,
    ))
    add(PermissionEntry(
        "microphone", UiR.string.perm_catalog_microphone_title, UiR.string.perm_catalog_microphone_desc,
        PermissionGroup.OPTIONAL, false, PermissionAvailability.AVAILABLE, listOf(Manifest.permission.RECORD_AUDIO),
    ))
    add(PermissionEntry(
        "camera", UiR.string.onboarding_camera_title, UiR.string.onboarding_camera_purpose,
        PermissionGroup.OPTIONAL, false, PermissionAvailability.AVAILABLE, listOf(Manifest.permission.CAMERA),
    ))
    if (BuildConfig.ALLOW_PHONE_CONTROL) add(PermissionEntry(
        "screen_capture", UiR.string.onboarding_accessibility_title, UiR.string.onboarding_accessibility_guide,
        PermissionGroup.OPTIONAL, true, PermissionAvailability.AVAILABLE,
    ))
    add(PermissionEntry(
        "assistant_role", UiR.string.perm_catalog_assistant_role_title, UiR.string.perm_catalog_assistant_role_desc,
        PermissionGroup.OPTIONAL, true, PermissionAvailability.AVAILABLE, systemRole = SystemRole.ASSISTANT,
    ))
    if (BuildConfig.ALLOW_PHONE_CONTROL) {
        add(backgroundAccessEntry)
        addAll(devicePermissionEntries(devicePermissions))
    }
}

/** 保留三项既有内置入口，发送和 SIM 核验分别按设置页的真实权限清单申请。 */
private fun devicePermissionEntries(devicePermissions: Set<String>): List<PermissionEntry> {
    val primitives = devicePermissions + setOf(PHONE_SMS_READ, PHONE_CALL_LOG_READ, PHONE_NOTIFICATIONS_READ)
    return androidPermissionRequirements(primitives).mapNotNull { request ->
        val id = when (request.key) {
            "sms", "sms-send", "sms-subscription" -> request.key
            "call-log" -> "call_log"
            "notifications" -> "notification_access"
            else -> return@mapNotNull null
        }
        val purpose = when (id) {
            "sms" -> UiR.string.perm_catalog_sms_desc
            "sms-send" -> UiR.string.onboarding_send_sms_purpose
            "call_log" -> UiR.string.perm_catalog_call_log_desc
            else -> request.purposeRes
        }
        PermissionEntry(
            id, request.labelRes, purpose, PermissionGroup.DEVICE_CAPABILITY,
            isSpecialSystemAccess = request.manifestPermission == null,
            availability = PermissionAvailability.AVAILABLE,
            manifestPermissions = listOfNotNull(request.manifestPermission),
        )
    }
}

/**
 * 便捷重载：取当前设备 SDK 版本。
 *
 * 仅在做界面时省一次参数传递；真正的可见性判定仍走带 [androidSdk] 的版本，
 * 这样纯 JVM 测试不需要 mock Android 版本。
 */
fun buildVisiblePermissions(devicePermissions: Set<String>): List<PermissionEntry> =
    buildVisiblePermissions(Build.VERSION.SDK_INT, devicePermissions)

/**
 * 查询某项权限在**当前设备上的真实状态**。
 *
 * 系统角色和特殊访问项直接读取系统状态。普通权限按能否再次询问区分
 * [PermissionStatus.DENIED] 和 [PermissionStatus.BLOCKED]。
 *
 * 把 3 与 4 混为一谈是「重复弹窗」的根因：BLOCKED 状态下再申请系统什么都不会做。
 */
fun resolvePermissionStatus(context: Context, entry: PermissionEntry): PermissionStatus {
    // 系统角色项（默认数字助理）不适用上面的权限判定顺序：
    // 它既不是运行时权限，也没有 manifest 项，只能向系统的 RoleManager 查询真实状态。
    // 角色持有状态来自系统，未持有时再判断是否有可用的设置入口。
    if (entry.systemRole != null) {
        return resolveSystemRoleStatus(context, entry.systemRole)
    }

    if (entry.isSpecialSystemAccess) return resolveSpecialSystemAccess(context, entry.id)
    return runtimePermissionStatus(context, entry)
}

private fun runtimePermissionStatus(context: Context, entry: PermissionEntry): PermissionStatus {
    if (entry.id == "camera" && !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
        return PermissionStatus.UNSUPPORTED
    }

    // 没有对应 manifest 权限的项直接无需处理（早期系统上的通知）。
    if (entry.manifestPermissions.isEmpty()) {
        // Android 12 及以下无 POST_NOTIFICATIONS，但用户仍可能在系统设置里
        // 把应用的通知总开关关掉；必须核验真实状态，不能直接假定 GRANTED。
        if (entry.id == "notifications" && !notificationsAllowedBySystem(context)) {
            return PermissionStatus.BLOCKED
        }
        return PermissionStatus.GRANTED
    }

    val missingPermissions = entry.manifestPermissions.filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }
    if (entry.useSharedPermissionRequests) {
        return resolveDevicePermissionStatus(context, entry, missingPermissions)
    }
    if (missingPermissions.isEmpty()) return PermissionStatus.GRANTED
    return resolveOtherRuntimePermission(context, entry.manifestPermissions)
}

/** 需要用户点击后按单项申请，拒绝记录与系统设置使用同一判定。 */
internal val PermissionEntry.useSharedPermissionRequests: Boolean
    get() = group == PermissionGroup.DEVICE_CAPABILITY || id == "camera"

private fun resolveSpecialSystemAccess(context: Context, entryId: String): PermissionStatus {
    val granted = when (entryId) {
        "screen_capture" -> accessibilityServiceEnabledInSettings(context)
        "notification_access" -> hasNotificationListenerAccess(context)
        BACKGROUND_ACCESS -> context.phoneBackgroundAllowed() ?: return PermissionStatus.UNKNOWN
        else -> return PermissionStatus.NOT_REQUIRED
    }
    return if (granted) PermissionStatus.GRANTED else PermissionStatus.DENIED
}

private fun resolveOtherRuntimePermission(context: Context, permissions: List<String>): PermissionStatus {
    // 引导中的普通权限继续使用已有的会话记录，短信读取和通话记录用共享判定。
    val askedThisSession = permissions.any { it in requestedInSession }
    val blocked = askedThisSession && permissions.any { !shouldShowRationale(context, it) }
    return if (blocked) PermissionStatus.BLOCKED else PermissionStatus.DENIED
}

private fun resolveDevicePermissionStatus(
    context: Context,
    entry: PermissionEntry,
    missingPermissions: List<String>,
): PermissionStatus {
    val requests = DeviceCapabilityPermissionRequests(context)
    (entry.manifestPermissions - missingPermissions.toSet()).forEach(requests::clearDenial)
    return when {
        missingPermissions.isEmpty() -> PermissionStatus.GRANTED
        missingPermissions.any(requests::isBlocked) -> PermissionStatus.BLOCKED
        else -> PermissionStatus.DENIED
    }
}

/**
 * 本进程内已经发起过申请、但当前仍未授权的权限名集合。
 *
 * 只活在内存里，进程重启即清空 —— 这是刻意的：重启后系统对话框会重新可弹，
 * 我们不该把一个已经不成立的「永久拒绝」结论带进新进程。
 */
private val requestedInSession = mutableSetOf<String>()

/** 记录一次申请已经发起；由权限申请入口在 launch 前调用。 */
fun notePermissionRequested(manifestPermissions: Collection<String>) {
    requestedInSession.addAll(manifestPermissions)
}

/**
 * `shouldShowRequestPermissionRationale` 的弱封装。
 *
 * [Context] 在 Activity 上下文中才有意义；非 Activity 上下文直接返回 false，
 * 由调用方按 [PermissionStatus.DENIED] 处理（再点一次仍会弹系统框）。
 */
private fun shouldShowRationale(context: Context, permission: String): Boolean {
    val activity = context as? android.app.Activity ?: return false
    return activity.shouldShowRequestPermissionRationale(permission)
}

/**
 * 系统角色（RoleManager）状态解析。
 *
 * 优先显示系统报告的持有状态。角色查询不可用时，仍可使用厂商提供的设置入口。
 */
private fun resolveSystemRoleStatus(context: Context, role: SystemRole): PermissionStatus = when (role) {
    SystemRole.ASSISTANT -> {
        val held = AssistantRole.isAssistantRoleHeld(context)
        val roleAvailable = AssistantRole.isAssistantRoleSupported(context)
        when {
            held == true -> PermissionStatus.GRANTED
            roleAvailable && held == false -> PermissionStatus.DENIED
            // 能打开系统设置时保留入口；可解析的页面本身不能确认助理选项可用。
            roleAvailable || AssistantRole.hasSettingsEntry(context) -> PermissionStatus.UNKNOWN
            else -> PermissionStatus.UNSUPPORTED
        }
    }
}

internal const val PHONE_NOTIFICATIONS_READ = "notifications.read"
internal const val PHONE_SMS_READ = "sms.read"
internal const val PHONE_CALL_LOG_READ = "call-log.read"

/** 权限页底部的固定说明资源 ID。 */
val PERMISSION_NOTICE_TITLE_RES = UiR.string.perm_notice_title
val PERMISSION_INTRO_BODY_RES = UiR.string.perm_intro_body
val PERMISSION_NOTICE_BODY_RES = UiR.string.perm_notice_body

/**
 * 读取系统当前是否已授予本应用「通知使用权」。
 *
 * 这是 Android 官方提供的可查询状态：`NotificationManagerCompat.getEnabledListenerPackages`
 * 返回系统设置里已勾选的监听器包名集合。用它而不是维护自己的布尔标记，
 * 才能保证用户去系统设置改过之后，回到引导页看到的是**真实**状态。
 */
private fun hasNotificationListenerAccess(context: Context): Boolean =
    com.openandroidintelligence.mobile.phone.hasSystemNotificationListenerAccess(context)

/**
 * 查询系统的「本应用通知」总开关是否允许（与运行时权限无关）。
 *
 * Android 12 及以下没有 POST_NOTIFICATIONS 运行时权限，用户在系统设置里
 * 关掉通知后，`checkSelfPermission` 依然返回「已授予」。只有
 * `NotificationManager.areNotificationsEnabled()` 能反映真实状态。
 */
private fun notificationsAllowedBySystem(context: Context): Boolean = try {
    val manager = context.getSystemService(android.app.NotificationManager::class.java)
    manager?.areNotificationsEnabled() ?: true
} catch (_: Exception) {
    // 极端 ROM 取不到服务时保守认为可用，避免把正常用户误判成「被拒绝」。
    true
}
